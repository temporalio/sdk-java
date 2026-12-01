package io.temporal.samples.hello;

import static org.junit.Assert.fail;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import io.temporal.activity.LocalActivityOptions;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.enums.v1.TimeoutType;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryRequest;
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryResponse;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.client.WorkflowTargetOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.TimeoutFailure;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.testing.TestWorkflowRule;
import io.temporal.worker.WorkerOptions;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class LocalActivityHangReproTest {

  private static final Logger log = LoggerFactory.getLogger(LocalActivityHangReproTest.class);

  private static final int LOCAL_ACTIVITY_POOL_SIZE = 5;
  private static final int FILLER_WORKFLOW_COUNT = 2;

  static final List<java.net.ServerSocket> hangingSockets = new CopyOnWriteArrayList<>();

  // -------------------------------------------------------------------------
  // Activity interface + impl
  // -------------------------------------------------------------------------

  @ActivityInterface
  public interface PoolExhaustionActivity {
    @ActivityMethod
    String triggerSettleAppFeesWorkflow(String input);
  }

  public static class PoolExhaustionActivityImpl implements PoolExhaustionActivity {
    @Override
    public String triggerSettleAppFeesWorkflow(String input) {
      log.info("Activity attempt starting on thread: {}", Thread.currentThread().getName());
      java.net.ServerSocket serverSocket = null;
      try {
        serverSocket = new java.net.ServerSocket(0);
        serverSocket.setSoTimeout(0);
        hangingSockets.add(serverSocket);
        log.info("Activity BLOCKING on accept() — simulating hung signalWithStart gRPC call");
        serverSocket.accept();
      } catch (java.net.SocketException e) {
        log.info("Activity unblocked via socket close (test cleanup): {}", e.getMessage());
      } catch (Exception e) {
        log.warn("Activity unblocked unexpectedly: {}", e.getMessage());
      } finally {
        if (serverSocket != null) {
          hangingSockets.remove(serverSocket);
          try {
            serverSocket.close();
          } catch (Exception e) {
            log.warn("close error", e);
          }
        }
      }
      return "done";
    }
  }

  // -------------------------------------------------------------------------
  // Workflow interface + impls
  // -------------------------------------------------------------------------

  @WorkflowInterface
  public interface PoolExhaustionWorkflow {
    @WorkflowMethod
    String run(String paymentToken);
  }

  // Original impl — no scheduleToCloseTimeout
  public static class PoolExhaustionWorkflowImpl implements PoolExhaustionWorkflow {
    private final PoolExhaustionActivity activity =
        Workflow.newLocalActivityStub(
            PoolExhaustionActivity.class,
            LocalActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofSeconds(1))
                .setRetryOptions(
                    RetryOptions.newBuilder()
                        .setInitialInterval(Duration.ofMillis(100))
                        .setBackoffCoefficient(2)
                        .setMaximumAttempts(3)
                        .setMaximumInterval(Duration.ofMillis(500))
                        .build())
                .build());

    @Override
    public String run(String paymentToken) {
      log.info("Workflow running, calling local activity for payment: {}", paymentToken);
      return activity.triggerSettleAppFeesWorkflow(paymentToken);
    }
  }

  // Second impl — with scheduleToCloseTimeout to test workaround
  public static class PoolExhaustionWorkflowWithScheduleTimeoutImpl
      implements PoolExhaustionWorkflow {
    private final PoolExhaustionActivity activity =
        Workflow.newLocalActivityStub(
            PoolExhaustionActivity.class,
            LocalActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofSeconds(1))
                .setScheduleToCloseTimeout(Duration.ofSeconds(5)) // <-- candidate fix
                .setRetryOptions(
                    RetryOptions.newBuilder()
                        .setInitialInterval(Duration.ofMillis(100))
                        .setBackoffCoefficient(2)
                        .setMaximumAttempts(3)
                        .setMaximumInterval(Duration.ofMillis(500))
                        .build())
                .build());

    @Override
    public String run(String paymentToken) {
      log.info("Workflow running, calling local activity for payment: {}", paymentToken);
      return activity.triggerSettleAppFeesWorkflow(paymentToken);
    }
  }

  // -------------------------------------------------------------------------
  // Test rules
  // -------------------------------------------------------------------------

  @Rule
  public TestWorkflowRule testWorkflowRule =
      TestWorkflowRule.newBuilder()
          .setWorkflowTypes(PoolExhaustionWorkflowImpl.class)
          .setActivityImplementations(new PoolExhaustionActivityImpl())
          .setWorkerOptions(
              WorkerOptions.newBuilder()
                  .setMaxConcurrentLocalActivityExecutionSize(LOCAL_ACTIVITY_POOL_SIZE)
                  .build())
          .setUseTimeskipping(false)
          .build();

  @Rule
  public TestWorkflowRule testWorkflowRuleWithScheduleTimeout =
      TestWorkflowRule.newBuilder()
          .setWorkflowTypes(PoolExhaustionWorkflowWithScheduleTimeoutImpl.class)
          .setActivityImplementations(new PoolExhaustionActivityImpl())
          .setWorkerOptions(
              WorkerOptions.newBuilder()
                  .setMaxConcurrentLocalActivityExecutionSize(LOCAL_ACTIVITY_POOL_SIZE)
                  .build())
          .setUseTimeskipping(false)
          .build();

  // -------------------------------------------------------------------------
  // Cleanup
  // -------------------------------------------------------------------------

  @After
  public void closeHangingSockets() {
    int count = hangingSockets.size();
    if (count > 0) {
      log.info("@After: closing {} hanging socket(s)...", count);
      for (java.net.ServerSocket s : hangingSockets) {
        try {
          s.close();
        } catch (Exception e) {
          log.warn("close error", e);
        }
      }
      hangingSockets.clear();
    }
  }

  // -------------------------------------------------------------------------
  // Test 1: proves the hang
  // -------------------------------------------------------------------------

  @Test
  public void testPoolExhaustionCausesVictimWorkflowToHang() throws InterruptedException {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    log.info(
        "=== PHASE 1: Start {} filler workflows to exhaust pool (size={}) ===",
        FILLER_WORKFLOW_COUNT,
        LOCAL_ACTIVITY_POOL_SIZE);

    for (int i = 0; i < FILLER_WORKFLOW_COUNT; i++) {
      String workflowId = "filler-workflow-" + i;
      PoolExhaustionWorkflow w =
          client.newWorkflowStub(
              PoolExhaustionWorkflow.class,
              WorkflowOptions.newBuilder()
                  .setTaskQueue(taskQueue)
                  .setWorkflowId(workflowId)
                  .setWorkflowExecutionTimeout(Duration.ofSeconds(60))
                  .build());
      WorkflowClient.start(w::run, "filler-payment-" + i);
      log.info("Started filler workflow: {}", workflowId);
    }

    log.info("Waiting 8s for filler workflows to exhaust attempts and leak threads...");
    Thread.sleep(8_000);

    log.info("Hung sockets (leaked threads) so far: {}", hangingSockets.size());
    log.info(
        "Pool size: {} — leaked threads: {} — pool is {}",
        LOCAL_ACTIVITY_POOL_SIZE,
        hangingSockets.size(),
        hangingSockets.size() >= LOCAL_ACTIVITY_POOL_SIZE ? "EXHAUSTED ✓" : "not yet exhausted");

    log.info("=== PHASE 2: Start VICTIM workflow ===");

    String victimId = "victim-workflow";
    PoolExhaustionWorkflow victim =
        client.newWorkflowStub(
            PoolExhaustionWorkflow.class,
            WorkflowOptions.newBuilder()
                .setTaskQueue(taskQueue)
                .setWorkflowId(victimId)
                .setWorkflowExecutionTimeout(Duration.ofSeconds(60))
                .build());
    WorkflowClient.start(victim::run, "victim-payment");
    log.info("Started victim workflow: {}", victimId);

    log.info("Waiting 10s — victim should be STUCK...");
    Thread.sleep(10_000);

    log.info("=== RELEVANT THREAD DUMP ===");

    Thread.getAllStackTraces()
        .forEach(
            (thread, stack) -> {
              String threadName = thread.getName();

              if (threadName.contains("Local Activity")
                  || threadName.contains("LocalActivitySlotSupplierQueue")
                  || threadName.contains("Workflow")) {
                log.info("Thread: {} | State: {}", threadName, thread.getState());

                for (StackTraceElement element : stack) {
                  log.info("    at {}", element);
                }
              }
            });

    log.info("=== END RELEVANT THREAD DUMP ===");

    log.info("=== PHASE 3: Inspect victim event history ===");
    printWorkflowHistory(client, victimId);

    WorkflowStub victimStub =
        // client.newUntypedWorkflowStub(victimId, Optional.empty(), Optional.empty());
        client.newUntypedWorkflowStub(
            WorkflowTargetOptions.newBuilder().setWorkflowId(victimId).build());

    try {
      String result = victimStub.getResult(500, TimeUnit.MILLISECONDS, String.class);
      log.info("Victim COMPLETED: {} — increase FILLER_WORKFLOW_COUNT", result);
      fail("Expected victim to be stuck but it completed.");

    } catch (java.util.concurrent.TimeoutException e) {
      log.warn("=== PRODUCTION HANG REPRODUCED ===");
      log.warn("Victim '{}' still RUNNING after 10+ seconds", victimId);
      log.warn(
          "Pool size: {} — leaked threads: {}", LOCAL_ACTIVITY_POOL_SIZE, hangingSockets.size());

      log.info("=== PHASE 4: Query __stack_trace on hung victim workflow ===");
      try {
        String stackTrace = victimStub.query("__stack_trace", String.class);
        log.info("=== __stack_trace result ===");
        for (String line : stackTrace.split("\n")) {
          log.info("  {}", line);
        }
        log.info("=== END __stack_trace ===");

        boolean blockedOnFeatureGet =
            stackTrace.contains("Feature.get")
                || stackTrace.contains("CompletablePromiseImpl.get")
                || stackTrace.contains("BLOCKED");
        boolean inLocalActivity =
            stackTrace.contains("LocalActivityInvocationHandler")
                || stackTrace.contains("triggerSettleAppFeesWorkflow");

        log.info("--- Stack Trace Analysis ---");
        log.info("  Contains BLOCKED/Feature.get           : {}", blockedOnFeatureGet);
        log.info("  Contains LocalActivityInvocationHandler: {}", inLocalActivity);

        if (blockedOnFeatureGet && inLocalActivity) {
          log.warn("  *** MATCHES PRODUCTION STACK TRACE ***");
          log.warn("  *** Workflow BLOCKED on Feature.get — local activity never started ***");
        }
      } catch (Exception qe) {
        log.error("Failed to query __stack_trace: {}", qe.getMessage(), qe);
      }

    } catch (Exception e) {
      log.info("Victim FAILED: {} — increase FILLER_WORKFLOW_COUNT", e.getClass().getSimpleName());
      fail("Expected victim stuck but failed with ActivityFailure.");
    }
  }

  // -------------------------------------------------------------------------
  // Test 2: verifies whether scheduleToCloseTimeout prevents the hang
  // -------------------------------------------------------------------------

  @Test
  public void testScheduleToCloseTimeoutBypassesHang() throws InterruptedException {
    WorkflowClient client = testWorkflowRuleWithScheduleTimeout.getWorkflowClient();
    String taskQueue = testWorkflowRuleWithScheduleTimeout.getTaskQueue();

    log.info(
        "=== PHASE 1: Start {} filler workflows to exhaust pool (size={}) ===",
        FILLER_WORKFLOW_COUNT,
        LOCAL_ACTIVITY_POOL_SIZE);

    for (int i = 0; i < FILLER_WORKFLOW_COUNT; i++) {
      String workflowId = "stc-filler-workflow-" + i;
      PoolExhaustionWorkflow w =
          client.newWorkflowStub(
              PoolExhaustionWorkflow.class,
              WorkflowOptions.newBuilder()
                  .setTaskQueue(taskQueue)
                  .setWorkflowId(workflowId)
                  .setWorkflowExecutionTimeout(Duration.ofSeconds(60))
                  .build());
      WorkflowClient.start(w::run, "stc-filler-payment-" + i);
      log.info("Started filler workflow: {}", workflowId);
    }

    log.info("Waiting 8s for filler workflows to exhaust pool...");
    Thread.sleep(8_000);

    log.info("=== RELEVANT THREAD DUMP ===");

    Thread.getAllStackTraces()
        .forEach(
            (thread, stack) -> {
              String threadName = thread.getName();

              if (threadName.contains("LocalActivitySlotSupplierQueue")
                  || threadName.contains("LocalActivity")
                  || threadName.contains("Workflow")
                  || threadName.contains("activity")) {
                log.info("Thread: {} | State: {}", threadName, thread.getState());

                for (StackTraceElement element : stack) {
                  log.info("    at {}", element);
                }
              }
            });

    log.info("=== END RELEVANT THREAD DUMP ===");

    log.info(
        "Pool size: {} — leaked threads: {} — pool is {}",
        LOCAL_ACTIVITY_POOL_SIZE,
        hangingSockets.size(),
        hangingSockets.size() >= LOCAL_ACTIVITY_POOL_SIZE ? "EXHAUSTED ✓" : "not yet exhausted");

    log.info("=== PHASE 2: Start VICTIM workflow WITH scheduleToCloseTimeout=5s ===");

    String victimId = "stc-victim-workflow";
    PoolExhaustionWorkflow victim =
        client.newWorkflowStub(
            PoolExhaustionWorkflow.class,
            WorkflowOptions.newBuilder()
                .setTaskQueue(taskQueue)
                .setWorkflowId(victimId)
                .setWorkflowExecutionTimeout(Duration.ofSeconds(60))
                .build());
    WorkflowClient.start(victim::run, "stc-victim-payment");
    log.info("Started victim workflow: {}", victimId);

    log.info(
        "Waiting 15s — victim should FAIL with scheduleToClose timeout if workaround works...");
    Thread.sleep(15_000);

    log.info("=== PHASE 3: Inspect victim event history ===");
    printWorkflowHistory(client, victimId);

    WorkflowStub victimStub =
        // client.newUntypedWorkflowStub(victimId, Optional.empty(), Optional.empty());
        client.newUntypedWorkflowStub(
            WorkflowTargetOptions.newBuilder().setWorkflowId(victimId).build());

    // try {
    //   victimStub.getResult(500, TimeUnit.MILLISECONDS, String.class);
    //   fail("Expected victim to fail with timeout but it completed successfully.");

    // } catch (java.util.concurrent.TimeoutException e) {
    //   // Still running after 15s — scheduleToCloseTimeout did NOT fire
    //   log.error("=== WORKAROUND FAILED — victim still HANGING after 15s ===");
    //   log.error("scheduleToCloseTimeout does NOT protect against pool exhaustion hang");

    //   try {
    //     String stackTrace = victimStub.query("__stack_trace", String.class);
    //     log.error("Stack trace of still-hung victim:");
    //     for (String line : stackTrace.split("\n")) {
    //       log.error("  {}", line);
    //     }
    //   } catch (Exception qe) {
    //     log.error("Failed to query __stack_trace: {}", qe.getMessage());
    //   }

    // fail("scheduleToCloseTimeout did not prevent the hang — workaround is ineffective.");

    // catch (Exception e) {
    //   String exMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    //   boolean isTimeout =
    //       exMsg.contains("scheduleToClose")
    //           || exMsg.contains("TIMEOUT")
    //           || exMsg.contains("TimeoutFailure")
    //           || exMsg.contains("timed out");

    //   if (isTimeout) {
    //     log.info("=== WORKAROUND CONFIRMED ===");
    //     log.info("Victim FAILED with timeout as expected: {}", exMsg);
    //     log.info("scheduleToCloseTimeout fires even when local activity never starts");
    //     log.info("Workflow did NOT hang — it failed cleanly and is recoverable");
    //   } else {
    //     log.warn("Victim failed but NOT with a timeout — unexpected: {}", exMsg);
    //     log.warn("Review failure reason — may still indicate a bug");
    //   }
    // }
    try {
      victimStub.getResult(15, TimeUnit.SECONDS, String.class);
      fail("Expected victim to fail with ScheduleToClose timeout but it completed successfully.");

    } catch (java.util.concurrent.TimeoutException e) {
      fail(
          "Client-side wait timed out before the workflow's ScheduleToClose timeout was observed.");

    } catch (Exception e) {
      Throwable cause = e;
      boolean scheduleToCloseTimeout = false;

      while (cause != null) {
        if (cause instanceof TimeoutFailure) {
          TimeoutFailure timeoutFailure = (TimeoutFailure) cause;

          if (timeoutFailure.getTimeoutType() == TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_CLOSE) {
            scheduleToCloseTimeout = true;
            break;
          }
        }

        cause = cause.getCause();
      }

      if (!scheduleToCloseTimeout) {
        fail("Expected ScheduleToClose timeout, but received: " + e);
      }

      log.info("=== SCHEDULE_TO_CLOSE TIMEOUT VERIFIED ===");
      log.info("Victim workflow failed with the expected timeout type.");
    }
  }

  // -------------------------------------------------------------------------
  // Helpers
  // -------------------------------------------------------------------------

  private void printWorkflowHistory(WorkflowClient client, String workflowId) {
    try {
      WorkflowServiceStubs serviceStubs = client.getWorkflowServiceStubs();
      String namespace = client.getOptions().getNamespace();

      GetWorkflowExecutionHistoryResponse response =
          serviceStubs
              .blockingStub()
              .getWorkflowExecutionHistory(
                  GetWorkflowExecutionHistoryRequest.newBuilder()
                      .setNamespace(namespace)
                      .setExecution(
                          WorkflowExecution.newBuilder().setWorkflowId(workflowId).build())
                      .build());

      List<HistoryEvent> events = response.getHistory().getEventsList();
      log.info("=== EVENT HISTORY for [{}] — {} event(s) ===", workflowId, events.size());
      for (HistoryEvent event : events) {
        log.info(
            "  [{}] {} {}", event.getEventId(), event.getEventType().name(), extractDetail(event));
      }

      boolean hasMarker =
          events.stream().anyMatch(e -> e.getEventType() == EventType.EVENT_TYPE_MARKER_RECORDED);
      boolean isFailed =
          events.stream()
              .anyMatch(e -> e.getEventType() == EventType.EVENT_TYPE_WORKFLOW_EXECUTION_FAILED);
      boolean isRunning =
          !isFailed
              && events.stream()
                  .noneMatch(
                      e -> e.getEventType() == EventType.EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED);

      log.info("--- Analysis ---");
      log.info("  MARKER_RECORDED present : {} (false = local activity never started)", hasMarker);
      log.info("  Workflow still RUNNING  : {} (true = production hang confirmed)", isRunning);
      log.info("  Workflow FAILED         : {}", isFailed);
      if (isRunning && !hasMarker) {
        log.warn("  *** SMOKING GUN: local activity never started — pool exhausted ***");
      }
      log.info("=== END EVENT HISTORY ===");
    } catch (Exception e) {
      log.error("Failed to fetch history for [{}]: {}", workflowId, e.getMessage());
    }
  }

  private String extractDetail(HistoryEvent event) {
    switch (event.getEventType()) {
      case EVENT_TYPE_WORKFLOW_EXECUTION_STARTED:
        return "workflowType="
            + event.getWorkflowExecutionStartedEventAttributes().getWorkflowType().getName();
      case EVENT_TYPE_WORKFLOW_TASK_SCHEDULED:
        return "attempt=" + event.getWorkflowTaskScheduledEventAttributes().getAttempt();
      case EVENT_TYPE_MARKER_RECORDED:
        return "markerName=" + event.getMarkerRecordedEventAttributes().getMarkerName();
      case EVENT_TYPE_WORKFLOW_EXECUTION_FAILED:
        return "failure="
            + event.getWorkflowExecutionFailedEventAttributes().getFailure().getMessage();
      case EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED:
        return "[COMPLETED]";
      default:
        return "";
    }
  }
}
