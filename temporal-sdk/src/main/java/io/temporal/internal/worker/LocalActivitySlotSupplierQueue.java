package io.temporal.internal.worker;

import io.temporal.api.enums.v1.RetryState;
import io.temporal.api.enums.v1.TimeoutType;
import io.temporal.worker.tuning.LocalActivitySlotInfo;
import io.temporal.worker.tuning.SlotPermit;
import io.temporal.worker.tuning.SlotReleaseReason;
import io.temporal.worker.tuning.SlotSupplierFuture;
import io.temporal.workflow.Functions;
import java.util.concurrent.*;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class LocalActivitySlotSupplierQueue implements Shutdownable {
  static final class QueuedLARequest {
    final boolean isRetry;
    final SlotReservationData data;
    final LocalActivityAttemptTask task;

    QueuedLARequest(boolean isRetry, SlotReservationData data, LocalActivityAttemptTask task) {
      this.isRetry = isRetry;
      this.data = data;
      this.task = task;
    }
  }

  private final PriorityBlockingQueue<QueuedLARequest> requestQueue;
  private final Semaphore newExecutionsBackpressureSemaphore;
  private final TrackingSlotSupplier<LocalActivitySlotInfo> slotSupplier;
  private final Functions.Proc1<LocalActivityAttemptTask> afterReservedCallback;
  private final ExecutorService queueThreadService;
  private static final Logger log =
      LoggerFactory.getLogger(LocalActivitySlotSupplierQueue.class.getName());
  private volatile boolean running = true;
  private volatile boolean wasEverStarted = false;

  LocalActivitySlotSupplierQueue(
      TrackingSlotSupplier<LocalActivitySlotInfo> slotSupplier,
      Functions.Proc1<LocalActivityAttemptTask> afterReservedCallback) {
    this.afterReservedCallback = afterReservedCallback;
    // TODO: See if there's a better option than fixed number for no-max suppliers
    //   https://github.com/temporalio/sdk-java/issues/2149
    int maximumSlots = slotSupplier.maximumSlots().orElse(50) * 2;
    this.newExecutionsBackpressureSemaphore = new Semaphore(maximumSlots);
    this.requestQueue =
        new PriorityBlockingQueue<>(
            maximumSlots,
            (r1, r2) -> {
              // Prioritize retries
              if (r1.isRetry && !r2.isRetry) {
                return -1;
              } else if (!r1.isRetry && r2.isRetry) {
                return 1;
              }
              return 0;
            });
    this.slotSupplier = slotSupplier;
    this.queueThreadService =
        Executors.newSingleThreadExecutor(r -> new Thread(r, "LocalActivitySlotSupplierQueue"));
  }

  private void processQueue() {
    while (running || !requestQueue.isEmpty()) {
      QueuedLARequest request = null;
      try {
        request = requestQueue.take();
        LocalActivityExecutionContext executionContext = request.task.getExecutionContext();
        if (executionContext.isCompleted()) {
          // The execution reached a terminal result (e.g. scheduleToClose or scheduleToStart
          // timeout) while still waiting in the queue, no need to reserve a slot for it.
          continue;
        }

        SlotSupplierFuture future = slotSupplier.reserveSlot(request.data);
        try {
          // Wait for either a slot reservation or a terminal completion of the execution.
          CompletableFuture.anyOf(future, executionContext.getExecutionResult()).get();
        } catch (InterruptedException e) {
          SlotPermit maybePermitAnyway = abortReservationQuietly(future);
          if (maybePermitAnyway != null) {
            slotSupplier.releaseSlot(SlotReleaseReason.neverUsed(), maybePermitAnyway);
          }
          Thread.currentThread().interrupt();
          return;
        } catch (ExecutionException e) {
          if (!executionContext.isCompleted()) {
            log.error(
                "Error reserving local activity slot, dropped activity id {}",
                request.task.getActivityId(),
                e);
          }
          continue;
        }

        if (executionContext.isCompleted()) {
          // The execution reached a terminal result while waiting for a slot. This attempt is
          // dead and must not be dispatched. The queue thread is the sole owner of any permit
          // granted during the wait and releases it exactly once.
          cancelScheduleToStart(request.task);
          if (future.isDone()) {
            if (!future.isCompletedExceptionally()) {
              slotSupplier.releaseSlot(SlotReleaseReason.neverUsed(), future.join());
            }
          } else {
            SlotPermit maybePermitAnyway = abortReservationQuietly(future);
            if (maybePermitAnyway != null) {
              slotSupplier.releaseSlot(SlotReleaseReason.neverUsed(), maybePermitAnyway);
            }
          }
          continue;
        }

        // If the execution is not completed, the reservation is guaranteed to be done here.
        // The task carries the permit granted for this attempt, so the attempt never has to read
        // the mutable context reference that a newer attempt may have replaced.
        request.task.setAttemptPermit(executionContext.setPermit(future.join()));
        afterReservedCallback.apply(request.task);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (Throwable e) {
        // Fail the workflow task if something went wrong executing the local activity (at the
        // executor level, otherwise, the LA handler itself should be handling errors)
        log.error("Unexpected error submitting local activity task to worker", e);
        LocalActivityExecutionContext.AttemptPermit attemptPermit =
            request == null ? null : request.task.getAttemptPermit();
        if (attemptPermit != null) {
          LocalActivityExecutionContext executionContext = request.task.getExecutionContext();
          // Take the permit back through this attempt's owner, under the context monitor, so this
          // release cannot interleave with a markSlotUsed check in the dispatched attempt or race
          // a concurrent permit abandonment, either of which would release the same permit twice.
          // A null return means another owner already released it.
          synchronized (executionContext) {
            SlotPermit ownedPermit = attemptPermit.take();
            if (ownedPermit != null) {
              executionContext.clearPermit(attemptPermit);
              slotSupplier.releaseSlot(
                  SlotReleaseReason.error(new RuntimeException(e)), ownedPermit);
            }
          }
        }
        if (request != null) {
          LocalActivityExecutionContext executionContext = request.task.getExecutionContext();
          // An interrupt (the queue thread is interrupted on shutdown) or a worker that is shutting
          // down says nothing about executor capacity, it must not become a terminal result.
          if (e instanceof RejectedExecutionException
              && running
              && !(e.getCause() instanceof InterruptedException)) {
            // The attempt never entered user code because the executor could not accept it within
            // the bounded offer window — all workers, including abandoned ones, are busy. Complete
            // the execution with a scheduleToStart timeout, a terminal result the workflow observes
            // as a normal Local Activity failure, instead of processingFailed whose workflow task
            // failure semantics would keep retrying invisibly.
            executionContext.callback(
                LocalActivityResult.failed(
                    executionContext.getActivityId(),
                    request.task.getAttemptTask().getAttempt(),
                    RetryState.RETRY_STATE_TIMEOUT,
                    LocalActivityWorker.newTimeoutFailure(
                        TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_START,
                        executionContext.getLastAttemptFailure()),
                    null));
          } else {
            executionContext.callback(
                LocalActivityResult.processingFailed(
                    executionContext.getActivityId(),
                    request.task.getAttemptTask().getAttempt(),
                    e));
          }
        }
        if (e.getCause() instanceof InterruptedException) {
          // It's possible the interrupt happens inside the callback, so check that as well.
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }

  /**
   * Aborts a pending reservation. {@link SlotSupplierFuture#abortReservation()} may throw if the
   * reservation already completed exceptionally or was concurrently aborted, in which case there is
   * no permit to return.
   */
  private static SlotPermit abortReservationQuietly(SlotSupplierFuture future) {
    try {
      return future.abortReservation();
    } catch (CancellationException | CompletionException e) {
      return null;
    }
  }

  private static void cancelScheduleToStart(LocalActivityAttemptTask task) {
    ScheduledFuture<?> scheduleToStartFuture = task.getScheduleToStartFuture();
    if (scheduleToStartFuture != null) {
      scheduleToStartFuture.cancel(false);
    }
  }

  void start() {
    wasEverStarted = true;
    this.queueThreadService.submit(this::processQueue);
  }

  boolean waitOnBackpressure(@Nullable Long acceptanceTimeoutMs) throws InterruptedException {
    boolean accepted;
    if (acceptanceTimeoutMs == null) {
      newExecutionsBackpressureSemaphore.acquire();
      accepted = true;
    } else {
      if (acceptanceTimeoutMs > 0) {
        accepted =
            newExecutionsBackpressureSemaphore.tryAcquire(
                acceptanceTimeoutMs, TimeUnit.MILLISECONDS);
      } else {
        accepted = newExecutionsBackpressureSemaphore.tryAcquire();
      }
    }
    return accepted;
  }

  void submitAttempt(SlotReservationData data, boolean isRetry, LocalActivityAttemptTask task) {
    QueuedLARequest request = new QueuedLARequest(isRetry, data, task);
    requestQueue.add(request);

    if (!isRetry) {
      // If this attempt isn't a retry, that means it had to get a permit from the backpressure
      // semaphore, and therefore we should release that permit now.
      newExecutionsBackpressureSemaphore.release();
    }
  }

  @Override
  public boolean isShutdown() {
    return queueThreadService.isShutdown();
  }

  @Override
  public boolean isTerminated() {
    return queueThreadService.isTerminated();
  }

  @Override
  public CompletableFuture<Void> shutdown(ShutdownManager shutdownManager, boolean interruptTasks) {
    running = false;
    // Always interrupt. This won't cause any *tasks* to be interrupted, since the queue thread is
    // only responsible for handing them out.
    queueThreadService.shutdownNow();

    return interruptTasks
        ? shutdownManager.shutdownExecutorNowUntimed(
            queueThreadService, "LocalActivitySlotSupplierQueue")
        : shutdownManager.shutdownExecutorUntimed(
            queueThreadService, "LocalActivitySlotSupplierQueue");
  }

  @Override
  public void awaitTermination(long timeout, TimeUnit unit) {
    if (!wasEverStarted) {
      // Not entirely clear why this is necessary, but await termination will hang the whole
      // timeout duration if no task was ever submitted.
      return;
    }

    ShutdownManager.awaitTermination(queueThreadService, unit.toMillis(timeout));
  }
}
