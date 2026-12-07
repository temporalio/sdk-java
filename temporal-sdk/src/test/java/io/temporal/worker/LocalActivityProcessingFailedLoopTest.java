package io.temporal.worker;

import static org.junit.Assert.*;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import io.temporal.activity.LocalActivityOptions;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.enums.v1.WorkflowExecutionStatus;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest;
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryRequest;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.tuning.*;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;

/**
 * Experiment: does {@code processingFailed} recover a Local Activity whose dispatch fails while the
 * executor is saturated, or does it produce an unbounded Workflow Task failure/replay loop?
 *
 * <p>Setup: a real permit is granted once so a blocking activity occupies the only executor thread.
 * Every subsequent {@code reserveSlot} throws a non-{@code RejectedExecutionException}, which
 * {@code LocalActivitySlotSupplierQueue.processQueue} routes to {@code processingFailed} (the path
 * a reviewer proposed as a stagnation-recovery mechanism). If the hypothesis is correct, the
 * victim's dispatch error fails the WFT, the server reschedules it, replay re-dispatches the LA
 * into the same refusal, and history accumulates WORKFLOW_TASK_FAILED events indefinitely.
 */
public class LocalActivityProcessingFailedLoopTest {

  private static final long OBSERVATION_WINDOW_MS = 40_000;
  private static final int MIN_FAILED_WFT_EVENTS = 3;
  // One grant for the blocker plus this many refused victim dispatches proves replay redispatch.
  private static final int MIN_REDISPATCHES = 5;

  private final CountDownLatch blockerStarted = new CountDownLatch(1);
  private final CountDownLatch releaseBlocker = new CountDownLatch(1);
  private final AtomicInteger victimInvocations = new AtomicInteger();

  private final RefusingSlotSupplier localActivitySlotSupplier = new RefusingSlotSupplier(1);

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkerOptions(
              WorkerOptions.newBuilder()
                  .setWorkerTuner(
                      new CompositeTuner(
                          new FixedSizeSlotSupplier<WorkflowSlotInfo>(10),
                          new FixedSizeSlotSupplier<ActivitySlotInfo>(10),
                          localActivitySlotSupplier,
                          new FixedSizeSlotSupplier<NexusSlotInfo>(10)))
                  .build())
          .setActivityImplementations(new TestActivityImpl())
          .setWorkflowTypes(TestWorkflowImpl.class)
          .setUseTimeskipping(false)
          .build();

  @After
  public void cleanup() {
    releaseBlocker.countDown();
  }

  @Test(timeout = 90_000)
  public void processingFailedCausesWorkflowTaskReplayLoop() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    // Occupy the only LA slot and the only executor thread with a blocked activity.
    WorkflowStub blocker = startWorkflow(client, taskQueue, "blocker-wf", "block");
    assertTrue("blocking activity never started", blockerStarted.await(10, TimeUnit.SECONDS));

    // The victim's dispatch now fails at reserveSlot, producing processingFailed.
    WorkflowStub victim = startWorkflow(client, taskQueue, "victim-wf", "victim");

    // Observe the loop: each cycle re-dispatches the LA (reserveSlot call) and produces one
    // unsuccessful workflow task in history. The SDK reports a WFT failure only for attempt 1
    // and lets subsequent attempts die by server-side timeout (~10s each), so progress is
    // measured on both counters. Poll until both pass their bounds or the window expires.
    long deadline = System.currentTimeMillis() + OBSERVATION_WINDOW_MS;
    int unsuccessfulWfts = 0;
    while (System.currentTimeMillis() < deadline
        && (localActivitySlotSupplier.calls.get() < MIN_REDISPATCHES
            || (unsuccessfulWfts = countUnsuccessfulWorkflowTasks(client, "victim-wf"))
                < MIN_FAILED_WFT_EVENTS)) {
      Thread.sleep(500);
    }
    unsuccessfulWfts =
        Math.max(unsuccessfulWfts, countUnsuccessfulWorkflowTasks(client, "victim-wf"));

    // Evidence 1: the victim never received a result — it stays RUNNING.
    try {
      victim.getResult(2, TimeUnit.SECONDS, String.class);
      fail("victim completed unexpectedly");
    } catch (TimeoutException expected) {
      // still running
    }
    assertEquals(
        WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING, getStatus(client, "victim-wf"));

