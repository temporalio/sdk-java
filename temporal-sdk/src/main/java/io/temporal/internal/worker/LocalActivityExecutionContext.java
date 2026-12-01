package io.temporal.internal.worker;

import io.grpc.Deadline;
import io.temporal.api.failure.v1.Failure;
import io.temporal.api.workflow.v1.PendingActivityInfo;
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest;
import io.temporal.api.workflowservice.v1.PollActivityTaskQueueResponse;
import io.temporal.internal.activity.LocalActivityArguments;
import io.temporal.internal.statemachines.ExecuteLocalActivityParameters;
import io.temporal.worker.tuning.SlotPermit;
import io.temporal.workflow.Functions;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

class LocalActivityExecutionContext {
  private final @Nonnull ExecuteLocalActivityParameters executionParams;
  private final @Nonnull AtomicInteger currentAttempt;
  private final @Nonnull AtomicReference<Failure> lastAttemptFailure = new AtomicReference<>();
  private final @Nullable Deadline scheduleToCloseDeadline;
  private @Nullable ScheduledFuture<?> scheduleToCloseFuture;
  private final @Nonnull CompletableFuture<LocalActivityResult> executionResult =
      new CompletableFuture<>();

  /**
   * The permit the currently dispatched attempt was granted, wrapped in an attempt-scoped owner.
   * Each granted permit gets its own {@link AttemptPermit} whose released flag guarantees
   * exactly-once release across completion, timeout abandonment and error paths — including when a
   * newer attempt's permit supersedes this reference while an older attempt is still running.
   * Ownership transitions happen in two ways: atomic take operations ({@link #takePermit()} and
   * {@link #takePermit(SlotPermit)}), and blocks synchronized on this execution context which
   * coordinate permit tracking (markSlotUsed) with permit release so a released permit is never
   * re-added to used-slots accounting.
   */
  private final AtomicReference<AttemptPermit> permit = new AtomicReference<>();

  public LocalActivityExecutionContext(
      @Nonnull ExecuteLocalActivityParameters executionParams,
      @Nonnull Functions.Proc1<LocalActivityResult> resultCallback,
      @Nullable Deadline scheduleToCloseDeadline) {
    this.executionParams = Objects.requireNonNull(executionParams, "executionParams");
    this.executionResult.thenAccept(
        Objects.requireNonNull(resultCallback, "resultCallback")::apply);
    this.scheduleToCloseDeadline = scheduleToCloseDeadline;
    this.currentAttempt = new AtomicInteger(executionParams.getInitialAttempt());
    Failure previousExecutionFailure = executionParams.getPreviousLocalExecutionFailure();
    if (previousExecutionFailure != null) {
      if (previousExecutionFailure.hasTimeoutFailureInfo() && previousExecutionFailure.hasCause()) {
        // It can be only startToClose timeout (others would be fatal).
        // Structure TIMEOUT_TYPE_START_TO_CLOSE -> TIMEOUT_TYPE_START_TO_CLOSE or
        // TIMEOUT_TYPE_START_TO_CLOSE -> ApplicationFailure is possible here - chaining of
        // startToClose timeout with a previous failure.
        // We reconstruct the last attempt failure (that would typically be preserved in a mutable
        // state) from local activity execution failure.
        // See a similar logic in
        // io.temporal.internal.testservice.StateMachines#timeoutActivityTask.
        lastAttemptFailure.set(Failure.newBuilder(previousExecutionFailure).clearCause().build());
      } else {
        lastAttemptFailure.set(previousExecutionFailure);
      }
    }
  }

  public String getActivityId() {
    return executionParams.getActivityId();
  }

  @Nullable
  public LocalActivityArguments getArguments() {
    return executionParams.getArguments();
  }

  public int getCurrentAttempt() {
    return currentAttempt.get();
  }

  /**
   * The last failure preserved for this activity execution. This field is mimicking the behavior of
   * {@link PendingActivityInfo#getLastFailure()} that is maintained by the server in the mutable
   * state and is used to create ActivityFailures with meaningful causes and returned by {@link
   * io.temporal.api.workflowservice.v1.WorkflowServiceGrpc.WorkflowServiceBlockingStub#describeWorkflowExecution(DescribeWorkflowExecutionRequest)}
   */
  @Nullable
  public Failure getLastAttemptFailure() {
    return lastAttemptFailure.get();
  }

  @Nullable
  public Failure getPreviousExecutionFailure() {
    return executionParams.getPreviousLocalExecutionFailure();
  }

  @Nonnull
  public PollActivityTaskQueueResponse.Builder getInitialTask() {
    return executionParams.cloneActivityTaskBuilder();
  }

