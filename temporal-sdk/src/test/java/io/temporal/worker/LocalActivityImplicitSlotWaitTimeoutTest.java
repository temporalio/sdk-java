package io.temporal.worker;

import static org.junit.Assert.*;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import io.temporal.activity.LocalActivityOptions;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.enums.v1.TimeoutType;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryRequest;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.RetryOptions;
import io.temporal.failure.TimeoutFailure;
import io.temporal.testUtils.CountingSlotSupplier;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.tuning.*;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;

/**
 * Covers the implicit schedule-to-start slot-wait bound: when a Local Activity configures neither
 * scheduleToStart nor scheduleToClose, the SDK default bounds its wait for an execution slot. When
 * scheduleToClose is configured, it already bounds the wait and the implicit default must not
 * shorten it.
 */
public class LocalActivityImplicitSlotWaitTimeoutTest {

  private final CountDownLatch blockerStarted = new CountDownLatch(1);
  private final CountDownLatch releaseBlocker = new CountDownLatch(1);

  private final CountingSlotSupplier<LocalActivitySlotInfo> slotSupplier =
      new CountingSlotSupplier<>(1);

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkerOptions(
              WorkerOptions.newBuilder()
                  .setWorkerTuner(
                      new CompositeTuner(
                          new FixedSizeSlotSupplier<WorkflowSlotInfo>(10),
                          new FixedSizeSlotSupplier<ActivitySlotInfo>(10),
                          slotSupplier,
                          new FixedSizeSlotSupplier<NexusSlotInfo>(10)))
                  .build())
          .setActivityImplementations(new TestActivityImpl(blockerStarted, releaseBlocker))
          .setWorkflowTypes(TestWorkflowImpl.class)
          .setUseTimeskipping(false)
          .build();

  @After
  public void releaseBlockingActivity() {
    releaseBlocker.countDown();
  }

  @Test(timeout = 90_000)
  public void implicitDefaultProducesScheduleToStartTimeout() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    start(client, taskQueue, "blocker", "block");
    assertTrue(blockerStarted.await(10, TimeUnit.SECONDS));

    // No scheduleToStart and no scheduleToClose: the implicit default bounds the slot wait.
    WorkflowStub victim = start(client, taskQueue, "victim", "no-timeouts");
    try {
      victim.getResult(75, TimeUnit.SECONDS, String.class);
      fail("victim should fail with a scheduleToStart timeout");
    } catch (WorkflowFailedException e) {
      assertTrue(e.toString(), hasTimeoutType(e, TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_START));
    }