    // Evidence 2: the LA was re-dispatched across multiple replays (call 1 was the blocker's).
    assertTrue(
        "expected >= "
            + MIN_REDISPATCHES
            + " reserveSlot calls (replay redispatch), got "
            + localActivitySlotSupplier.calls.get(),
        localActivitySlotSupplier.calls.get() >= MIN_REDISPATCHES);

    // Evidence 3: history accumulates failed/timed-out workflow tasks — the loop persists.
    assertTrue(
        "expected >= "
            + MIN_FAILED_WFT_EVENTS
            + " failed/timed-out workflow tasks, got "
            + unsuccessfulWfts,
        unsuccessfulWfts >= MIN_FAILED_WFT_EVENTS);

    // Evidence 4: victim user code never ran — dispatch failed before the executor every time.
    assertEquals(0, victimInvocations.get());

    // Cleanup: terminate both still-running workflows.
    victim.terminate("experiment end");
    blocker.terminate("experiment end");
  }

  private WorkflowStub startWorkflow(
      WorkflowClient client, String taskQueue, String workflowId, String input) {
    WorkflowStub workflow =
        client.newUntypedWorkflowStub(
            "TestWorkflow",
            WorkflowOptions.newBuilder().setTaskQueue(taskQueue).setWorkflowId(workflowId).build());
    workflow.start(input);
    return workflow;
  }

  private WorkflowExecutionStatus getStatus(WorkflowClient client, String workflowId) {
    return client
        .getWorkflowServiceStubs()
        .blockingStub()
        .describeWorkflowExecution(
            DescribeWorkflowExecutionRequest.newBuilder()
                .setNamespace(client.getOptions().getNamespace())
                .setExecution(
                    io.temporal.api.common.v1.WorkflowExecution.newBuilder()
                        .setWorkflowId(workflowId)
                        .build())
                .build())
        .getWorkflowExecutionInfo()
        .getStatus();
  }

  private int countUnsuccessfulWorkflowTasks(WorkflowClient client, String workflowId) {
    int count = 0;
    for (HistoryEvent event :
        client
            .getWorkflowServiceStubs()
            .blockingStub()
            .getWorkflowExecutionHistory(
                GetWorkflowExecutionHistoryRequest.newBuilder()
                    .setNamespace(client.getOptions().getNamespace())
                    .setExecution(
                        io.temporal.api.common.v1.WorkflowExecution.newBuilder()
                            .setWorkflowId(workflowId)
                            .build())
                    .build())
            .getHistory()
            .getEventsList()) {
      if (event.getEventType() == EventType.EVENT_TYPE_WORKFLOW_TASK_FAILED
          || event.getEventType() == EventType.EVENT_TYPE_WORKFLOW_TASK_TIMED_OUT) {
        count++;
      }
    }
    return count;
  }

  /**
   * Grants the first reservation (so the blocker occupies the real executor thread) and throws a
   * non-RejectedExecutionException for every subsequent one — simulating a saturated/dispatch-
   * failing pool that routes to {@code processingFailed} instead of the REE→STS path.
   */
  static class RefusingSlotSupplier extends FixedSizeSlotSupplier<LocalActivitySlotInfo> {
    final AtomicInteger calls = new AtomicInteger();

    RefusingSlotSupplier(int numSlots) {
      super(numSlots);
    }

    @Override
    public SlotSupplierFuture reserveSlot(SlotReserveContext<LocalActivitySlotInfo> ctx)
        throws Exception {
      if (calls.incrementAndGet() == 1) {
        return super.reserveSlot(ctx);
      }
      throw new RuntimeException("simulated local activity dispatch failure");
    }
  }

  @ActivityInterface
  public interface TestActivity {
    @ActivityMethod
    String execute(String input);
  }

  public class TestActivityImpl implements TestActivity {
    @Override
    public String execute(String input) {
      if ("block".equals(input)) {
        blockerStarted.countDown();
        try {
          releaseBlocker.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return "block";
      }
      victimInvocations.incrementAndGet();
      return "victim";
    }
  }

  @WorkflowInterface
  public interface TestWorkflow {
    @WorkflowMethod
    String run(String input);
  }

  public static class TestWorkflowImpl implements TestWorkflow {
    @Override
    public String run(String input) {
      TestActivity activities =
          Workflow.newLocalActivityStub(
              TestActivity.class,
              LocalActivityOptions.newBuilder()
                  .setScheduleToCloseTimeout(Duration.ofSeconds(120))
                  .build());
      return activities.execute(input);
    }
  }
}
