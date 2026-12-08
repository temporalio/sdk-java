package io.temporal.internal.worker;

import static io.temporal.internal.worker.LocalActivityResult.failed;
import static io.temporal.internal.worker.LocalActivityResult.processingFailed;

import com.google.common.base.Preconditions;
import com.uber.m3.tally.Scope;
import com.uber.m3.tally.Stopwatch;
import com.uber.m3.util.ImmutableMap;
import io.grpc.Deadline;
import io.temporal.api.enums.v1.RetryState;
import io.temporal.api.enums.v1.TimeoutType;
import io.temporal.api.failure.v1.Failure;
import io.temporal.api.failure.v1.TimeoutFailureInfo;
import io.temporal.api.workflowservice.v1.PollActivityTaskQueueResponse;
import io.temporal.api.workflowservice.v1.PollActivityTaskQueueResponseOrBuilder;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ApplicationFailure;
import io.temporal.internal.activity.ActivityPollResponseToInfo;
import io.temporal.internal.common.ProtobufTimeUtils;
import io.temporal.internal.common.RetryOptionsUtils;
import io.temporal.internal.logging.LoggerTag;
import io.temporal.internal.logging.PrefixedMdc;
import io.temporal.internal.statemachines.ExecuteLocalActivityParameters;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.worker.MetricsType;
import io.temporal.worker.WorkerMetricsTag;
import io.temporal.worker.tuning.*;
import io.temporal.workflow.Functions;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class LocalActivityWorker implements Startable, Shutdownable {
  private static final Logger log = LoggerFactory.getLogger(LocalActivityWorker.class);

  private final ActivityTaskHandler handler;
  private final String namespace;
  private final String taskQueue;

  private final SingleWorkerOptions options;

  private final LocalActivityDispatcherImpl laScheduler;

  private final TaskCounter taskCounter = new TaskCounter();

  /**
   * Number of abandoned attempts whose user code is still running on an executor thread.
   * Informational: physical growth of abandoned threads is bounded by the executor's maximum size
   * (slot capacity plus {@link SingleWorkerOptions#getLocalActivityMaxAbandonedExecutions()}
   * headroom); abandonment itself is not refused at a bound.
   */
  private final AtomicInteger abandonedRunningExecutions = new AtomicInteger();

  private final PollerOptions pollerOptions;
  private final Scope workerMetricsScope;

  private ScheduledExecutorService scheduledExecutor;
  private PollTaskExecutor<LocalActivityAttemptTask> activityAttemptTaskExecutor;
  private final TrackingSlotSupplier<LocalActivitySlotInfo> slotSupplier;
  private final LocalActivitySlotSupplierQueue slotQueue;

  public LocalActivityWorker(
      @Nonnull String namespace,
      @Nonnull String taskQueue,
      @Nonnull SingleWorkerOptions options,
      @Nonnull ActivityTaskHandler handler,
      @Nonnull SlotSupplier<LocalActivitySlotInfo> slotSupplier) {
    this.namespace = Objects.requireNonNull(namespace);
    this.taskQueue = Objects.requireNonNull(taskQueue);
    this.handler = handler;
    this.options = Objects.requireNonNull(options);
    this.pollerOptions = getPollerOptions(options);
    this.workerMetricsScope =
        MetricsTag.tagged(
            options.getMetricsScope(), WorkerMetricsTag.WorkerType.LOCAL_ACTIVITY_WORKER);
    this.slotSupplier =
        new TrackingSlotSupplier<>(Objects.requireNonNull(slotSupplier), this.workerMetricsScope);
    this.slotQueue =
        new LocalActivitySlotSupplierQueue(
            this.slotSupplier, (t) -> activityAttemptTaskExecutor.process(t));
    this.laScheduler = new LocalActivityDispatcherImpl();
  }

  private void submitRetry(
      @Nonnull LocalActivityExecutionContext executionContext,
      @Nonnull PollActivityTaskQueueResponse.Builder activityTask) {
    submitAttempt(executionContext, activityTask, true);
  }

  private void submitAttempt(
      @Nonnull LocalActivityExecutionContext executionContext,
      @Nonnull PollActivityTaskQueueResponse.Builder activityTask,
      boolean isRetry) {
    @Nullable Duration scheduleToStartTimeout = executionContext.getScheduleToStartTimeout();
    if (scheduleToStartTimeout == null) {
      scheduleToStartTimeout = options.getDefaultLocalActivityScheduleToStartTimeout();
    }
    @Nullable final ScheduledFuture<?> scheduleToStartFuture;
    if (scheduleToStartTimeout != null) {
      scheduleToStartFuture =
          scheduledExecutor.schedule(
              new FinalTimeoutHandler(TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_START, executionContext),
              scheduleToStartTimeout.toMillis(),
              TimeUnit.MILLISECONDS);
    } else {
      scheduleToStartFuture = null;
    }

    SlotReservationData reservationDat =
        new SlotReservationData(taskQueue, options.getIdentity(), options.getBuildId());
    activityTask.setCurrentAttemptScheduledTime(ProtobufTimeUtils.getCurrentProtoTime());
    final LocalActivityAttemptTask task =
        new LocalActivityAttemptTask(executionContext, activityTask, scheduleToStartFuture);
    slotQueue.submitAttempt(reservationDat, isRetry, task);
  }

  /**
   * @param executionContext execution context of the activity
   * @param activityTask activity task
   * @param attemptThrowable exception happened during the activity attempt. Can be null.
   * @return decision to retry or not with a retry state, backoff or delay to the next attempt if
   *     applicable
   */
  @Nonnull
  private RetryDecision shouldRetry(
      LocalActivityExecutionContext executionContext,
      PollActivityTaskQueueResponseOrBuilder activityTask,
      @Nullable Throwable attemptThrowable) {
    int currentAttempt = activityTask.getAttempt();

    if (isNonRetryableApplicationFailure(attemptThrowable)) {
      return new RetryDecision(RetryState.RETRY_STATE_NON_RETRYABLE_FAILURE, null);
    }

    if (attemptThrowable instanceof Error) {
      // TODO Error inside Local Activity shouldn't be failing the local activity call.
      //  Instead we should fail Workflow Task. Implement a special flag for that in the result.
      //          task.callback(executionFailed(activityHandlerResult,
      // RetryState.RETRY_STATE_MAXIMUM_ATTEMPTS_REACHED, currentAttempt));
      // don't just swallow Error from activities, propagate it to the top
      throw (Error) attemptThrowable;
    }

    if (isRetryPolicyNotSet(activityTask)) {
      return new RetryDecision(RetryState.RETRY_STATE_RETRY_POLICY_NOT_SET, null);
    }

    RetryOptions retryOptions = RetryOptionsUtils.toRetryOptions(activityTask.getRetryPolicy());

    if (RetryOptionsUtils.isNotRetryable(retryOptions, attemptThrowable)) {
      return new RetryDecision(RetryState.RETRY_STATE_NON_RETRYABLE_FAILURE, null);
    }

    if (RetryOptionsUtils.areAttemptsReached(retryOptions, currentAttempt)) {
      return new RetryDecision(RetryState.RETRY_STATE_MAXIMUM_ATTEMPTS_REACHED, null);
    }

    Optional<Duration> nextRetryDelay = getNextRetryDelay(attemptThrowable);
    long sleepMillis = retryOptions.calculateSleepTime(currentAttempt);
    Duration sleep = nextRetryDelay.orElse(Duration.ofMillis(sleepMillis));
    if (RetryOptionsUtils.isDeadlineReached(
        executionContext.getScheduleToCloseDeadline(), sleepMillis)) {
      return new RetryDecision(RetryState.RETRY_STATE_TIMEOUT, null);
    }

    if (sleep.compareTo(executionContext.getLocalRetryThreshold()) > 0) {
      // RETRY_STATE_IN_PROGRESS shows that it's not the end for this local activity execution from
      // the workflow point of view. It's also not conflicting with any other situations and
      // uniquely identifies the reach of the local retries and a need to schedule a timer.
      return new RetryDecision(RetryState.RETRY_STATE_IN_PROGRESS, sleep);
    }

    return new RetryDecision(sleep);
  }

  /**
   * @param executionContext execution context of the activity
   * @param backoff delay time in milliseconds to the next attempt
   * @param failure if supplied, it will be used to override {@link
   *     LocalActivityExecutionContext#getLastAttemptFailure()}
   */
  private void scheduleNextAttempt(
      LocalActivityExecutionContext executionContext,
      @Nonnull Duration backoff,
      @Nullable Failure failure) {
    PollActivityTaskQueueResponse.Builder nextActivityTask =
        executionContext.getNextAttemptActivityTask(failure);
    Deadline.after(backoff.toMillis(), TimeUnit.MILLISECONDS)
        .runOnExpiration(
            new LocalActivityRetryHandler(executionContext, nextActivityTask), scheduledExecutor);
  }

  private class LocalActivityDispatcherImpl implements LocalActivityDispatcher {

    @Override
    public boolean dispatch(
        @Nonnull ExecuteLocalActivityParameters params,
        @Nonnull Functions.Proc1<LocalActivityResult> resultCallback,
        @Nullable Deadline acceptanceDeadline) {
      WorkerLifecycleState lifecycleState = getLifecycleState();
      switch (lifecycleState) {
        case NOT_STARTED:
          throw new IllegalStateException(
              "Local Activity Worker is not started, no activities were registered");
        case SHUTDOWN:
          throw new IllegalStateException("Local Activity Worker is shutdown");
        case TERMINATED:
          throw new IllegalStateException("Local Activity Worker is terminated");
        case SUSPENDED:
          throw new IllegalStateException(
              "[BUG] Local Activity Worker is suspended. Suspension is not supported for Local Activity Worker");
      }

      Preconditions.checkArgument(
          handler.isTypeSupported(params.getActivityType().getName()),
          "Activity type %s is not supported by the local activity worker",
          params.getActivityType().getName());

      long passedFromOriginalSchedulingMs =
          System.currentTimeMillis() - params.getOriginalScheduledTimestamp();
      Duration scheduleToCloseTimeout = params.getScheduleToCloseTimeout();
      Deadline scheduleToCloseDeadline = null;
      if (scheduleToCloseTimeout != null) {
        scheduleToCloseDeadline =
            Deadline.after(
                scheduleToCloseTimeout.toMillis() - passedFromOriginalSchedulingMs,
                TimeUnit.MILLISECONDS);
      }

      LocalActivityExecutionContext executionContext =
          new LocalActivityExecutionContext(params, resultCallback, scheduleToCloseDeadline);

      PollActivityTaskQueueResponse.Builder activityTask = executionContext.getInitialTask();

      boolean retryIsNotAllowed =
          failIfRetryIsNotAllowedByNewPolicy(executionContext, activityTask);
      if (retryIsNotAllowed) {
        return true;
      }

      return submitANewExecution(executionContext, activityTask, acceptanceDeadline);
    }

    private boolean submitANewExecution(
        @Nonnull LocalActivityExecutionContext executionContext,
        @Nonnull PollActivityTaskQueueResponse.Builder activityTask,
        @Nullable Deadline acceptanceDeadline) {
      try {
        Long acceptanceTimeoutMs =
            acceptanceDeadline != null
                ? acceptanceDeadline.timeRemaining(TimeUnit.MILLISECONDS)
                : null;
        boolean accepted = slotQueue.waitOnBackpressure(acceptanceTimeoutMs);
        if (!accepted) {
          log.warn(
              "LocalActivity queue is full and submitting timed out for activity {} with acceptanceTimeoutMs: {}",
              activityTask.getActivityId(),
              acceptanceTimeoutMs);
        }

        if (accepted) {
          // we should publish scheduleToClose before submission, so the handlers always see a full
          // state of executionContext
          @Nullable
          Deadline scheduleToCloseDeadline = executionContext.getScheduleToCloseDeadline();
          if (scheduleToCloseDeadline != null) {
            ScheduledFuture<?> scheduleToCloseFuture =
                scheduledExecutor.schedule(
                    new FinalTimeoutHandler(
                        TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_CLOSE, executionContext),
                    scheduleToCloseDeadline.timeRemaining(TimeUnit.MILLISECONDS),
                    TimeUnit.MILLISECONDS);
            executionContext.setScheduleToCloseFuture(scheduleToCloseFuture);
          }
          submitAttempt(executionContext, activityTask, false);
          log.trace("LocalActivity queued: {}", activityTask.getActivityId());
        }
        return accepted;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }

    /**
     * @param attemptTask local activity retry attempt task specifying the retry we are about to
     *     schedule
     * @return true if the retry attempt specified by {@code task} is not allowed by the current
     *     retry policy and the error was submitted in the callback, false otherwise
     */
    private boolean failIfRetryIsNotAllowedByNewPolicy(
        LocalActivityExecutionContext executionContext,
        PollActivityTaskQueueResponseOrBuilder attemptTask) {
      final Failure previousExecutionFailure = executionContext.getPreviousExecutionFailure();
      if (previousExecutionFailure != null) {
        // This is not an original local execution, it's a continuation using a workflow timer.
        // We should verify if the RetryOptions currently supplied in the workflow still allow the
        // retry.
        // If not, we need to recreate the same structure of an error like it would happen before we
        // started to sleep on the timer, at the end of the previous local execution.
        RetryState retryState =
            shouldStillRetry(executionContext, attemptTask, previousExecutionFailure);
        if (!RetryState.RETRY_STATE_IN_PROGRESS.equals(retryState)) {
          Failure failure;
          if (RetryState.RETRY_STATE_TIMEOUT.equals(retryState)) {
            if (previousExecutionFailure.hasTimeoutFailureInfo()
                && TimeoutType.TIMEOUT_TYPE_START_TO_CLOSE.equals(
                    previousExecutionFailure.getTimeoutFailureInfo().getTimeoutType())) {
              // This scenario should behave the same way as a startToClose timeout happening and
              // encountering
              // RetryState#TIMEOUT during calculation of the next attempt (which is effectively a
              // scheduleToClose
              // timeout).
              // See how StartToCloseTimeoutHandler or
              // io.temporal.internal.testservice.StateMachines#timeoutActivityTask
              // discard startToClose in this case and replaces it with scheduleToClose
              failure =
                  newTimeoutFailure(
                      TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_CLOSE,
                      previousExecutionFailure.getCause());
            } else {
              failure =
                  newTimeoutFailure(
                      TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_CLOSE, previousExecutionFailure);
            }
          } else {
            failure = previousExecutionFailure;
          }

          executionContext.callback(
              failed(
                  executionContext.getActivityId(),
                  attemptTask.getAttempt(),
                  retryState,
                  failure,
                  null));
          return true;
        }
      }
      return false;
    }

    /**
     * @param executionContext execution context of the activity
     * @param activityTask activity task
     * @param previousLocalExecutionFailure failure happened during previous local activity
     *     execution. Can be null.
     * @return decision to retry or not with a retry state, backoff or delay to the next attempt if
     *     applicable
     */
    @Nonnull
    private RetryState shouldStillRetry(
        LocalActivityExecutionContext executionContext,
        PollActivityTaskQueueResponseOrBuilder activityTask,
        @Nullable Failure previousLocalExecutionFailure) {
      int currentAttempt = activityTask.getAttempt();

      if (isRetryPolicyNotSet(activityTask)) {
        return RetryState.RETRY_STATE_RETRY_POLICY_NOT_SET;
      }

      RetryOptions retryOptions = RetryOptionsUtils.toRetryOptions(activityTask.getRetryPolicy());

      if (previousLocalExecutionFailure != null
          && previousLocalExecutionFailure.hasApplicationFailureInfo()
          && RetryOptionsUtils.isNotRetryable(
              retryOptions, previousLocalExecutionFailure.getApplicationFailureInfo().getType())) {
        return RetryState.RETRY_STATE_NON_RETRYABLE_FAILURE;
      }

      // The current attempt didn't happen yet in this check, that's why -1
      if (RetryOptionsUtils.areAttemptsReached(retryOptions, currentAttempt - 1)) {
        return RetryState.RETRY_STATE_MAXIMUM_ATTEMPTS_REACHED;
      }

      long sleepMillis = retryOptions.calculateSleepTime(currentAttempt);
      if (RetryOptionsUtils.isDeadlineReached(
          executionContext.getScheduleToCloseDeadline(), sleepMillis)) {
        return RetryState.RETRY_STATE_TIMEOUT;
      }

      return RetryState.RETRY_STATE_IN_PROGRESS;
    }
  }

  // Package-private so tests can drive an attempt task through handle() directly.
  class AttemptTaskHandlerImpl implements PollTaskExecutor.TaskHandler<LocalActivityAttemptTask> {

    private final ActivityTaskHandler handler;

    AttemptTaskHandlerImpl(ActivityTaskHandler handler) {
      this.handler = handler;
    }

    @Override
    public void handle(LocalActivityAttemptTask attemptTask) throws Exception {
      SlotReleaseReason reason = SlotReleaseReason.taskComplete();

      // cancel scheduleToStart timeout if not already fired
      @Nullable ScheduledFuture<?> scheduleToStartFuture = attemptTask.getScheduleToStartFuture();
      boolean scheduleToStartFired =
          scheduleToStartFuture != null && !scheduleToStartFuture.cancel(false);

      LocalActivityExecutionContext executionContext = attemptTask.getExecutionContext();
      executionContext.newAttempt();
      PollActivityTaskQueueResponseOrBuilder activityTask = attemptTask.getAttemptTask();
      boolean taskFailed = false;
      boolean taskExecuted = false;
      PrefixedMdc mdc = options.getLoggerMdc();
      // The permit owner this attempt was dispatched with. It is carried by the task rather than
      // read from the execution context, whose reference may already point to a newer attempt's
      // permit, so a stale attempt can only ever use and release its own permit.
      final LocalActivityExecutionContext.AttemptPermit attemptPermit =
          attemptTask.getAttemptPermit();

      try {
        // if an activity was already completed by any mean like scheduleToClose or scheduleToStart,
        // discard this attempt, this execution is completed.
        // The scheduleToStartFired check here is a bit overkill, but allows to catch an edge case
        // where scheduleToStart is already fired, but didn't report a completion yet.
        boolean shouldDiscardTheAttempt = scheduleToStartFired || executionContext.isCompleted();
        if (shouldDiscardTheAttempt) {
          return;
        }

        Scope metricsScope =
            workerMetricsScope.tagged(
                ImmutableMap.of(
                    MetricsTag.ACTIVITY_TYPE,
                    activityTask.getActivityType().getName(),
                    MetricsTag.WORKFLOW_TYPE,
                    activityTask.getWorkflowType().getName()));

        mdc.put(LoggerTag.ACTIVITY_ID, activityTask.getActivityId());
        mdc.put(LoggerTag.ACTIVITY_TYPE, activityTask.getActivityType().getName());
        mdc.put(LoggerTag.WORKFLOW_ID, activityTask.getWorkflowExecution().getWorkflowId());
        mdc.put(LoggerTag.WORKFLOW_TYPE, activityTask.getWorkflowType().getName());
        mdc.put(LoggerTag.RUN_ID, activityTask.getWorkflowExecution().getRunId());
        mdc.put(LoggerTag.ATTEMPT, Integer.toString(activityTask.getAttempt()));

        // Decide, atomically with terminal completion and timeout abandonment, whether this
        // attempt may still enter user code. A scheduleToClose timeout can complete the execution
        // and release (abandon) this attempt's permit while the task waited to be dispatched, and
        // a startToClose timeout of a previous check may have already superseded the permit. An
        // attempt that lost its permit must never run user code: it would become an abandoned
        // execution that never consumed the abandoned-running allowance.
        synchronized (executionContext) {
          if (executionContext.isCompleted()
              || attemptPermit == null
              || attemptPermit != executionContext.getPermitHolder()) {
            return;
          }
          attemptPermit.markStarted();
          slotSupplier.markSlotUsed(
              new LocalActivitySlotInfo(
                  ActivityPollResponseToInfo.toActivityInfoImpl(
                      activityTask, namespace, taskQueue, true),
                  options.getIdentity(),
                  options.getBuildId()),
              attemptPermit.permit);
        }

        ScheduledFuture<?> startToCloseTimeoutFuture = null;

        if (activityTask.hasStartToCloseTimeout()) {
          startToCloseTimeoutFuture =
              scheduledExecutor.schedule(
                  new StartToCloseTimeoutHandler(attemptTask, attemptPermit),
                  ProtobufTimeUtils.toJavaDuration(
                          attemptTask.getAttemptTask().getStartToCloseTimeout())
                      .toMillis(),
                  TimeUnit.MILLISECONDS);
        }

        metricsScope.counter(MetricsType.LOCAL_ACTIVITY_TOTAL_COUNTER).inc(1);

        ActivityTaskHandler.Result activityHandlerResult;
        Stopwatch sw = metricsScope.timer(MetricsType.LOCAL_ACTIVITY_EXECUTION_LATENCY).start();
        try {
          activityHandlerResult =
              handler.handle(
                  new ActivityTask(
                      activityTask,
                      attemptPermit.permit,
                      () -> {},
                      executionContext.getArguments()),
                  metricsScope,
                  true);
        } finally {
          sw.stop();
        }
        taskExecuted = true;

        // Cancel startToCloseTimeoutFuture if it's not yet fired.
        boolean startToCloseTimeoutFired =
            startToCloseTimeoutFuture != null && !startToCloseTimeoutFuture.cancel(false);

        // We make sure that the result handling code following this statement is mutual exclusive
        // with the startToClose timeout handler.
        // If startToClose fired, scheduling of the next attempt is taken care by the
        // StartToCloseTimeoutHandler.
        // If execution is already completed, this attempt handling shouldn't proceed, nothing to do
        // with result. The typical scenario may be fired scheduleToClose.
        boolean shouldDiscardTheResult = startToCloseTimeoutFired || executionContext.isCompleted();
        if (shouldDiscardTheResult) {
          return;
        }

        reason = handleResult(activityHandlerResult, attemptTask, metricsScope);
        if (activityHandlerResult.getTaskFailed() != null
            && !io.temporal.internal.common.FailureUtils.isBenignApplicationFailure(
                activityHandlerResult.getTaskFailed().getFailure())) {
          taskFailed = true;
        }
      } catch (Throwable ex) {
        // handleLocalActivity is expected to never throw an exception and return a result
        // that can be used for a workflow callback if this method throws, it's a bug.
        log.error("[BUG] Code that expected to never throw an exception threw an exception", ex);
        taskFailed = true;
        executionContext.callback(
            processingFailed(activityTask.getActivityId(), activityTask.getAttempt(), ex));
        throw ex;
      } finally {
        if (taskExecuted) {
          taskCounter.recordProcessed();
          if (taskFailed) {
            taskCounter.recordFailed();
          }
        }
        if (attemptPermit != null) {
          synchronized (executionContext) {
            // The attempt-scoped owner guarantees exactly-once release: stale attempts still
            // release their own permit if it was never taken, but cannot touch a newer attempt's.
            SlotPermit releasedPermit = attemptPermit.take();
            if (releasedPermit != null) {
              executionContext.clearPermit(attemptPermit);
              slotSupplier.releaseSlot(reason, releasedPermit);
            }
            // An attempt abandoned while running consumed one unit of the abandoned-running
            // allowance; release it once this attempt's user code has exited.
            if (attemptPermit.isAbandoned()) {
              abandonedRunningExecutions.decrementAndGet();
            }
          }
        }
        mdc.remove(LoggerTag.ACTIVITY_ID);
        mdc.remove(LoggerTag.ACTIVITY_TYPE);
        mdc.remove(LoggerTag.WORKFLOW_ID);
        mdc.remove(LoggerTag.WORKFLOW_TYPE);
        mdc.remove(LoggerTag.RUN_ID);
        mdc.remove(LoggerTag.ATTEMPT);
      }
    }

    private SlotReleaseReason handleResult(
        ActivityTaskHandler.Result activityHandlerResult,
        LocalActivityAttemptTask attemptTask,
        Scope metricsScope) {
      LocalActivityExecutionContext executionContext = attemptTask.getExecutionContext();
      PollActivityTaskQueueResponseOrBuilder activityTask = attemptTask.getAttemptTask();
      int currentAttempt = activityTask.getAttempt();
      SlotReleaseReason releaseReason = SlotReleaseReason.taskComplete();

      // Success
      if (activityHandlerResult.getTaskCompleted() != null) {
        boolean completedByThisInvocation =
            executionContext.callback(
                LocalActivityResult.completed(activityHandlerResult, currentAttempt));
        if (completedByThisInvocation) {
          // We report this metric only if the execution was completed by us right now, not by any
          // timeout earlier.
          // Completion by another attempt is not possible by another attempt earlier where we
          // checked if startToClose fired.
          com.uber.m3.util.Duration e2eDuration =
              com.uber.m3.util.Duration.ofMillis(
                  System.currentTimeMillis() - executionContext.getOriginalScheduledTimestamp());
          metricsScope.timer(MetricsType.LOCAL_ACTIVITY_SUCCEED_E2E_LATENCY).record(e2eDuration);
        }
        return releaseReason;
      }

      // Cancellation
      if (activityHandlerResult.getTaskCanceled() != null) {
        executionContext.callback(
            LocalActivityResult.cancelled(activityHandlerResult, currentAttempt));
        return releaseReason;
      }

      // Failure
      Preconditions.checkState(
          activityHandlerResult.getTaskFailed() != null,
          "One of taskCompleted, taskCanceled or taskFailed must be set");

      Failure executionFailure =
          activityHandlerResult.getTaskFailed().getTaskFailedRequest().getFailure();
      Throwable executionThrowable = activityHandlerResult.getTaskFailed().getFailure();

      RetryDecision retryDecision =
          shouldRetry(
              executionContext, activityTask, activityHandlerResult.getTaskFailed().getFailure());

      if (retryDecision.doNextAttempt()) {
        releaseReason = SlotReleaseReason.willRetry();
        scheduleNextAttempt(
            executionContext,
            Objects.requireNonNull(
                retryDecision.nextAttemptBackoff, "nextAttemptBackoff is expected to not be null"),
            executionFailure);
      } else if (retryDecision.failWorkflowTask()) {
        releaseReason = SlotReleaseReason.error(new Exception(executionThrowable));
        executionContext.callback(
            processingFailed(executionContext.getActivityId(), currentAttempt, executionThrowable));
      } else {
        executionContext.callback(
            failed(
                executionContext.getActivityId(),
                currentAttempt,
                retryDecision.retryState,
                executionFailure,
                retryDecision.nextAttemptBackoff));
      }
      return releaseReason;
    }

    @Override
    public Throwable wrapFailure(LocalActivityAttemptTask task, Throwable failure) {
      return new RuntimeException("Failure processing local activity task.", failure);
    }
  }

  private class LocalActivityRetryHandler implements Runnable {
    private final @Nonnull LocalActivityExecutionContext executionContext;
    private final @Nonnull PollActivityTaskQueueResponse.Builder activityTask;

    private LocalActivityRetryHandler(
        @Nonnull LocalActivityExecutionContext executionContext,
        @Nonnull PollActivityTaskQueueResponse.Builder activityTask) {
      this.executionContext = Objects.requireNonNull(executionContext, "executionContext");
      this.activityTask = Objects.requireNonNull(activityTask, "activityTask");
    }

    @Override
    public void run() {
      submitRetry(executionContext, activityTask);
    }
  }

  /**
   * Releases the slot permit of a timed-out attempt so the capacity can serve other Local
   * Activities.
   *
   * <p>An attempt that never entered user code is released for free: its task discards itself in
   * {@code handle()} and no thread is left running. An attempt that already entered user code
   * becomes an abandoned execution whose thread keeps running after its permit is released; each
   * such attempt is counted in {@link #abandonedRunningExecutions} until its user code returns.
   * Physical growth of abandoned threads is bounded by the executor's maximum size (slot capacity
   * plus abandoned-executions headroom): once all executor threads are occupied, new attempts fail
   * through the bounded-offer rejection rather than waiting for capacity.
   *
   * @param expectedAttempt if non-null, only abandons when the context still holds this exact
   *     attempt's permit, so a stale timeout cannot release a newer attempt's permit. When null,
   *     whichever attempt currently holds the permit is abandoned.
   */
  private void abandonPermitIfRunning(
      LocalActivityExecutionContext executionContext,
      @Nullable LocalActivityExecutionContext.AttemptPermit expectedAttempt) {
    if (!options.getLocalActivityAbandonTimedOutExecutions()) {
      return;
    }
    // The permit take and release happen under the execution context monitor so a concurrent
    // markSlotUsed cannot observe the released permit and re-add it to used-slots accounting.
    // releaseSlot is required to be non-blocking by the SlotSupplier contract.
    synchronized (executionContext) {
      LocalActivityExecutionContext.AttemptPermit holder = executionContext.getPermitHolder();
      if (holder == null || (expectedAttempt != null && holder != expectedAttempt)) {
        return;
      }
      boolean started = holder.isStarted();
      SlotPermit releasedPermit = executionContext.takePermit(holder);
      if (releasedPermit == null) {
        return;
      }
      if (started) {
        abandonedRunningExecutions.incrementAndGet();
        holder.markAbandoned();
        releaseSlotGuarded(
            executionContext, SlotReleaseReason.abandoned(), releasedPermit, "abandoned");
        log.warn(
            "Abandoning executor permit of local activity {} after timeout. User code may still be "
                + "executing on an abandoned thread that no longer counts towards the local "
                + "activity concurrency limit.",
            executionContext.getActivityId());
      } else {
        // The attempt never entered user code; its task discards itself in handle() and consumes
        // no abandoned-running allowance.
        releaseSlotGuarded(
            executionContext, SlotReleaseReason.neverUsed(), releasedPermit, "unused");
      }
    }
  }

  /**
   * Releases a permit on the timer thread that runs timeout handlers. A slot supplier that throws
   * must not stop the handler from going on to schedule the retry or complete the execution. The
   * permit is already taken from the context at this point, so it is never released a second time,
   * but the supplier itself may be left with inconsistent accounting, which is why the failure is
   * logged loudly instead of ignored.
   */
  private void releaseSlotGuarded(
      LocalActivityExecutionContext executionContext,
      SlotReleaseReason reason,
      SlotPermit permit,
      String description) {
    try {
      slotSupplier.releaseSlot(reason, permit);
    } catch (RuntimeException e) {
      log.error(
          "Slot supplier failed to release the {} slot of local activity {}. The slot supplier's "
              + "own slot accounting may now be inconsistent.",
          description,
          executionContext.getActivityId(),
          e);
    }
  }

  /**
   * Number of abandoned attempts whose user code is still running. Physical growth of abandoned
   * threads is bounded by the executor's maximum (slot capacity plus {@link
   * SingleWorkerOptions#getLocalActivityMaxAbandonedExecutions()} headroom); this counter is
   * informational. Visible for tests.
   */
  int getAbandonedRunningExecutions() {
    return abandonedRunningExecutions.get();
  }

  /**
   * Rejection policy for the Local Activity attempt executor. Offers the task to the executor's
   * {@link SynchronousQueue} with a bounded deadline: the common rejection case is a
   * microsecond-scale window between a worker releasing its slot permit and that worker returning
   * to {@code take()}, which a plain {@code AbortPolicy} would turn into a spurious workflow task
   * failure. Once the deadline elapses a {@link RejectedExecutionException} is thrown so the caller
   * — the single dispatch-queue thread — fails the attempt through the queue's error handling
   * instead of blocking indefinitely.
   */
  private static class BoundedOfferPolicy implements RejectedExecutionHandler {
    private static final long OFFER_TIMEOUT_MS = 5_000;

    @Override
    public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
      if (executor.isShutdown()) {
        throw new RejectedExecutionException(
            "Local activity executor already shutdown, cannot dispatch local activity task");
      }
      try {
        // Re-checking shutdown immediately before the offer narrows the check-then-submit window.
        // Once the executor is shut down no worker can be blocked in take() — SynchronousQueue
        // offers only succeed against a live waiter — so a task cannot be handed off after
        // shutdown; the offer just times out into RejectedExecutionException instead.
        if (executor.isShutdown()
            || !executor.getQueue().offer(r, OFFER_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
          throw new RejectedExecutionException(
              "Local activity executor saturated, cannot dispatch local activity task");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new RejectedExecutionException(
            "Interrupted while waiting for local activity executor capacity", e);
      }
    }
  }

  /** Used to perform both scheduleToStart and scheduleToClose timeouts. */
  private class FinalTimeoutHandler implements Runnable {
    private final LocalActivityExecutionContext executionContext;
    private final TimeoutType timeoutType;

    public FinalTimeoutHandler(
        TimeoutType timeoutType, LocalActivityExecutionContext executionContext) {
      this.executionContext = executionContext;
      this.timeoutType = timeoutType;
    }

    @Override
    public void run() {
      boolean completed =
          executionContext.callback(
              failed(
                  executionContext.getActivityId(),
                  executionContext.getCurrentAttempt(),
                  RetryState.RETRY_STATE_TIMEOUT,
                  newTimeoutFailure(timeoutType, executionContext.getLastAttemptFailure()),
                  null));
      // Either timeout can win while an attempt is entering user code. scheduleToStart in
      // particular races with handle() cancelling it: cancel(false) returns true while the timer
      // body is still running, so the attempt can pass its discard checks and start after this
      // timeout began. Whichever timeout won applies to the attempt that currently holds the
      // permit; with no holder this does nothing, and a pending attempt's permit is released
      // unused.
      if (completed) {
        abandonPermitIfRunning(executionContext, null);
      }
    }
  }

  private class StartToCloseTimeoutHandler implements Runnable {
    private final LocalActivityAttemptTask attemptTask;
    // The exact permit holder of the timed-out attempt. Abandonment must never release a newer
    // attempt's permit that superseded it.
    private final LocalActivityExecutionContext.AttemptPermit attemptPermit;

    private StartToCloseTimeoutHandler(
        LocalActivityAttemptTask attemptTask,
        LocalActivityExecutionContext.AttemptPermit attemptPermit) {
      this.attemptTask = attemptTask;
      this.attemptPermit = attemptPermit;
    }

    @Override
    public void run() {
      LocalActivityExecutionContext executionContext = attemptTask.getExecutionContext();
      PollActivityTaskQueueResponseOrBuilder activityTask = attemptTask.getAttemptTask();
      String activityId = activityTask.getActivityId();

      int timingOutAttempt = activityTask.getAttempt();

      RetryDecision retryDecision = shouldRetry(executionContext, activityTask, null);
      if (retryDecision.doNextAttempt()) {
        // The timed-out attempt may still be running user code holding a permit; abandon it so
        // its executor capacity can serve the retry or other Local Activities. This must run
        // before scheduling the retry: scheduleNextAttempt may dispatch the retry attempt when
        // its backoff has already elapsed, and an unconditional take could otherwise consume the
        // retry attempt's new permit instead of the timed-out attempt's.
        abandonPermitIfRunning(executionContext, attemptPermit);
        scheduleNextAttempt(
            executionContext,
            Objects.requireNonNull(
                retryDecision.nextAttemptBackoff, "nextAttemptBackoff is expected to not be null"),
            newTimeoutFailure(TimeoutType.TIMEOUT_TYPE_START_TO_CLOSE, null));
      } else {
        // RetryState.RETRY_STATE_TIMEOUT happens only when scheduleToClose is fired
        // scheduleToClose timeout is effectively replacing the original startToClose
        TimeoutType timeoutType =
            RetryState.RETRY_STATE_TIMEOUT.equals(retryDecision.retryState)
                ? TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_CLOSE
                : TimeoutType.TIMEOUT_TYPE_START_TO_CLOSE;
        // Abandon the permit only if this timeout produced the terminal completion. If another
        // completion already won, the permit belongs to that path and must not be released here.
        if (executionContext.callback(
            failed(
                activityId,
                timingOutAttempt,
                retryDecision.retryState,
                newTimeoutFailure(timeoutType, executionContext.getLastAttemptFailure()),
                retryDecision.nextAttemptBackoff))) {
          abandonPermitIfRunning(executionContext, attemptPermit);
        }
      }
    }
  }

  @Override
  public boolean start() {
    if (handler.isAnyTypeSupported()) {
      this.scheduledExecutor =
          Executors.newSingleThreadScheduledExecutor(
              r -> {
                Thread thread = new Thread(r);
                thread.setName(
                    WorkerThreadsNameHelper.getLocalActivitySchedulerThreadPrefix(
                        namespace, taskQueue));
                return thread;
              });

      // Executor thread capacity is the normal slot count plus a bounded allowance for abandoned
      // executions whose timed-out user code keeps running after its permit was released.
      long maximumSlots = slotSupplier.maximumSlots().orElse(Integer.MAX_VALUE);
      // Additional executor capacity for abandoned executions is only added when abandonment is
      // enabled; a disabled feature keeps the existing executor maximum regardless of allowance.
      int maxAbandonedExecutions =
          options.getLocalActivityAbandonTimedOutExecutions()
              ? options.getLocalActivityMaxAbandonedExecutions()
              : 0;
      int threadPoolMax =
          maximumSlots >= Integer.MAX_VALUE - maxAbandonedExecutions
              ? Integer.MAX_VALUE
              : (int) maximumSlots + maxAbandonedExecutions;
      this.activityAttemptTaskExecutor =
          new PollTaskExecutor<>(
              namespace,
              taskQueue,
              options.getIdentity(),
              new AttemptTaskHandlerImpl(handler),
              pollerOptions,
              threadPoolMax,
              options.isUsingVirtualThreads(),
              options.getLoggerMdc(),
              // Local Activities are dispatched from the single LocalActivitySlotSupplierQueue
              // thread, which must never block unboundedly waiting for executor capacity: that
              // would stall dispatch of every queued Local Activity. A bounded offer covers the
              // brief handoff window between a worker releasing its permit and that worker
              // returning to take(); genuine saturation fails the attempt fast through the
              // queue's existing error-handling path.
              new BoundedOfferPolicy());

      this.workerMetricsScope.counter(MetricsType.WORKER_START_COUNTER).inc(1);
      this.slotQueue.start();
      return true;
    } else {
      return false;
    }
  }

  @Override
  public CompletableFuture<Void> shutdown(ShutdownManager shutdownManager, boolean interruptTasks) {
    if (activityAttemptTaskExecutor != null && !activityAttemptTaskExecutor.isShutdown()) {
      return slotQueue
          .shutdown(shutdownManager, interruptTasks)
          .thenCompose(r -> activityAttemptTaskExecutor.shutdown(shutdownManager, interruptTasks))
          .thenCompose(
              r ->
                  shutdownManager.shutdownExecutor(
                      scheduledExecutor, this + "#scheduledExecutor", Duration.ofSeconds(1)))
          .exceptionally(
              e -> {
                log.error("[BUG] Unexpected exception during shutdown", e);
                return null;
              });
    } else {
      return CompletableFuture.completedFuture(null);
    }
  }

  @Override
  public void awaitTermination(long timeout, TimeUnit unit) {
    long timeoutMillis = unit.toMillis(timeout);
    long remainingTimeout = ShutdownManager.awaitTermination(scheduledExecutor, timeoutMillis);
    ShutdownManager.awaitTermination(slotQueue, remainingTimeout);
  }

  @Override
  public boolean isShutdown() {
    return activityAttemptTaskExecutor != null
        && activityAttemptTaskExecutor.isShutdown()
        && slotQueue.isShutdown();
  }

  @Override
  public boolean isTerminated() {
    return activityAttemptTaskExecutor != null
        && activityAttemptTaskExecutor.isTerminated()
        && scheduledExecutor.isTerminated()
        && slotQueue.isTerminated();
  }

  @Override
  public WorkerLifecycleState getLifecycleState() {
    if (activityAttemptTaskExecutor == null) {
      return WorkerLifecycleState.NOT_STARTED;
    }
    if (activityAttemptTaskExecutor.isShutdown()) {
      // return TERMINATED only if both pollExecutor and taskExecutor are terminated
      if (activityAttemptTaskExecutor.isTerminated() && scheduledExecutor.isTerminated()) {
        return WorkerLifecycleState.TERMINATED;
      } else {
        return WorkerLifecycleState.SHUTDOWN;
      }
    }
    return WorkerLifecycleState.ACTIVE;
  }

  private PollerOptions getPollerOptions(SingleWorkerOptions options) {
    PollerOptions pollerOptions = options.getPollerOptions();
    if (pollerOptions.getPollThreadNamePrefix() == null) {
      pollerOptions =
          PollerOptions.newBuilder(pollerOptions)
              .setPollThreadNamePrefix(
                  WorkerThreadsNameHelper.getLocalActivityPollerThreadPrefix(namespace, taskQueue))
              .build();
    }
    return pollerOptions;
  }

  public TrackingSlotSupplier<LocalActivitySlotInfo> getSlotSupplier() {
    return slotSupplier;
  }

  public LocalActivityDispatcher getLocalActivityScheduler() {
    return laScheduler;
  }

  public TaskCounter getTaskCounter() {
    return taskCounter;
  }

  static Failure newTimeoutFailure(TimeoutType timeoutType, @Nullable Failure cause) {
    TimeoutFailureInfo.Builder info = TimeoutFailureInfo.newBuilder().setTimeoutType(timeoutType);
    Failure.Builder result = Failure.newBuilder().setTimeoutFailureInfo(info);
    if (cause != null) {
      result.setCause(cause);
    }
    return result.build();
  }

  private static boolean isRetryPolicyNotSet(
      PollActivityTaskQueueResponseOrBuilder pollActivityTask) {
    return !pollActivityTask.hasScheduleToCloseTimeout()
        && (!pollActivityTask.hasRetryPolicy()
            || pollActivityTask.getRetryPolicy().getMaximumAttempts() <= 0);
  }

  private static boolean isNonRetryableApplicationFailure(@Nullable Throwable executionThrowable) {
    return executionThrowable instanceof ApplicationFailure
        && ((ApplicationFailure) executionThrowable).isNonRetryable();
  }

  private static Optional<Duration> getNextRetryDelay(@Nullable Throwable executionThrowable) {
    if (executionThrowable instanceof ApplicationFailure) {
      return Optional.ofNullable(((ApplicationFailure) executionThrowable).getNextRetryDelay());
    }
    return Optional.empty();
  }

  private static class RetryDecision {
    private final @Nullable RetryState retryState;
    private final @Nullable Duration nextAttemptBackoff;

    // No next local attempts
    public RetryDecision(@Nonnull RetryState retryState, @Nullable Duration nextAttemptBackoff) {
      this.retryState = retryState;
      this.nextAttemptBackoff = nextAttemptBackoff;
    }

    // Do the next attempt
    public RetryDecision(@Nonnull Duration nextAttemptBackoff) {
      this.retryState = null;
      this.nextAttemptBackoff = Objects.requireNonNull(nextAttemptBackoff);
    }

    public boolean doNextAttempt() {
      return retryState == null;
    }

    public boolean failWorkflowTask() {
      return RetryState.RETRY_STATE_INTERNAL_SERVER_ERROR.equals(retryState);
    }
  }
}
