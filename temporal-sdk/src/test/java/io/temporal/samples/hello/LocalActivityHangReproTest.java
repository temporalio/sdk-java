package io.temporal.samples.hello;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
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
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.client.WorkflowTargetOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.TimeoutFailure;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.testing.TestWorkflowRule;
import io.temporal.worker.WorkerOptions;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;
import java.util.Collections;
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

  // Comfortably above the ~5s bounded-offer rejection path but below the victim's 60s workflow
  // execution timeout, so termination via the outer timeout cannot satisfy the recovery assertion.
  private static final long WORKFLOW_TIMEOUT_MASK_BOUND_MS = 30_000;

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
  // Test 1: pool exhaustion must produce a recoverable outcome, not a hang
  // -------------------------------------------------------------------------

  /**
   * Regression for https://github.com/temporalio/sdk-java/issues/2823 — previously the victim
   * workflow hung permanently: its local activity could never obtain an execution thread, its
   * workflow task never failed, and only a scheduleToClose timeout or manual reset could recover
   * it. With timed-out permit abandonment enabled by default and bounded offer rejection failing
   * dispatches as scheduleToStart timeouts, the victim must now terminate with a timeout failure
   * that Temporal can observe and retry — never an unrecoverable stall.
   */
  @Test
  public void testPoolExhaustionRecoversVictimWorkflow() throws InterruptedException {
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
    long victimStartMillis = System.currentTimeMillis();

    log.info("=== PHASE 3: victim must recover — fail with a timeout, not hang ===");
    printWorkflowHistory(client, victimId);

    WorkflowStub victimStub =
        client.newUntypedWorkflowStub(
            WorkflowTargetOptions.newBuilder().setWorkflowId(victimId).build());

    try {
      String result = victimStub.getResult(60, TimeUnit.SECONDS, String.class);
      fail("Victim workflow unexpectedly completed: " + result);
    } catch (java.util.concurrent.TimeoutException e) {
      fail(
          "Victim workflow still hanging after 60s — the pool exhaustion starvation of issue #2823"
              + " is not fixed");
    } catch (WorkflowFailedException e) {
      // The victim has a 60s workflow execution timeout. If the failure arrived only through that
      // outer timeout instead of the Local Activity rejection path, the elapsed time reaches ~60s
      // and this assertion exposes the masking. The schedule-to-start rejection produces the
      // failure within seconds.
      long elapsedMillis = System.currentTimeMillis() - victimStartMillis;
      assertTrue(
          "victim terminated only via the outer workflow execution timeout — the Local Activity"
              + " recovery path did not execute. elapsed="
              + elapsedMillis
              + "ms",
          elapsedMillis < WORKFLOW_TIMEOUT_MASK_BOUND_MS);

      // The failure must be attributed to the Local Activity itself, not a workflow-level timeout.
      ActivityFailure activityFailure = findActivityFailure(e);
      assertTrue(
          "victim failure must be a Local Activity failure, got: " + e.getCause(),
          activityFailure != null);
      assertEquals(
          "victim's Local Activity type",
          "TriggerSettleAppFeesWorkflow",
          activityFailure.getActivityType());
      // Executor saturation produces TIMEOUT_TYPE_SCHEDULE_TO_START. A generic TimeoutFailure is
      // not sufficient — startToClose, scheduleToClose, or the workflow execution timeout must not
      // satisfy this assertion.
      assertEquals(
          "victim must fail with the schedule-to-start timeout produced by executor rejection",
          TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_START,
          getActivityTimeoutType(e));

      // The Local Activity layer must have recorded its terminal result in history.
      List<HistoryEvent> events = printWorkflowHistory(client, victimId);
      assertTrue(
          "victim's Local Activity failure must be recorded as a LocalActivity marker",
          events.stream()
              .anyMatch(
                  ev ->
                      ev.getEventType() == EventType.EVENT_TYPE_MARKER_RECORDED
                          && "LocalActivity"
                              .equals(ev.getMarkerRecordedEventAttributes().getMarkerName())));

      log.info(
          "=== RECOVERY VERIFIED — victim failed with a scheduleToStart Local Activity timeout ===");
      log.info(
          "Pool size: {} — leaked threads: {}", LOCAL_ACTIVITY_POOL_SIZE, hangingSockets.size());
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

  private List<HistoryEvent> printWorkflowHistory(WorkflowClient client, String workflowId) {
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
      return events;
    } catch (Exception e) {
      log.error("Failed to fetch history for [{}]: {}", workflowId, e.getMessage());
      return Collections.emptyList();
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

  private static ActivityFailure findActivityFailure(Throwable e) {
    while (e != null) {
      if (e instanceof ActivityFailure) {
        return (ActivityFailure) e;
      }
      e = e.getCause();
    }
    return null;
  }

  private static TimeoutType getActivityTimeoutType(Throwable e) {
    boolean sawActivityFailure = false;
    while (e != null) {
      if (e instanceof ActivityFailure) {
        sawActivityFailure = true;
      }
      if (e instanceof TimeoutFailure && sawActivityFailure) {
        return ((TimeoutFailure) e).getTimeoutType();
      }
      e = e.getCause();
    }
    return null;
  }
}
