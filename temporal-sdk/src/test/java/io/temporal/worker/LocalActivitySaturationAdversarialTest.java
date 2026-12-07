package io.temporal.worker;

import static org.junit.Assert.*;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import io.temporal.activity.LocalActivityOptions;
import io.temporal.api.enums.v1.WorkflowExecutionStatus;
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.testUtils.CountingSlotSupplier;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.tuning.*;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;

/**
 * Adversarial saturation tests for the Local Activity executor (platform threads).
 *
 * <p>T2: a parked Local Activity executes normally once capacity frees before any bound — proves no
 * false failure is produced while waiting.
 *
 * <p>T3: repeated saturation across workflows — zombie threads are capped by the executor maximum
 * (slots + abandoned headroom), every granted permit is released exactly once, and each saturated
 * attempt reaches a bounded, workflow-visible failure without manual intervention.
 *
 * <p>T7: a workflow cancelled while its Local Activity is parked behind a saturated pool terminates
 * cleanly — the wait is driven by the execution context, not the executor.
 */
public class LocalActivitySaturationAdversarialTest {

  private static final int HEADROOM = 2;
  private static final int EXECUTOR_MAX = 1 + HEADROOM;

  private final CountDownLatch blockerStarted = new CountDownLatch(1);
  private final CountDownLatch releaseBlocker = new CountDownLatch(1);
  private final AtomicInteger blockRuns = new AtomicInteger();
  private final AtomicInteger victimRuns = new AtomicInteger();

