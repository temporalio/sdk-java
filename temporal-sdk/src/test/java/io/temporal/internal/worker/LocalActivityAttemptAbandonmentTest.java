package io.temporal.internal.worker;

import static org.junit.Assert.*;

import com.google.protobuf.util.Durations;
import com.google.protobuf.util.Timestamps;
import com.uber.m3.tally.Scope;
import io.temporal.api.common.v1.ActivityType;
import io.temporal.api.common.v1.RetryPolicy;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.workflowservice.v1.PollActivityTaskQueueResponse;
import io.temporal.api.workflowservice.v1.RespondActivityTaskCompletedRequest;
import io.temporal.internal.logging.PrefixedMdc;
import io.temporal.internal.statemachines.ExecuteLocalActivityParameters;
import io.temporal.testUtils.CountingSlotSupplier;
import io.temporal.worker.tuning.LocalActivitySlotInfo;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;
import org.junit.Test;

/**
 * Focused tests for the local activity attempt lifecycle: permit ownership at the discard-to-start
 * boundary, pending vs running abandonment, and the bounded abandoned-running allowance.
 */
public class LocalActivityAttemptAbandonmentTest {

  /**
   * Blocks the first {@code put} call (which {@code handle()} issues after the discard gate and
   * before the synchronized started-check) until {@link #resume} is released. This pauses the
   * executor worker in exactly the window where a timeout can complete and abandon the attempt
   * before it enters user code.
   */
  private static final class GateMdc extends PrefixedMdc {
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch resume = new CountDownLatch(1);
    private final AtomicBoolean gateOpen = new AtomicBoolean();

    GateMdc() {
      super(null);
    }

    @Override
    public PrefixedMdc put(String tag, String value) {
      if (!gateOpen.get()) {
        entered.countDown();
        try {
          resume.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        gateOpen.set(true);
      }
      return super.put(tag, value);
    }
  }

  private static final class RecordingActivityTaskHandler implements ActivityTaskHandler {
    final AtomicInteger invocations = new AtomicInteger();
    final CountDownLatch userCodeEntered = new CountDownLatch(1);
    final CountDownLatch userCodeRelease = new CountDownLatch(1);
    final AtomicBoolean blockFirstInvocation = new AtomicBoolean();

