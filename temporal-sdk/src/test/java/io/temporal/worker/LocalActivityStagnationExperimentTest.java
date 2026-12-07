package io.temporal.worker;

import static org.junit.Assert.*;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import io.temporal.activity.LocalActivityOptions;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.enums.v1.TimeoutType;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryRequest;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.failure.TimeoutFailure;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.tuning.*;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;

/**
 * Experiment 2 — pool-stagnation detection, isolated to a test-side {@link SlotSupplier}.
 *
 * <p>The prototype models waiter-side detection: a pending slot reservation that sees no slot
 * release during its whole wait is declared stagnant. On stagnation the supplier issues an
 * overshoot grant, which lets the attempt reach the real executor where {@code BoundedOfferPolicy}
 * rejects it and the queue maps the rejection to a terminal SCHEDULE_TO_START Local Activity
 * failure — no Workflow Task failure, no replay loop.
 *
 * <p>This is deliberately a supplier-level prototype: production code is untouched. The difference
 * from a real implementation is where the terminal failure originates (an oversubscribed grant +
 * executor rejection vs. directly completing the waiting context with an STS failure).
 */
public class LocalActivityStagnationExperimentTest {

  private static final long STAGNATION_THRESHOLD_MS = 2_000;

  private final CountDownLatch blockerStarted = new CountDownLatch(1);
  private final CountDownLatch releaseBlocker = new CountDownLatch(1);
  private final AtomicInteger victimInvocations = new AtomicInteger();