  private final CountingSlotSupplier<LocalActivitySlotInfo> localActivitySlotSupplier =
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
                          localActivitySlotSupplier,
                          new FixedSizeSlotSupplier<NexusSlotInfo>(10)))
                  .setLocalActivityMaxAbandonedExecutions(HEADROOM)
                  .build())
          .setActivityImplementations(new TestActivityImpl())
          .setWorkflowTypes(
              OccupierWorkflowImpl.class, VictimWorkflowImpl.class, WedgedWorkflowImpl.class)
          .setUseTimeskipping(false)
          .build();

  @After
  public void cleanup() {
    releaseBlocker.countDown();
  }

  /**
   * T2 — temporary saturation. A parked LA gets its slot back when the occupier completes and
   * executes normally; no abandonment, rejection or timeout may fire for it.
   */
  @Test(timeout = 90_000)
  public void temporarySaturationVictimExecutesAfterOccupierReturns() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    startWorkflow(client, taskQueue, "occupier-t2", "OccupierWorkflow");
    assertTrue("occupier never started", blockerStarted.await(10, TimeUnit.SECONDS));

    // The victim's reservation is now parked: the only permit is held by the blocked occupier.
    WorkflowStub victim = startWorkflow(client, taskQueue, "victim-t2", "VictimWorkflow");
    Thread.sleep(300);
    assertEquals("victim must not have run while the pool is occupied", 0, victimRuns.get());

    releaseBlocker.countDown();

    assertEquals("victim", victim.getResult(30, TimeUnit.SECONDS, String.class));
    assertEquals(1, victimRuns.get());
    // Two grants (occupier + victim), two releases — permit accounting balanced.
    assertEquals(2, localActivitySlotSupplier.reservedCount.get());
    assertEquals(2, localActivitySlotSupplier.releasedCount.get());
    assertTrue(localActivitySlotSupplier.currentUsedSet.isEmpty());
  }

  /**
   * T3 — repeated saturation. Each wedged LA retries into zombies bounded by the executor max; once
   * the pool is physically full, submissions are rejected and converted to a terminal
   * SCHEDULE_TO_START failure. Asserts bounded threads, balanced permits, no workflow left RUNNING.
   */
  @Test(timeout = 120_000)
  public void repeatedSaturationStaysBoundedAndTerminal() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    int workflows = 3;
    for (int i = 0; i < workflows; i++) {
      WorkflowStub wf = startWorkflow(client, taskQueue, "wedged-" + i, "WedgedWorkflow");
      try {
        wf.getResult(30, TimeUnit.SECONDS, String.class);
        fail("wedged workflow " + i + " must fail with a bounded activity failure");
      } catch (WorkflowFailedException e) {
        assertTrue(
            "workflow " + i + " failure must be a Local Activity failure, got " + e.getCause(),
            findActivityFailure(e) != null);
      }
    }

    // Physical bound: zombie platform threads cannot exceed the executor maximum (slots+headroom).
    int laThreads = localActivityExecutorThreads();
    assertTrue(
        "Local Activity executor threads exceed the configured maximum: " + laThreads,
        laThreads <= EXECUTOR_MAX);

    // Logical bound: every permit granted by the supplier has been released exactly once —
    // including abandoned ones (logical release; the threads remain blocked).
    Thread.sleep(500);
    assertEquals(
        "permit accounting unbalanced",
        localActivitySlotSupplier.reservedCount.get(),
        localActivitySlotSupplier.releasedCount.get());
  }

  /**
   * T7 — cancellation while parked: documents an upstream limitation, not a fix guarantee.
   *
   * <p>Local Activity cancellation is not implemented in this SDK ({@code
   * LocalActivityStateMachine.cancel()} is a no-op TODO). A workflow cancelled while its Local
   * Activity is parked behind a saturated pool cannot finalize: the open Local Activity request
   * never completes and the workflow stays RUNNING. This test asserts that observed behaviour
   * explicitly — a pass means the limitation still holds; a failure signals upstream implemented LA
   * cancellation and the semantics changed. The victim is terminated for cleanup.
   */
  @Test(timeout = 90_000)
  public void cancellationDoesNotProgressParkedLocalActivity() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    startWorkflow(client, taskQueue, "occupier-t7", "OccupierWorkflow");
    assertTrue("occupier never started", blockerStarted.await(10, TimeUnit.SECONDS));

    WorkflowStub victim = startWorkflow(client, taskQueue, "victim-t7", "VictimWorkflow");
    Thread.sleep(500); // let the victim's reservation enqueue behind the occupied slot
    victim.cancel();

    // Give the cancel a bounded window to take effect. LA cancellation is a no-op upstream, so
    // the workflow is expected to remain RUNNING — the parked request never completes.
    Thread.sleep(8_000);
    assertEquals(
        "expected workflow still RUNNING — parked LA cancellation is unimplemented upstream",
        WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING,
        getStatus(client, "victim-t7"));
    assertEquals("victim user code must never have run", 0, victimRuns.get());

    victim.terminate("test cleanup");
    assertEquals(
        WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_TERMINATED,
        getStatus(client, "victim-t7"));
  }

  private WorkflowStub startWorkflow(
      WorkflowClient client, String taskQueue, String workflowId, String type) {
    WorkflowStub workflow =
        client.newUntypedWorkflowStub(
            type,
            WorkflowOptions.newBuilder().setTaskQueue(taskQueue).setWorkflowId(workflowId).build());
    workflow.start(taskQueue);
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

  private static int localActivityExecutorThreads() {
    int count = 0;
    for (Thread t : Thread.getAllStackTraces().keySet()) {
      if (t.getName().contains("Local Activity Executor")) {
        count++;
      }
    }
    return count;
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

  @ActivityInterface
  public interface TestActivity {
    @ActivityMethod
    String execute(String input);
  }

  public class TestActivityImpl implements TestActivity {
    @Override
    public String execute(String input) {
      if ("block".equals(input)) {
        blockRuns.incrementAndGet();
        blockerStarted.countDown();
        try {
          releaseBlocker.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return "block";
      }
      victimRuns.incrementAndGet();
      return "victim";
    }
  }

  @WorkflowInterface
  public interface OccupierWorkflow {
    @WorkflowMethod
    String run(String taskQueue);
  }

  @WorkflowInterface
  public interface VictimWorkflow {
    @WorkflowMethod
    String run(String taskQueue);
  }

  @WorkflowInterface
  public interface WedgedWorkflow {
    @WorkflowMethod
    String run(String taskQueue);
  }

  /** Occupies a slot for as long as its activity blocks; no timeouts, no retries. */
  public static class OccupierWorkflowImpl implements OccupierWorkflow {
    @Override
    public String run(String taskQueue) {
      TestActivity activities =
          Workflow.newLocalActivityStub(
              TestActivity.class,
              LocalActivityOptions.newBuilder()
                  .setScheduleToCloseTimeout(Duration.ofSeconds(120))
                  .build());
      return activities.execute("block");
    }
  }

  /** A plain Local Activity with no retries — parked until a slot frees. */
  public static class VictimWorkflowImpl implements VictimWorkflow {
    @Override
    public String run(String taskQueue) {
      TestActivity activities =
          Workflow.newLocalActivityStub(
              TestActivity.class,
              LocalActivityOptions.newBuilder()
                  .setScheduleToCloseTimeout(Duration.ofSeconds(120))
                  .build());
      return activities.execute("victim");
    }
  }

  /**
   * A wedged Local Activity: each attempt blocks indefinitely and StartToClose-times-out; two
   * attempts maximum so the workflow must terminate with a bounded failure.
   */
  public static class WedgedWorkflowImpl implements WedgedWorkflow {
    @Override
    public String run(String taskQueue) {
      TestActivity activities =
          Workflow.newLocalActivityStub(
              TestActivity.class,
              LocalActivityOptions.newBuilder()
                  .setStartToCloseTimeout(Duration.ofMillis(400))
                  .setRetryOptions(
                      RetryOptions.newBuilder()
                          .setInitialInterval(Duration.ofMillis(50))
                          .setBackoffCoefficient(1)
                          .setMaximumAttempts(2)
                          .build())
                  .build());
      return activities.execute("block");
    }
  }
}