    // The timeout is execution-final and does not release the blocked user's slot.
    assertEquals(0, slotSupplier.releasedCount.get());
    assertEquals(1, slotSupplier.usedCount.get());
  }

  @Test(timeout = 120_000)
  public void scheduleToCloseSuppressesImplicitDefault() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    start(client, taskQueue, "blocker", "block");
    assertTrue(blockerStarted.await(10, TimeUnit.SECONDS));

    // scheduleToClose (35s) is longer than the implicit default (30s). If the implicit default
    // were applied it would fire first as TIMEOUT_TYPE_SCHEDULE_TO_START; the gate must suppress
    // it so the recorded failure is TIMEOUT_TYPE_SCHEDULE_TO_CLOSE.
    WorkflowStub victim = start(client, taskQueue, "victim-s2c", "s2c-long");
    try {
      victim.getResult(75, TimeUnit.SECONDS, String.class);
      fail("victim should fail with a scheduleToClose timeout");
    } catch (WorkflowFailedException e) {
      assertTrue(e.toString(), hasTimeoutType(e, TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_CLOSE));
    }
  }

  @Test(timeout = 90_000)
  public void outerWorkflowExecutionTimeoutWinsOverImplicitDefault() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    start(client, taskQueue, "blocker", "block");
    assertTrue(blockerStarted.await(10, TimeUnit.SECONDS));

    // The workflow's own 8s execution timeout is shorter than the implicit 30s slot-wait bound,
    // so the workflow must terminate via WORKFLOW_EXECUTION_TIMED_OUT before any Local Activity
    // scheduleToStart failure can be recorded.
    String victimId = "victim-outer-timeout";
    WorkflowStub victim =
        client.newUntypedWorkflowStub(
            "TestWorkflow",
            WorkflowOptions.newBuilder()
                .setTaskQueue(taskQueue)
                .setWorkflowId(victimId)
                .setWorkflowExecutionTimeout(Duration.ofSeconds(8))
                .build());
    victim.start("no-timeouts");
    long start = System.currentTimeMillis();
    Exception failure = null;
    try {
      victim.getResult(30, TimeUnit.SECONDS, String.class);
      fail("victim should have timed out");
    } catch (Exception e) {
      failure = e;
    }
    assertTrue(
        "outer workflow timeout should fire well before the implicit 30s bound, elapsed="
            + (System.currentTimeMillis() - start),
        System.currentTimeMillis() - start < 25_000);
    assertFalse(
        "the implicit slot-wait bound must not have produced a Local Activity failure",
        hasTimeoutType(failure, TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_START));

    List<HistoryEvent> events = fetchHistoryEvents(client, victimId);
    assertTrue(
        "history must contain WORKFLOW_EXECUTION_TIMED_OUT",
        events.stream()
            .anyMatch(e -> e.getEventType() == EventType.EVENT_TYPE_WORKFLOW_EXECUTION_TIMED_OUT));
    assertFalse(
        "no Local Activity marker may be recorded after the workflow timed out",
        events.stream()
            .anyMatch(
                e ->
                    e.getEventType() == EventType.EVENT_TYPE_MARKER_RECORDED
                        && "LocalActivity"
                            .equals(e.getMarkerRecordedEventAttributes().getMarkerName())));
  }

  @Test(timeout = 60_000)
  public void slotFreeBeforeTimeoutExecutes() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    // No blocker: the slot is free, so even the implicit default never fires.
    assertEquals(
        "quick",
        start(client, taskQueue, "quick", "quick").getResult(30, TimeUnit.SECONDS, String.class));
  }

  private static WorkflowStub start(
      WorkflowClient client, String taskQueue, String workflowId, String input) {
    WorkflowStub workflow =
        client.newUntypedWorkflowStub(
            "TestWorkflow",
            WorkflowOptions.newBuilder().setTaskQueue(taskQueue).setWorkflowId(workflowId).build());
    workflow.start(input);
    return workflow;
  }

  private static List<HistoryEvent> fetchHistoryEvents(WorkflowClient client, String workflowId) {
    return client
        .getWorkflowServiceStubs()
        .blockingStub()
        .getWorkflowExecutionHistory(
            GetWorkflowExecutionHistoryRequest.newBuilder()
                .setNamespace(client.getOptions().getNamespace())
                .setExecution(WorkflowExecution.newBuilder().setWorkflowId(workflowId).build())
                .build())
        .getHistory()
        .getEventsList();
  }

  private static boolean hasTimeoutType(Throwable e, TimeoutType expected) {
    while (e != null) {
      if (e instanceof TimeoutFailure && ((TimeoutFailure) e).getTimeoutType() == expected) {
        return true;
      }
      e = e.getCause();
    }
    return false;
  }

  @ActivityInterface
  public interface TestActivity {
    @ActivityMethod
    String execute(String input);
  }

  public static class TestActivityImpl implements TestActivity {
    private final CountDownLatch blockerStarted;
    private final CountDownLatch releaseBlocker;

    TestActivityImpl(CountDownLatch blockerStarted, CountDownLatch releaseBlocker) {
      this.blockerStarted = blockerStarted;
      this.releaseBlocker = releaseBlocker;
    }

    @Override
    public String execute(String input) {
      if ("block".equals(input)) {
        blockerStarted.countDown();
        try {
          releaseBlocker.await(90, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return input;
    }
  }

  @WorkflowInterface
  public interface TestWorkflow {
    @WorkflowMethod
    String testWorkflow(String input);
  }

  public static class TestWorkflowImpl implements TestWorkflow {
    @Override
    public String testWorkflow(String input) {
      LocalActivityOptions.Builder options =
          LocalActivityOptions.newBuilder()
              .setStartToCloseTimeout(Duration.ofSeconds(60))
              .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(1).build());
      if ("s2c-long".equals(input)) {
        options.setScheduleToCloseTimeout(Duration.ofSeconds(35));
      }
      return Workflow.newLocalActivityStub(TestActivity.class, options.build()).execute(input);
    }
  }
}
