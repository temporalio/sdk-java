package io.temporal.worker;

import static org.junit.Assert.*;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import io.temporal.activity.LocalActivityOptions;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.testing.TestWorkflowRule;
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
 * T6 — adversarial virtual-thread exhaustion test.
 *
 * <p>The LA virtual-thread executor is {@code newThreadPerTaskExecutor}: {@code execute()} creates
 * a fresh virtual thread per submission and can never reject, so {@code BoundedOfferPolicy} is
 * inert in VT mode. This test verifies the actual resource model: every timed-out attempt is
 * abandoned (logical permit released) while its virtual thread keeps running user code, and each
 * retry dispatches a NEW virtual thread. Zombie VTs therefore grow per attempt — bounded only by
 * the retry policy, not by the slot limit or the abandoned headroom (which sizes the platform
 * executor only).
 *
 * <p>This test uses {@link TestWorkflowRule} rather than {@code SDKTestWorkflowRule}: the latter
 * unconditionally overrides every worker-type virtual-threads flag with the {@code
 * USE_VIRTUAL_THREADS} environment variable, which would reset {@code
 * setUsingVirtualThreadsOnLocalActivityWorker(true)} back to the platform executor.
 */
public class LocalActivityVirtualThreadExhaustionTest {

  private static final int MAX_ATTEMPTS = 4;

  private final CountDownLatch releaseBlocker = new CountDownLatch(1);
  private final AtomicInteger attemptRuns = new AtomicInteger();
  private final AtomicInteger currentlyBlocked = new AtomicInteger();

  private final CountingSupplier localActivitySlotSupplier = new CountingSupplier(1);

  @Rule
  public TestWorkflowRule testWorkflowRule =
      TestWorkflowRule.newBuilder()
          .setWorkerOptions(
              WorkerOptions.newBuilder()
                  .setUsingVirtualThreadsOnLocalActivityWorker(true)
                  .setWorkerTuner(
                      new CompositeTuner(
                          new FixedSizeSlotSupplier<WorkflowSlotInfo>(10),
                          new FixedSizeSlotSupplier<ActivitySlotInfo>(10),
                          localActivitySlotSupplier,
                          new FixedSizeSlotSupplier<NexusSlotInfo>(10)))
                  .build())
          .setActivityImplementations(new TestActivityImpl())
          .setWorkflowTypes(WedgedWorkflowImpl.class)
          .setUseTimeskipping(false)
          .build();

  @After
  public void cleanup() {
    releaseBlocker.countDown();
  }

  /**
   * One wedged workflow: attempts 1..MAX_ATTEMPTS each run on a fresh VT that stays blocked.
   * Asserts: every attempt entered user code (no rejection path exists in VT mode), the number of
   * live LA executor threads exceeds the slot limit — decoupling physical threads from the logical
   * permit bound — and the workflow still fails with a bounded terminal result.
   */
  @Test(timeout = 90_000)
  public void virtualThreadZombiesGrowPerAttempt() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    WorkflowStub wf =
        client.newUntypedWorkflowStub(
            "WedgedWorkflow",
            WorkflowOptions.newBuilder()
                .setTaskQueue(taskQueue)
                .setWorkflowId("vt-wedged")
                .build());
    wf.start(taskQueue);

    try {
      wf.getResult(30, TimeUnit.SECONDS, String.class);
      fail("wedged workflow must fail with a bounded activity failure");
    } catch (WorkflowFailedException e) {
      assertNotNull(
          "failure must be a Local Activity failure, got " + e.getCause(), findActivityFailure(e));
    }

    // All MAX_ATTEMPTS attempts entered user code — nothing ever rejected a submission.
    assertEquals(MAX_ATTEMPTS, attemptRuns.get());

    // Zombie VTs: every blocked attempt leaves user code parked on the latch. Virtual threads
    // are invisible to Thread.getAllStackTraces(), so count blocked executions directly — this
    // exceeds the slot limit (1) and the abandoned headroom: VT zombies are unconstrained.
    assertEquals(
        "expected every timed-out attempt to remain blocked in user code",
        MAX_ATTEMPTS,
        currentlyBlocked.get());

    // Permits stayed bounded despite thread growth: each grant was released exactly once
    // (abandoned releases) — slot accounting does not leak even though threads do.
    Thread.sleep(300);
    assertEquals(
        "permit accounting unbalanced",
        localActivitySlotSupplier.reserved.get(),
        localActivitySlotSupplier.released.get());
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

  /** Counting wrapper so the test can assert grants and releases stay balanced. */
  static class CountingSupplier extends FixedSizeSlotSupplier<LocalActivitySlotInfo> {
    final AtomicInteger reserved = new AtomicInteger();
    final AtomicInteger released = new AtomicInteger();

    CountingSupplier(int numSlots) {
      super(numSlots);
    }

    @Override
    public SlotSupplierFuture reserveSlot(SlotReserveContext<LocalActivitySlotInfo> ctx)
        throws Exception {
      SlotSupplierFuture future = super.reserveSlot(ctx);
      future.whenComplete(
          (permit, err) -> {
            if (permit != null) {
              reserved.incrementAndGet();
            }
          });
      return future;
    }

    @Override
    public void releaseSlot(SlotReleaseContext<LocalActivitySlotInfo> ctx) {
      released.incrementAndGet();
      super.releaseSlot(ctx);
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
      attemptRuns.incrementAndGet();
      currentlyBlocked.incrementAndGet();
      try {
        releaseBlocker.await(60, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        currentlyBlocked.decrementAndGet();
      }
      return input;
    }
  }

  @WorkflowInterface
  public interface WedgedWorkflow {
    @WorkflowMethod
    String run(String taskQueue);
  }

  public static class WedgedWorkflowImpl implements WedgedWorkflow {
    @Override
    public String run(String taskQueue) {
      TestActivity activities =
          Workflow.newLocalActivityStub(
              TestActivity.class,
              LocalActivityOptions.newBuilder()
                  .setStartToCloseTimeout(Duration.ofMillis(300))
                  .setRetryOptions(
                      RetryOptions.newBuilder()
                          .setInitialInterval(Duration.ofMillis(50))
                          .setBackoffCoefficient(1)
                          .setMaximumAttempts(MAX_ATTEMPTS)
                          .build())
                  .build());
      return activities.execute("block");
    }
  }
}
