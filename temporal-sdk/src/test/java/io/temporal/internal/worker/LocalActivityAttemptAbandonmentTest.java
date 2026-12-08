package io.temporal.internal.worker;

import static org.junit.Assert.*;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.protobuf.util.Durations;
import com.google.protobuf.util.Timestamps;
import com.uber.m3.tally.Scope;
import io.temporal.api.common.v1.ActivityType;
import io.temporal.api.common.v1.RetryPolicy;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.TimeoutType;
import io.temporal.api.failure.v1.Failure;
import io.temporal.api.workflowservice.v1.PollActivityTaskQueueResponse;
import io.temporal.api.workflowservice.v1.RespondActivityTaskCompletedRequest;
import io.temporal.internal.logging.PrefixedMdc;
import io.temporal.internal.statemachines.ExecuteLocalActivityParameters;
import io.temporal.testUtils.CountingSlotSupplier;
import io.temporal.worker.tuning.LocalActivitySlotInfo;
import io.temporal.worker.tuning.SlotPermit;
import io.temporal.worker.tuning.SlotReleaseContext;
import io.temporal.worker.tuning.SlotReleaseReason;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;
import org.junit.Test;
import org.slf4j.LoggerFactory;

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

  /**
   * Work queue with {@link java.util.concurrent.SynchronousQueue} hand-off semantics: an offer only
   * succeeds when a worker is already parked waiting for work. Unlike a {@code SynchronousQueue} it
   * exposes {@link #hasWaitingConsumer()}, which tells a test exactly when a submission will be
   * accepted.
   */
  private static final class HandOffQueue extends LinkedTransferQueue<Runnable> {
    @Override
    public boolean offer(Runnable task) {
      return tryTransfer(task);
    }
  }

  private final CountingSlotSupplier<LocalActivitySlotInfo> slotSupplier =
      new CountingSlotSupplier<>(1);

  private LocalActivityWorker newWorker(
      ActivityTaskHandler handler, PrefixedMdc mdc, int maxAbandoned) {
    return newWorker(handler, mdc, maxAbandoned, slotSupplier, PollerOptions.newBuilder().build());
  }

  private LocalActivityWorker newWorker(
      ActivityTaskHandler handler,
      PrefixedMdc mdc,
      int maxAbandoned,
      CountingSlotSupplier<LocalActivitySlotInfo> supplier,
      PollerOptions pollerOptions) {
    SingleWorkerOptions options =
        SingleWorkerOptions.newBuilder()
            .setIdentity("test-worker")
            .setLoggerMdc(mdc)
            .setPollerOptions(pollerOptions)
            .setLocalActivityAbandonTimedOutExecutions(true)
            .setLocalActivityMaxAbandonedExecutions(maxAbandoned)
            .build();
    return new LocalActivityWorker("ns", "tq", options, handler, supplier);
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
   * With zero abandoned-execution headroom (maxAbandoned=0), the timed-out attempt still releases
   * its permit so capacity flows, but the abandoned thread keeps the only executor worker busy. The
   * retry's bounded offer exhausts and the execution fails with a terminal scheduleToStart timeout
   * instead of hanging.
   */
  @Test(timeout = 60_000)
  public void exhaustedExecutorHeadroomFailsAttemptWithScheduleToStart() throws Exception {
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

      // startToClose fires: the permit is released unconditionally and the running attempt is
      // counted as an abandoned execution.
      await(() -> slotSupplier.releasedCount.get() == 1, 15);
      assertEquals(1, worker.getAbandonedRunningExecutions());

      // The retry reserves the freed permit but cannot get an execution thread: the abandoned
      // attempt still occupies the only worker (maxAbandoned=0 means no extra headroom). The
      // bounded offer exhausts and the execution fails as a scheduleToStart timeout.
      await(() -> !results.isEmpty(), 30);
      assertNotNull(results.get(0).getExecutionFailed());
      assertTrue(results.get(0).getExecutionFailed().isTimeout());
      Failure failure = results.get(0).getExecutionFailed().getFailure();
      assertEquals(
          TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_START,
          failure.getTimeoutFailureInfo().getTimeoutType());
      assertTrue("the previous attempt's failure must be the cause", failure.hasCause());
      assertEquals(
          "the cause is the startToClose timeout of the abandoned attempt",
          TimeoutType.TIMEOUT_TYPE_START_TO_CLOSE,
          failure.getCause().getTimeoutFailureInfo().getTimeoutType());
      assertEquals("the retry never enters user code", 1, handler.invocations.get());
      assertEquals(
          "the released permit is returned exactly once, not claimed by the rejected retry",
          2,
          slotSupplier.releasedCount.get());
      assertEquals(2, slotSupplier.reservedCount.get());
    } finally {
      handler.userCodeRelease.countDown();
      worker.shutdown(new ShutdownManager(), true).get(10, TimeUnit.SECONDS);
    }
  }

  /**
   * Shutdown interrupts the queue thread while it waits in the bounded offer for executor capacity.
   * That interruption says nothing about capacity, so it must not become a terminal scheduleToStart
   * failure the workflow would record. The attempt is reported as a processing failure instead and
   * its permit is still released exactly once.
   */
  @Test(timeout = 60_000)
  public void shutdownInterruptingBoundedOfferIsNotTerminalScheduleToStart() throws Exception {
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

      // startToClose abandons the first attempt, freeing its permit but not its executor thread,
      // so the retry holds a permit and parks the queue thread in the bounded offer.
      await(() -> slotSupplier.releasedCount.get() == 1, 15);
      await(LocalActivityAttemptAbandonmentTest::queueThreadIsInBoundedOffer, 4);
      assertTrue("the retry must still be pending", results.isEmpty());

      worker.shutdown(new ShutdownManager(), true).get(10, TimeUnit.SECONDS);

      await(() -> !results.isEmpty(), 10);
      assertNull(
          "an interrupted offer must not be a terminal scheduleToStart failure",
          results.get(0).getExecutionFailed());
      assertNotNull(results.get(0).getProcessingError());
      assertEquals("the permit must be released exactly once", 2, slotSupplier.releasedCount.get());
      assertEquals(2, slotSupplier.reservedCount.get());
    } finally {
      handler.userCodeRelease.countDown();
      worker.shutdown(new ShutdownManager(), true).get(10, TimeUnit.SECONDS);
    }
  }

  private static boolean queueThreadIsInBoundedOffer() {
    for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
      if (!"LocalActivitySlotSupplierQueue".equals(entry.getKey().getName())) {
        continue;
      }
      for (StackTraceElement frame : entry.getValue()) {
        if (frame.getClassName().contains("BoundedOfferPolicy")) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * When the attempt executor is saturated the rejection must not block the
   * LocalActivitySlotSupplierQueue thread: the rejected attempt fails as a scheduleToStart timeout
   * that the workflow observes, its permit is released exactly once, and the queue keeps processing
   * the next requests.
   */
  @Test(timeout = 60_000)
  public void saturatedExecutorRejectsWithoutBlockingQueueThread() throws Exception {
    RecordingActivityTaskHandler handler = new RecordingActivityTaskHandler();
    handler.blockFirstInvocation.set(true);
    // Two available permits but only one executor thread in the caller-supplied override
    // executor, whose AbortPolicy rejects the second submission immediately. This exercises the
    // queue's rejection cleanup path; the production BoundedOfferPolicy covers the microsecond
    // worker-return window and is verified separately by boundedOfferCoversWorkerReturnHandoff.
    CountingSlotSupplier<LocalActivitySlotInfo> twoSlots = new CountingSlotSupplier<>(2);
    HandOffQueue handOffQueue = new HandOffQueue();
    ThreadPoolExecutor saturated =
        new ThreadPoolExecutor(
            0,
            1,
            // A positive keep-alive keeps the worker waiting in take() after its task finishes:
            // with zero keep-alive the worker can exit before workerCount is decremented, which
            // would make even post-release submissions flaky.
            60,
            TimeUnit.SECONDS,
            handOffQueue,
            new ThreadPoolExecutor.AbortPolicy());
    PollerOptions pollerOptions =
        PollerOptions.newBuilder().setPollerTaskExecutorOverride(saturated).build();
    LocalActivityWorker worker =
        newWorker(handler, new PrefixedMdc(null), 0, twoSlots, pollerOptions);
    assertTrue(worker.start());
    try {
      List<LocalActivityResult> results1 = new CopyOnWriteArrayList<>();
      List<LocalActivityResult> results2 = new CopyOnWriteArrayList<>();
      List<LocalActivityResult> results3 = new CopyOnWriteArrayList<>();
      LocalActivityDispatcher scheduler = worker.getLocalActivityScheduler();
      assertTrue(scheduler.dispatch(params(Duration.ofSeconds(30), null, 1), results1::add, null));
      // Occupy the only worker thread.
      assertTrue(handler.userCodeEntered.await(10, TimeUnit.SECONDS));

      // Second execution reserves a permit and is then rejected: it must fail as a terminal
      // scheduleToStart timeout and release its permit exactly once.
      assertTrue(scheduler.dispatch(params(Duration.ofSeconds(30), null, 1), results2::add, null));
      await(() -> !results2.isEmpty(), 10);
      assertNotNull(results2.get(0).getExecutionFailed());
      assertTrue(results2.get(0).getExecutionFailed().isTimeout());
      await(() -> twoSlots.releasedCount.get() == 1, 10);
      assertEquals(2, twoSlots.reservedCount.get());
      assertEquals(1, handler.invocations.get());

      // The queue thread kept running: a third execution goes through the same fast-failure
      // path while the worker is still busy.
      assertTrue(scheduler.dispatch(params(Duration.ofSeconds(30), null, 1), results3::add, null));
      await(() -> !results3.isEmpty(), 10);
      assertNotNull(results3.get(0).getExecutionFailed());
      assertTrue(results3.get(0).getExecutionFailed().isTimeout());
      await(() -> twoSlots.releasedCount.get() == 2, 10);
      assertEquals(3, twoSlots.reservedCount.get());
      assertEquals(1, handler.invocations.get());

      // After the worker frees, a new execution is processed normally.
      handler.userCodeRelease.countDown();
      // The worker is still finishing the released attempt (permit release, cleanup). A submission
      // is only accepted once it is parked in the hand-off queue, so wait for exactly that.
      await(handOffQueue::hasWaitingConsumer, 10);
      List<LocalActivityResult> results4 = new CopyOnWriteArrayList<>();
      assertTrue(scheduler.dispatch(params(Duration.ofSeconds(30), null, 1), results4::add, null));
      await(() -> !results4.isEmpty(), 10);
      assertNotNull(results4.get(0).getExecutionCompleted());
    } finally {
      handler.userCodeRelease.countDown();
      worker.shutdown(new ShutdownManager(), true).get(10, TimeUnit.SECONDS);
      saturated.shutdownNow();
    }
  }

  /** Frees the permit like a normal supplier, then fails, to model a supplier bug. */
  private static final class ThrowingOnAbandonedReleaseSupplier
      extends CountingSlotSupplier<LocalActivitySlotInfo> {
    final AtomicInteger abandonedReleases = new AtomicInteger();

    ThrowingOnAbandonedReleaseSupplier(int numSlots) {
      super(numSlots);
    }

    @Override
    public void releaseSlot(SlotReleaseContext<LocalActivitySlotInfo> ctx) {
      super.releaseSlot(ctx);
      if (ctx.getSlotReleaseReason() instanceof SlotReleaseReason.Abandoned) {
        abandonedReleases.incrementAndGet();
        throw new IllegalStateException("supplier failure on abandoned release");
      }
    }
  }

  /**
   * A slot supplier that throws while the StartToClose timeout handler abandons the timed-out
   * attempt must not stop that handler: the retry is still scheduled and runs, the failure is
   * logged, and the permit is released only once.
   */
  @Test(timeout = 60_000)
  public void throwingSlotSupplierDoesNotStopRetryAfterAbandonment() throws Exception {
    ThrowingOnAbandonedReleaseSupplier throwingSupplier = new ThrowingOnAbandonedReleaseSupplier(1);
    RecordingActivityTaskHandler handler = new RecordingActivityTaskHandler();
    handler.blockFirstInvocation.set(true);
    LocalActivityWorker worker =
        newWorker(
            handler,
            new PrefixedMdc(null),
            1,
            throwingSupplier,
            PollerOptions.newBuilder().build());
    ch.qos.logback.classic.Logger workerLogger =
        (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(LocalActivityWorker.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    workerLogger.addAppender(appender);
    assertTrue(worker.start());
    try {
      List<LocalActivityResult> results = new CopyOnWriteArrayList<>();
      assertTrue(
          worker
              .getLocalActivityScheduler()
              .dispatch(
                  params(Duration.ofSeconds(30), Duration.ofMillis(500), 2), results::add, null));
      assertTrue(handler.userCodeEntered.await(10, TimeUnit.SECONDS));

      // startToClose fires, the abandoned release throws, and the retry must still be scheduled.
      await(() -> handler.invocations.get() == 2, 15);
      await(() -> !results.isEmpty(), 10);
      assertNotNull(results.get(0).getExecutionCompleted());
      assertEquals(2, results.get(0).getLastAttempt());

      assertEquals(1, throwingSupplier.abandonedReleases.get());
      assertEquals(1, worker.getAbandonedRunningExecutions());
      boolean logged = false;
      for (ILoggingEvent event : new ArrayList<>(appender.list)) {
        if (event.getLevel() == Level.ERROR
            && event.getFormattedMessage().contains("failed to release the abandoned slot")
            && event.getThrowableProxy() != null
            && event
                .getThrowableProxy()
                .getMessage()
                .contains("supplier failure on abandoned release")) {
          logged = true;
        }
      }
      assertTrue("the supplier failure must be logged with its cause", logged);

      // The abandoned attempt returns late: it must not trigger another release attempt.
      handler.userCodeRelease.countDown();
      await(() -> worker.getAbandonedRunningExecutions() == 0, 10);
      await(() -> throwingSupplier.releasedCount.get() == 2, 10);
      assertEquals(
          "the abandoned permit must be released once",
          1,
          throwingSupplier.abandonedReleases.get());
      assertEquals(2, throwingSupplier.reservedCount.get());
    } finally {
      workerLogger.detachAppender(appender);
      handler.userCodeRelease.countDown();
      worker.shutdown(new ShutdownManager(), true).get(10, TimeUnit.SECONDS);
    }
  }

  /**
   * Parks the real scheduler thread inside {@code FinalTimeoutHandler.run}, before it completes the
   * execution. That handler's first call into the execution parameters is {@code getActivityId()},
   * and only the scheduler thread runs it, so the override pauses exactly that timer callback.
   */
  private static final class TimerHookParams extends ExecuteLocalActivityParameters {
    final CountDownLatch timerRunning = new CountDownLatch(1);
    final CountDownLatch timerRelease = new CountDownLatch(1);
    private final AtomicBoolean hooked = new AtomicBoolean();

    TimerHookParams(Duration scheduleToStart) {
      super(
          params(null, null, 1).cloneActivityTaskBuilder(),
          scheduleToStart,
          System.currentTimeMillis(),
          null,
          true,
          Duration.ofHours(1),
          null,
          Collections.emptyList(),
          null);
    }

    @Override
    public String getActivityId() {
      if (Thread.currentThread()
              .getName()
              .startsWith(WorkerThreadsNameHelper.getLocalActivitySchedulerThreadPrefix("ns", "tq"))
          && hooked.compareAndSet(false, true)) {
        timerRunning.countDown();
        try {
          timerRelease.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return super.getActivityId();
    }
  }

  /**
   * The scheduleToStart timer can start running while the attempt's task is about to enter {@code
   * handle()}. {@code cancel(false)} on a running timer returns true, so the attempt is not
   * discarded and enters user code, and then the timer completes the execution. The attempt is a
   * started attempt whose timeout already won: its permit must be abandoned like for any other
   * terminal timeout, otherwise blocked user code would hold the permit forever.
   *
   * <p>The sequence is forced with latches: the attempt is parked before {@code handle()}, the real
   * timer is parked inside its callback, then the attempt is released into user code, then the
   * timer is released to complete the execution.
   */
  @Test(timeout = 60_000)
  public void scheduleToStartWinningWhileAttemptEntersUserCodeAbandonsItsPermit() throws Exception {
    GateMdc mdc = new GateMdc();
    RecordingActivityTaskHandler handler = new RecordingActivityTaskHandler();
    handler.blockFirstInvocation.set(true);
    LocalActivityWorker worker = newWorker(handler, mdc, 1);
    assertTrue(worker.start());
    TimerHookParams hooked = new TimerHookParams(Duration.ofMillis(300));
    try {
      List<LocalActivityResult> results = new CopyOnWriteArrayList<>();
      assertTrue(worker.getLocalActivityScheduler().dispatch(hooked, results::add, null));

      // The permit is granted and the task is parked before handle().
      assertTrue("task never reached the gate", mdc.entered.await(10, TimeUnit.SECONDS));
      // The real scheduleToStart timer is inside its callback, the execution is not completed.
      assertTrue("timer never ran", hooked.timerRunning.await(10, TimeUnit.SECONDS));
      assertTrue(results.isEmpty());

      // handle() now runs while the timer body is executing. Reaching user code proves that
      // cancel(false) returned true: otherwise the attempt would have been discarded.
      mdc.resume.countDown();
      assertTrue(handler.userCodeEntered.await(10, TimeUnit.SECONDS));
      assertTrue(results.isEmpty());
      assertEquals(0, slotSupplier.releasedCount.get());

      // The timer now wins the terminal completion.
      hooked.timerRelease.countDown();
      await(() -> !results.isEmpty(), 10);
      Failure failure = results.get(0).getExecutionFailed().getFailure();
      assertEquals(
          TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_START,
          failure.getTimeoutFailureInfo().getTimeoutType());

      // Its permit was abandoned exactly once while the user code is still blocked.
      await(() -> slotSupplier.releasedCount.get() == 1, 10);
      assertEquals(1, worker.getAbandonedRunningExecutions());
      assertEquals("user code must still be blocked", 1, handler.invocations.get());

      // The freed permit and the extra executor thread serve a subsequent Local Activity.
      List<LocalActivityResult> next = new CopyOnWriteArrayList<>();
      assertTrue(
          worker
              .getLocalActivityScheduler()
              .dispatch(params(Duration.ofSeconds(30), null, 1), next::add, null));
      await(() -> !next.isEmpty(), 10);
      assertNotNull(next.get(0).getExecutionCompleted());
      await(() -> slotSupplier.releasedCount.get() == 2, 10);

      // When the abandoned user code returns the allowance is returned and nothing is released
      // again: the counter is decremented in the same block that attempts the release.
      handler.userCodeRelease.countDown();
      await(() -> worker.getAbandonedRunningExecutions() == 0, 10);
      assertEquals(2, slotSupplier.releasedCount.get());
      assertEquals(2, slotSupplier.reservedCount.get());
    } finally {
      hooked.timerRelease.countDown();
      mdc.resume.countDown();
      handler.userCodeRelease.countDown();
      worker.shutdown(new ShutdownManager(), true).get(10, TimeUnit.SECONDS);
    }
  }

  /**
   * When scheduleToStart wins before the attempt enters {@code handle()} its permit is released
   * unused by the timeout, the attempt never runs user code, and its own late discard does not
   * release the permit a second time.
   */
  @Test(timeout = 60_000)
  public void scheduleToStartWinningBeforeUserCodeReleasesPermitExactlyOnce() throws Exception {
    GateMdc mdc = new GateMdc();
    RecordingActivityTaskHandler handler = new RecordingActivityTaskHandler();
    LocalActivityWorker worker = newWorker(handler, mdc, 0);
    assertTrue(worker.start());
    try {
      List<LocalActivityResult> results = new CopyOnWriteArrayList<>();
      ExecuteLocalActivityParameters pending =
          new ExecuteLocalActivityParameters(
              params(null, null, 1).cloneActivityTaskBuilder(),
              Duration.ofMillis(300),
              System.currentTimeMillis(),
              null,
              true,
              Duration.ofHours(1),
              null,
              Collections.emptyList(),
              null);
      assertTrue(worker.getLocalActivityScheduler().dispatch(pending, results::add, null));
      assertTrue("task never reached the gate", mdc.entered.await(10, TimeUnit.SECONDS));

      // The timeout completes the execution and, not the parked task, releases the permit.
      await(() -> !results.isEmpty(), 10);
      assertTrue(results.get(0).getExecutionFailed().isTimeout());
      await(() -> slotSupplier.releasedCount.get() == 1, 10);
      assertEquals(0, handler.invocations.get());
      assertEquals(0, worker.getAbandonedRunningExecutions());

      // The parked task is released, discards itself, and the executor serves a next activity.
      // Completing it proves the discarded task finished, so any second release has happened.
      mdc.resume.countDown();
      List<LocalActivityResult> next = new CopyOnWriteArrayList<>();
      assertTrue(
          worker
              .getLocalActivityScheduler()
              .dispatch(params(Duration.ofSeconds(30), null, 1), next::add, null));
      await(() -> !next.isEmpty(), 10);
      assertNotNull(next.get(0).getExecutionCompleted());
      await(() -> slotSupplier.releasedCount.get() == 2, 10);
      assertEquals("only the next activity ran user code", 1, handler.invocations.get());
      assertEquals(0, worker.getAbandonedRunningExecutions());
      assertEquals(2, slotSupplier.reservedCount.get());
      assertEquals(2, slotSupplier.releasedCount.get());
    } finally {
      mdc.resume.countDown();
      worker.shutdown(new ShutdownManager(), true).get(10, TimeUnit.SECONDS);
    }
  }

  /**
   * A delayed task of an older attempt reaches {@code handle()} only after a newer attempt's permit
   * became the execution context's current permit. The older task must use the permit it carries:
   * it must not enter user code under the newer attempt's permit, must not mark or release that
   * permit, and must release only its own. The newer attempt then runs normally on its own permit.
   *
   * <p>The interleaving is constructed directly on the attempt task handler, the worker's dispatch
   * paths do not produce it on their own.
   */
  @Test(timeout = 60_000)
  public void delayedOlderAttemptTaskCannotUseOrReleaseNewerAttemptPermit() throws Exception {
    RecordingActivityTaskHandler handler = new RecordingActivityTaskHandler();
    CountingSlotSupplier<LocalActivitySlotInfo> twoSlots = new CountingSlotSupplier<>(2);
    LocalActivityWorker worker =
        newWorker(handler, new PrefixedMdc(null), 0, twoSlots, PollerOptions.newBuilder().build());
    LocalActivityWorker.AttemptTaskHandlerImpl attemptHandler =
        worker.new AttemptTaskHandlerImpl(handler);

    List<LocalActivityResult> results = new CopyOnWriteArrayList<>();
    ExecuteLocalActivityParameters params = params(null, null, 2);
    LocalActivityExecutionContext context =
        new LocalActivityExecutionContext(params, results::add, null);

    SlotPermit olderSlot = twoSlots.tryReserveSlot(null).get();
    SlotPermit newerSlot = twoSlots.tryReserveSlot(null).get();

    // The older attempt was granted its permit and its task is delayed before handle().
    LocalActivityAttemptTask olderTask =
        new LocalActivityAttemptTask(context, context.getInitialTask(), null);
    LocalActivityExecutionContext.AttemptPermit olderPermit = context.setPermit(olderSlot);
    olderTask.setAttemptPermit(olderPermit);

    // A newer attempt's permit supersedes the context reference meanwhile.
    LocalActivityAttemptTask newerTask =
        new LocalActivityAttemptTask(context, context.getNextAttemptActivityTask(null), null);
    LocalActivityExecutionContext.AttemptPermit newerPermit = context.setPermit(newerSlot);
    newerTask.setAttemptPermit(newerPermit);

    attemptHandler.handle(olderTask);

    assertEquals("the stale attempt must not enter user code", 0, handler.invocations.get());
    assertEquals("the stale attempt must not mark any slot used", 0, twoSlots.usedCount.get());
    assertFalse("the newer attempt's permit must not be started", newerPermit.isStarted());
    assertSame(
        "the newer attempt's permit must remain the current permit",
        newerPermit,
        context.getPermitHolder());
    assertEquals(
        "the stale attempt must release exactly its own permit", 1, twoSlots.releasedCount.get());
    assertNull("the stale attempt's own permit must be released", olderPermit.take());
    assertTrue(results.isEmpty());

    attemptHandler.handle(newerTask);

    assertEquals(1, handler.invocations.get());
    assertEquals(1, twoSlots.usedCount.get());
    assertEquals(1, results.size());
    assertNotNull(results.get(0).getExecutionCompleted());
    assertEquals(2, results.get(0).getLastAttempt());
    assertEquals("each permit must be released exactly once", 2, twoSlots.releasedCount.get());
    assertNull(newerPermit.take());
    assertTrue(twoSlots.currentUsedSet.isEmpty());
    assertEquals(0, worker.getAbandonedRunningExecutions());
  }

  /**
   * The production executor (no caller-supplied override) uses {@code BoundedOfferPolicy}: a task
   * submitted while the single worker is between releasing its slot permit and returning to {@code
   * take()} must be handed off once the worker becomes available, not rejected into {@code
   * processingFailed}.
   */
  @Test(timeout = 60_000)
  public void boundedOfferCoversWorkerReturnHandoff() throws Exception {
    RecordingActivityTaskHandler handler = new RecordingActivityTaskHandler();
    handler.blockFirstInvocation.set(true);
    // Production executor: one permit, zero abandonment allowance, so threadPoolMax is one.
    LocalActivityWorker worker = newWorker(handler, new PrefixedMdc(null), 0);
    assertTrue(worker.start());
    try {
      List<LocalActivityResult> results1 = new CopyOnWriteArrayList<>();
      List<LocalActivityResult> results2 = new CopyOnWriteArrayList<>();
      LocalActivityDispatcher scheduler = worker.getLocalActivityScheduler();
      assertTrue(scheduler.dispatch(params(Duration.ofSeconds(30), null, 1), results1::add, null));
      assertTrue(handler.userCodeEntered.await(10, TimeUnit.SECONDS));

      // Queue the second execution now, while the worker still holds its permit: the queue
      // thread will grant and submit it at the exact moment the worker's finally releases the
      // permit, which is before the worker has returned to take().
      assertTrue(scheduler.dispatch(params(Duration.ofSeconds(30), null, 1), results2::add, null));

      // Releasing the first attempt makes its permit free while the worker finishes its
      // finally: the bounded offer must cover the handoff and the task must complete normally.
      handler.userCodeRelease.countDown();
      await(() -> handler.invocations.get() == 2, 15);
      await(() -> !results2.isEmpty(), 10);
      assertNotNull(
          "handoff through BoundedOfferPolicy must complete, not fail the attempt",
          results2.get(0).getExecutionCompleted());
      assertNull(results2.get(0).getProcessingError());
      assertEquals(2, slotSupplier.reservedCount.get());
      assertEquals(2, slotSupplier.releasedCount.get());
    } finally {
      handler.userCodeRelease.countDown();
      worker.shutdown(new ShutdownManager(), true).get(10, TimeUnit.SECONDS);
    }
  }
}