    @Override
    public Result handle(ActivityTask activityTask, Scope metricsScope, boolean isLocalActivity) {
      int invocation = invocations.incrementAndGet();
      userCodeEntered.countDown();
      if (invocation == 1 && blockFirstInvocation.get()) {
        try {
          userCodeRelease.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return new Result(
          activityTask.getResponse().getActivityId(),
          RespondActivityTaskCompletedRequest.newBuilder().build(),
          null,
          null,
          false);
    }

    @Override
    public boolean isAnyTypeSupported() {
      return true;
    }

    @Override
    public boolean isTypeSupported(String activityType) {
      return true;
    }
  }

  private final CountingSlotSupplier<LocalActivitySlotInfo> slotSupplier =
      new CountingSlotSupplier<>(1);

  private LocalActivityWorker newWorker(
      ActivityTaskHandler handler, PrefixedMdc mdc, int maxAbandoned) {
    SingleWorkerOptions options =
        SingleWorkerOptions.newBuilder()
            .setIdentity("test-worker")
            .setLoggerMdc(mdc)
            .setLocalActivityAbandonTimedOutExecutions(true)
            .setLocalActivityMaxAbandonedExecutions(maxAbandoned)
            .build();
    return new LocalActivityWorker("ns", "tq", options, handler, slotSupplier);
  }

  private static ExecuteLocalActivityParameters params(
      @Nullable Duration scheduleToClose, @Nullable Duration startToClose, int maxAttempts) {
    PollActivityTaskQueueResponse.Builder task =
        PollActivityTaskQueueResponse.newBuilder()
            .setActivityId("a1")
            .setActivityType(ActivityType.newBuilder().setName("testType"))
            .setWorkflowExecution(
                WorkflowExecution.newBuilder().setWorkflowId("wf").setRunId("run"))
            .setAttempt(1)
            .setScheduledTime(Timestamps.fromMillis(System.currentTimeMillis()))
            .setRetryPolicy(
                RetryPolicy.newBuilder()
                    .setMaximumAttempts(maxAttempts)
                    .setBackoffCoefficient(1.0)
                    .setInitialInterval(Durations.fromMillis(50))
                    .setMaximumInterval(Durations.fromSeconds(1)));
    if (scheduleToClose != null) {
      task.setScheduleToCloseTimeout(Durations.fromNanos(scheduleToClose.toNanos()));
    }
    if (startToClose != null) {
      task.setStartToCloseTimeout(Durations.fromNanos(startToClose.toNanos()));
    }
    return new ExecuteLocalActivityParameters(
        task,
        null,
        System.currentTimeMillis(),
        null,
        true,
        Duration.ofHours(1),
        null,
        Collections.emptyList(),
        null);
  }

  private interface Condition {
    boolean test();
  }

  private static void await(Condition condition, int timeoutSeconds) throws InterruptedException {
    long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(timeoutSeconds);
    while (!condition.test() && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertTrue("condition was not met within " + timeoutSeconds + "s", condition.test());
  }

  /**
   * A worker parked after the discard gate is abandoned by the scheduleToClose timeout while its
   * execution completes. It must never enter user code afterwards, and its permit must be released
   * exactly once without consuming the abandoned-running allowance.
   */
  @Test(timeout = 60_000)
  public void pendingAttemptAbandonedByScheduleToCloseNeverEntersUserCode() throws Exception {
    GateMdc mdc = new GateMdc();
    RecordingActivityTaskHandler handler = new RecordingActivityTaskHandler();
    LocalActivityWorker worker = newWorker(handler, mdc, 1);
    assertTrue(worker.start());
    try {
      List<LocalActivityResult> results = new CopyOnWriteArrayList<>();
      assertTrue(
          worker
              .getLocalActivityScheduler()
              .dispatch(params(Duration.ofMillis(500), null, 1), results::add, null));

      // The worker is parked inside PrefixedMdc.put(), after the initial discard gate and
      // before the synchronized ownership check.
      assertTrue("worker never reached the pause point", mdc.entered.await(10, TimeUnit.SECONDS));

      // scheduleToClose completes the execution and frees the pending attempt's permit.
      await(() -> !results.isEmpty(), 10);
      assertNotNull(results.get(0).getExecutionFailed());
      assertTrue(results.get(0).getExecutionFailed().isTimeout());
      await(() -> slotSupplier.releasedCount.get() == 1, 10);

      mdc.resume.countDown();
      Thread.sleep(500);

      assertEquals(
          "an attempt abandoned before starting must never enter user code",
          0,
          handler.invocations.get());
      assertEquals(1, slotSupplier.reservedCount.get());
      assertEquals("the permit must be released exactly once", 1, slotSupplier.releasedCount.get());
      assertEquals(
          "pending abandonment must not consume the abandoned-running allowance",
          0,
          worker.getAbandonedRunningExecutions());
    } finally {
      worker.shutdown(new ShutdownManager(), true).get(10, TimeUnit.SECONDS);
    }
  }

  /**
   * A started attempt that times out consumes one unit of the abandoned-running allowance. Its
   * released permit lets the retry execute immediately, with a fresh AttemptPermit whose state is
   * independent of the stale attempt.
   */
  @Test(timeout = 60_000)
  public void startedAttemptAbandonmentConsumesAllowanceAndRetryRuns() throws Exception {
    RecordingActivityTaskHandler handler = new RecordingActivityTaskHandler();
    handler.blockFirstInvocation.set(true);
    LocalActivityWorker worker = newWorker(handler, new PrefixedMdc(null), 1);
    assertTrue(worker.start());
    try {
      List<LocalActivityResult> results = new CopyOnWriteArrayList<>();
      assertTrue(
          worker
              .getLocalActivityScheduler()
              .dispatch(
                  params(Duration.ofSeconds(30), Duration.ofMillis(500), 2), results::add, null));

      // Attempt 1 entered user code and is blocked.
      assertTrue(
          "attempt 1 never entered user code", handler.userCodeEntered.await(10, TimeUnit.SECONDS));

      // startToClose fires: the running attempt is abandoned (allowance consumed) and the retry
      // is scheduled on the freed permit.
      await(() -> slotSupplier.releasedCount.get() == 1, 15);
      assertEquals(1, worker.getAbandonedRunningExecutions());
      await(() -> handler.invocations.get() == 2, 15);
      await(() -> !results.isEmpty(), 10);
      assertNotNull(results.get(0).getExecutionCompleted());
      assertEquals(2, slotSupplier.reservedCount.get());

      // The zombie's late return is discarded and returns the allowance exactly once.
      handler.userCodeRelease.countDown();
      await(() -> worker.getAbandonedRunningExecutions() == 0, 10);
      assertEquals(2, slotSupplier.releasedCount.get());
    } finally {
      handler.userCodeRelease.countDown();
      worker.shutdown(new ShutdownManager(), true).get(10, TimeUnit.SECONDS);
    }
  }

  /**
   * When the abandoned-running allowance is exhausted (maxAbandoned=0 here), the timed-out attempt
   * keeps its permit: the retry waits in slot reservation until the attempt's user code returns,
   * exactly like the abandonment-disabled behaviour.
   */
  @Test(timeout = 60_000)
  public void exhaustedAllowanceKeepsPermitAndRetryWaits() throws Exception {
    RecordingActivityTaskHandler handler = new RecordingActivityTaskHandler();
    handler.blockFirstInvocation.set(true);
    LocalActivityWorker worker = newWorker(handler, new PrefixedMdc(null), 0);
    assertTrue(worker.start());
    try {
      List<LocalActivityResult> results = new CopyOnWriteArrayList<>();
      assertTrue(
          worker
              .getLocalActivityScheduler()
              .dispatch(
                  params(Duration.ofSeconds(30), Duration.ofMillis(500), 2), results::add, null));

      assertTrue(handler.userCodeEntered.await(10, TimeUnit.SECONDS));

      // startToClose fires and the retry gets scheduled, but abandonment is refused: the
      // permit stays with the blocked attempt and nothing is released.
      Thread.sleep(2_000);
      assertEquals(0, worker.getAbandonedRunningExecutions());
      assertEquals(
          "permit must stay with the attempt while the allowance is exhausted",
          0,
          slotSupplier.releasedCount.get());
      assertEquals("retry must still be waiting for a permit", 1, handler.invocations.get());

      // The blocked attempt returns, releases its own permit, and the waiting retry proceeds.
      handler.userCodeRelease.countDown();
      await(() -> handler.invocations.get() == 2, 15);
      await(() -> !results.isEmpty(), 10);
      assertEquals(2, slotSupplier.reservedCount.get());
      assertEquals(2, slotSupplier.releasedCount.get());
    } finally {
      handler.userCodeRelease.countDown();
      worker.shutdown(new ShutdownManager(), true).get(10, TimeUnit.SECONDS);
    }
  }
}
