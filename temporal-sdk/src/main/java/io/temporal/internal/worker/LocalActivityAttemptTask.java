package io.temporal.internal.worker;

import io.temporal.api.workflowservice.v1.PollActivityTaskQueueResponse;
import java.util.concurrent.ScheduledFuture;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

class LocalActivityAttemptTask {
  private final @Nonnull LocalActivityExecutionContext executionContext;
  private final @Nonnull PollActivityTaskQueueResponse.Builder attemptTask;
  private final @Nullable ScheduledFuture<?> scheduleToStartFuture;
  // The permit granted for this specific attempt. Set by the LocalActivitySlotSupplierQueue thread
  // before the task is handed to the attempt executor, null until then.
  private volatile @Nullable LocalActivityExecutionContext.AttemptPermit attemptPermit;

  public LocalActivityAttemptTask(
      @Nonnull LocalActivityExecutionContext executionContext,
      @Nonnull PollActivityTaskQueueResponse.Builder attemptTask,
      @Nullable ScheduledFuture<?> scheduleToStartFuture) {
    this.executionContext = executionContext;
    this.attemptTask = attemptTask;
    this.scheduleToStartFuture = scheduleToStartFuture;
  }

  @Nonnull
  public LocalActivityExecutionContext getExecutionContext() {
    return executionContext;
  }

  public String getActivityId() {
    return executionContext.getActivityId();
  }

  @Nonnull
  public PollActivityTaskQueueResponse.Builder getAttemptTask() {
    return attemptTask;
  }

  @Nullable
  public ScheduledFuture<?> getScheduleToStartFuture() {
    return scheduleToStartFuture;
  }

  @Nullable
  LocalActivityExecutionContext.AttemptPermit getAttemptPermit() {
    return attemptPermit;
  }

  void setAttemptPermit(@Nonnull LocalActivityExecutionContext.AttemptPermit attemptPermit) {
    this.attemptPermit = attemptPermit;
  }
}