  private final ScheduledExecutorService detectionScheduler =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "stagnation-detector");
            t.setDaemon(true);
            return t;
          });
  private final StagnatingSlotSupplier localActivitySlotSupplier =
      new StagnatingSlotSupplier(1, STAGNATION_THRESHOLD_MS, detectionScheduler);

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
    detectionScheduler.shutdownNow();
  }

  /** Test A — temporary exhaustion: a slot frees before the threshold; the waiter runs normally. */
  @Test(timeout = 90_000)
  public void temporaryExhaustionResolvesWithoutStagnationFailure() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    startWorkflow(client, taskQueue, "blocker-a", "block");
    assertTrue("blocking activity never started", blockerStarted.await(10, TimeUnit.SECONDS));

    // Victim queues behind the only slot. Release the occupier well before the threshold.
    WorkflowStub victim = startWorkflow(client, taskQueue, "victim-a", "victim");
    Thread.sleep(Math.min(500, STAGNATION_THRESHOLD_MS / 4));
    releaseBlocker.countDown();

    assertEquals("victim", victim.getResult(30, TimeUnit.SECONDS, String.class));
    assertEquals(1, victimInvocations.get());
    assertEquals(
        "stagnation fired despite slot being released",
        0,
        localActivitySlotSupplier.overshootGrants.get());
  }

  /**
   * Test B — permanent exhaustion: no release within the threshold; the waiter gets a bounded,
   * terminal SCHEDULE_TO_START failure with no Workflow Task replay loop.
   */
  @Test(timeout = 90_000)
  public void permanentExhaustionProducesBoundedTerminalFailure() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    startWorkflow(client, taskQueue, "blocker-b", "block");
    assertTrue("blocking activity never started", blockerStarted.await(10, TimeUnit.SECONDS));

    WorkflowStub victim = startWorkflow(client, taskQueue, "victim-b", "victim");
    long victimStart = System.currentTimeMillis();
    try {
      victim.getResult(30, TimeUnit.SECONDS, String.class);
      fail("victim must fail with a bounded schedule-to-start failure");
    } catch (WorkflowFailedException e) {
      long elapsed = System.currentTimeMillis() - victimStart;
      assertTrue(
          "victim terminated only via workflow timeout, elapsed=" + elapsed, elapsed < 30_000);
      TimeoutType timeoutType = getTimeoutType(e);
      assertEquals(
          "expected schedule-to-start failure from the bounded-offer rejection",
          TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_START,
          timeoutType);
    }

    // The overshoot grant fired exactly once and the victim's user code never ran.
    assertEquals(1, localActivitySlotSupplier.overshootGrants.get());
    assertEquals(0, victimInvocations.get());

    // No replay livelock: the failure is a terminal Local Activity result, not a WFT failure.
    assertEquals(
        "victim history must not accumulate failed/timed-out workflow tasks",
        0,
        countUnsuccessfulWorkflowTasks(client, "victim-b"));

    // No redispatch after terminal completion: reservation calls stay at 2 (blocker + victim).
    Thread.sleep(1_000);
    assertEquals(2, localActivitySlotSupplier.calls.get());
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

  private static TimeoutType getTimeoutType(Throwable e) {
    while (e != null) {
      if (e instanceof TimeoutFailure) {
        return ((TimeoutFailure) e).getTimeoutType();
      }
      e = e.getCause();
    }
    return null;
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
   * Waiter-side stagnation prototype. Wraps a fixed-size supplier: each pending reservation
   * schedules a stagnation deadline. If no slot release happened during the entire wait, the
   * reservation is granted an overshoot permit so the attempt reaches the real executor and fails
   * through the existing BoundedOfferPolicy → SCHEDULE_TO_START path. A release at any point before
   * the deadline marks capacity progress and disarms detection.
   */
  static class StagnatingSlotSupplier extends FixedSizeSlotSupplier<LocalActivitySlotInfo> {
    final AtomicInteger calls = new AtomicInteger();
    final AtomicInteger overshootGrants = new AtomicInteger();
    private final AtomicLong lastReleaseNanos = new AtomicLong(System.nanoTime());
    private final ConcurrentHashMap.KeySetView<SlotPermit, Boolean> overshootPermits =
        ConcurrentHashMap.newKeySet();
    private final long thresholdNanos;
    private final ScheduledExecutorService scheduler;

    StagnatingSlotSupplier(int numSlots, long thresholdMs, ScheduledExecutorService scheduler) {
      super(numSlots);
      this.thresholdNanos = TimeUnit.MILLISECONDS.toNanos(thresholdMs);
      this.scheduler = scheduler;
    }

    @Override
    public SlotSupplierFuture reserveSlot(SlotReserveContext<LocalActivitySlotInfo> ctx)
        throws Exception {
      calls.incrementAndGet();
      long releaseAtCall = lastReleaseNanos.get();
      SlotSupplierFuture inner = super.reserveSlot(ctx);
      CompletableFuture<SlotPermit> chained = new CompletableFuture<>();
      inner.whenComplete(
          (permit, err) -> {
            if (err != null) {
              chained.completeExceptionally(err);
            } else {
              chained.complete(permit);
            }
          });
      scheduler.schedule(
          () -> {
            // Stagnation: still waiting AND no slot was released since the wait began.
            if (lastReleaseNanos.get() == releaseAtCall) {
              SlotPermit overshoot = new SlotPermit();
              // complete() is atomic first-wins: a just-granted real slot beats the overshoot.
              if (chained.complete(overshoot)) {
                overshootPermits.add(overshoot);
                overshootGrants.incrementAndGet();
                // Retract the still-pending inner reservation so a later real release does not
                // grant a permit nobody owns. If abort raced a grant, refund that permit.
                SlotPermit late = abortQuietly(inner);
                if (late != null) {
                  super.releaseSlot(lateCtx(late));
                }
              }
            }
          },
          thresholdNanos,
          TimeUnit.NANOSECONDS);
      return SlotSupplierFuture.fromCompletableFuture(chained, () -> abortQuietly(inner));
    }

    @Override
    public void releaseSlot(SlotReleaseContext<LocalActivitySlotInfo> ctx) {
      lastReleaseNanos.set(System.nanoTime());
      // Overshoot permits never drew from the semaphore; releasing them would inflate it.
      if (overshootPermits.remove(ctx.getSlotPermit())) {
        return;
      }
      super.releaseSlot(ctx);
    }

    private static SlotPermit abortQuietly(SlotSupplierFuture future) {
      try {
        return future.abortReservation();
      } catch (CancellationException | CompletionException e) {
        return null;
      }
    }

    private static SlotReleaseContext<LocalActivitySlotInfo> lateCtx(SlotPermit permit) {
      return new SlotReleaseContext<LocalActivitySlotInfo>() {
        @Override
        public SlotReleaseReason getSlotReleaseReason() {
          return SlotReleaseReason.neverUsed();
        }

        @Override
        public SlotPermit getSlotPermit() {
          return permit;
        }

        @Override
        public LocalActivitySlotInfo getSlotInfo() {
          return null;
        }
      };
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