  @Nonnull
  public PollActivityTaskQueueResponse.Builder getNextAttemptActivityTask(
      @Nullable Failure lastFailure) {
    // synchronization here is not absolutely needed as LocalActivityWorker#scheduleNextAttempt
    // shouldn't be executed concurrently. But to make sure this code is safe for future changes,
    // let's make this method atomic and protect thread-unsafe protobuf builder modification.

    // executionResult here is used just as an internal monitor object that is final and never
    // escapes the class
    int nextAttempt;
    synchronized (executionResult) {
      nextAttempt = currentAttempt.incrementAndGet();
      if (lastFailure != null) {
        this.lastAttemptFailure.set(lastFailure);
      }
    }
    // doesn't need to be synchronized as we clone instead of modifying the original task builder
    return executionParams
        .cloneActivityTaskBuilder()
        .setAttempt(nextAttempt)
        .clearCurrentAttemptScheduledTime();
  }

  @Nullable
  public Deadline getScheduleToCloseDeadline() {
    return scheduleToCloseDeadline;
  }

  public void setScheduleToCloseFuture(@Nullable ScheduledFuture<?> scheduleToCloseFuture) {
    this.scheduleToCloseFuture = scheduleToCloseFuture;
  }

  @Nullable
  public Duration getScheduleToStartTimeout() {
    return executionParams.getScheduleToStartTimeout();
  }

  public long getOriginalScheduledTimestamp() {
    return executionParams.getOriginalScheduledTimestamp();
  }

  @Nonnull
  public Duration getLocalRetryThreshold() {
    return executionParams.getLocalRetryThreshold();
  }

  /**
   * @return true if the execution was completed by this invocation
   */
  public boolean callback(LocalActivityResult result) {
    if (scheduleToCloseFuture != null) {
      scheduleToCloseFuture.cancel(false);
    }
    return executionResult.complete(result);
  }

  public boolean isCompleted() {
    return executionResult.isDone();
  }

  /**
   * @return the future that is completed with the terminal result of this execution. For internal
   *     observation only, callers must never complete it.
   */
  @Nonnull
  CompletableFuture<LocalActivityResult> getExecutionResult() {
    return executionResult;
  }

  public void newAttempt() {
    executionParams.getOnNewAttemptCallback().apply();
  }

  /**
   * Attempt-scoped permit ownership. Every granted permit gets its own {@code released} flag so
   * exactly one path — attempt completion, timeout abandonment or error cleanup — releases it,
   * independent of what the shared {@link #permit} reference points to.
   */
  static final class AttemptPermit {
    final SlotPermit permit;
    private final AtomicBoolean released = new AtomicBoolean();
    // Set under the execution context monitor once the attempt's task passed the discard gate in
    // handle() and is about to invoke user code. Read under the same monitor by the timeout
    // abandonment path to distinguish pending attempts (which discard themselves and need no
    // abandoned-running allowance) from running attempts (which become zombie threads).
    private final AtomicBoolean started = new AtomicBoolean();
    // Set when this attempt's permit was released by timeout abandonment while user code was
    // still running. Guards the exactly-once decrement of the abandoned-running allowance.
    private final AtomicBoolean abandoned = new AtomicBoolean();

    private AttemptPermit(SlotPermit permit) {
      this.permit = permit;
    }

    /**
     * Returns the permit if this caller wins the release exactly once, or null if already taken.
     */
    @Nullable
    SlotPermit take() {
      return released.compareAndSet(false, true) ? permit : null;
    }

    void markStarted() {
      started.set(true);
    }

    boolean isStarted() {
      return started.get();
    }

    void markAbandoned() {
      abandoned.set(true);
    }

    boolean isAbandoned() {
      return abandoned.get();
    }
  }

  public void setPermit(SlotPermit permit) {
    this.permit.set(new AttemptPermit(permit));
  }

  @Nullable
  AttemptPermit getPermitHolder() {
    return permit.get();
  }

  /** Clears the current permit reference if it still points to {@code holder}. */
  void clearPermit(@Nonnull AttemptPermit holder) {
    permit.compareAndSet(holder, null);
  }

  /**
   * Atomically takes ownership of the current slot permit, returning it or null if it was already
   * taken. Used by timeout abandonment where the attempt holding the permit may be unknown.
   */
  @Nullable
  public SlotPermit takePermit() {
    AttemptPermit holder = permit.getAndSet(null);
    return holder == null ? null : holder.take();
  }

  /**
   * Atomically takes ownership of {@code expected} permit only if it is still the current permit.
   * Returns the released permit, or null if the context holds a different permit (for example a
   * newer retry attempt's permit) or the permit was already taken.
   */
  @Nullable
  public SlotPermit takePermit(@Nonnull SlotPermit expected) {
    AttemptPermit holder = permit.get();
    if (holder == null || holder.permit != expected || !permit.compareAndSet(holder, null)) {
      return null;
    }
    return holder.take();
  }

  /**
   * Atomically takes ownership of {@code expected} only if it is still the current permit holder.
   * Returns the released permit, or null if the context holds a different attempt's permit (for
   * example a newer retry attempt's) or the permit was already taken.
   */
  @Nullable
  public SlotPermit takePermit(@Nonnull AttemptPermit expected) {
    if (!permit.compareAndSet(expected, null)) {
      return null;
    }
    return expected.take();
  }
}
