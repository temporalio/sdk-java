package io.temporal.internal.activity;

import static io.temporal.serviceclient.MetricsTag.METRICS_TAGS_CALL_OPTIONS_KEY;

import com.google.common.base.Strings;
import com.google.common.base.Throwables;
import com.google.protobuf.ByteString;
import com.uber.m3.tally.Scope;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.activity.ActivityExecutionContext;
import io.temporal.activity.ActivityInfo;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.enums.v1.TimeoutType;
import io.temporal.api.workflowservice.v1.RecordActivityTaskHeartbeatRequest;
import io.temporal.api.workflowservice.v1.RecordActivityTaskHeartbeatResponse;
import io.temporal.api.workflowservice.v1.RespondActivityTaskFailedRequest;
import io.temporal.client.*;
import io.temporal.common.CancellationToken;
import io.temporal.common.converter.DataConverter;
import io.temporal.failure.TimeoutFailure;
import io.temporal.internal.client.ActivityClientHelper;
import io.temporal.internal.common.FailureUtils;
import io.temporal.internal.common.HeaderUtils;
import io.temporal.internal.common.MetricsUtils;
import io.temporal.internal.concurrent.structured.CancelSource;
import io.temporal.internal.payload.limits.PayloadErrorLimits;
import io.temporal.internal.payload.limits.PayloadLimitViolation;
import io.temporal.internal.payload.limits.PayloadLimitViolationException;
import io.temporal.internal.payload.storage.ActivityStorageTargets;
import io.temporal.internal.payload.storage.ExternalStorageOperations;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.retryer.GrpcRetryer;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.rpcretry.DefaultStubServiceOperationRpcRetryOptions;
import io.temporal.worker.MetricsType;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import javax.annotation.Nullable;
import javax.annotation.concurrent.ThreadSafe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@ThreadSafe
class HeartbeatContextImpl implements HeartbeatContext {
  private static final class HeartbeatAbandonedException extends RuntimeException {
    HeartbeatAbandonedException() {
      super(null, null, false, false);
    }
  }

  private static final Logger log = LoggerFactory.getLogger(HeartbeatContextImpl.class);
  private static final long HEARTBEAT_RETRY_WAIT_MILLIS = 1000;
  // Buffer added to the heartbeat timeout to avoid racing with the server's own timeout tracking.
  private static final long DEFAULT_LOCAL_HEARTBEAT_TIMEOUT_BUFFER_MILLIS = 5000;
  static final String LOCAL_TIMEOUT_BUFFER_PROPERTY = "temporal.activity.localTimeoutBufferMs";

  static long getLocalHeartbeatTimeoutBufferMillis() {
    String val = System.getProperty(LOCAL_TIMEOUT_BUFFER_PROPERTY);
    if (val != null) {
      try {
        return Long.parseLong(val);
      } catch (NumberFormatException e) {
        log.warn("Invalid {} value: {}", LOCAL_TIMEOUT_BUFFER_PROPERTY, val);
      }
    }
    return DEFAULT_LOCAL_HEARTBEAT_TIMEOUT_BUFFER_MILLIS;
  }

  private final Lock lock = new ReentrantLock();

  private final WorkflowServiceStubs service;
  private final String namespace;
  private final ActivityInfo info;
  private final String identity;
  private final ScheduledExecutorService heartbeatExecutor;
  private final ScheduledHeartbeats scheduledHeartbeats;
  private final long heartbeatIntervalMillis;
  private final DataConverter dataConverter;
  private final DataConverter heartbeatDataConverter;
  private final @Nullable ExternalStorageRunner externalStorage;

  private final Scope metricsScope;
  private final Optional<Payloads> prevAttemptHeartbeatDetails;
  private final long heartbeatTimeoutMillis;
  private final long localHeartbeatTimeoutBufferMillis;
  private final PayloadErrorLimits payloadErrorLimits;
  private final GrpcRetryer grpcRetryer;
  private volatile @Nullable PayloadLimitFailure payloadLimitFailure;

  // turned into true on a reception of the first heartbeat
  private boolean receivedAHeartbeat = false;
  private Object lastDetails;
  private boolean hasOutstandingHeartbeat;
  private ScheduledFuture<?> scheduledHeartbeat;

  // Deadline (in nanos, from System.nanoTime()) by which a successful heartbeat must occur.
  // 0 means no local timeout is active.
  private long heartbeatTimeoutDeadlineNanos;
  private boolean heartbeatTimedOut;
  private boolean rejectNewHeartbeats;

  private volatile CompletableFuture<Void> outstandingOffloadAbandon;
  private final AtomicInteger pendingAbandons = new AtomicInteger();

  private ActivityCompletionException lastException;
  private final CancelSource<ActivityCanceledException> cancellationSource =
      new CancelSource<>(ActivityCanceledException::new);

  public HeartbeatContextImpl(
      WorkflowServiceStubs service,
      String namespace,
      ActivityInfo info,
      DataConverter dataConverter,
      ScheduledExecutorService heartbeatExecutor,
      ScheduledHeartbeats scheduledHeartbeats,
      Scope metricsScope,
      String identity,
      Duration maxHeartbeatThrottleInterval,
      Duration defaultHeartbeatThrottleInterval,
      @Nullable ExternalStorageRunner externalStorage,
      PayloadErrorLimits payloadErrorLimits) {
    this(
        service,
        namespace,
        info,
        dataConverter,
        heartbeatExecutor,
        scheduledHeartbeats,
        metricsScope,
        identity,
        maxHeartbeatThrottleInterval,
        defaultHeartbeatThrottleInterval,
        externalStorage,
        payloadErrorLimits,
        getLocalHeartbeatTimeoutBufferMillis());
  }

  HeartbeatContextImpl(
      WorkflowServiceStubs service,
      String namespace,
      ActivityInfo info,
      DataConverter dataConverter,
      ScheduledExecutorService heartbeatExecutor,
      ScheduledHeartbeats scheduledHeartbeats,
      Scope metricsScope,
      String identity,
      Duration maxHeartbeatThrottleInterval,
      Duration defaultHeartbeatThrottleInterval,
      @Nullable ExternalStorageRunner externalStorage,
      PayloadErrorLimits payloadErrorLimits,
      long localHeartbeatTimeoutBufferMillis) {
    this.service = service;
    this.payloadErrorLimits = payloadErrorLimits;
    this.grpcRetryer = new GrpcRetryer(service.getServerCapabilities());
    this.metricsScope = metricsScope;
    this.dataConverter = dataConverter;
    this.externalStorage = externalStorage;
    this.heartbeatDataConverter =
        dataConverter.withContext(ActivitySerializationContexts.result(namespace, info));
    this.namespace = namespace;
    this.info = info;
    this.identity = identity;
    this.prevAttemptHeartbeatDetails = info.getHeartbeatDetails();
    this.heartbeatExecutor = heartbeatExecutor;
    this.scheduledHeartbeats = scheduledHeartbeats;
    this.heartbeatIntervalMillis =
        getHeartbeatIntervalMs(
            info.getHeartbeatTimeout(),
            maxHeartbeatThrottleInterval,
            defaultHeartbeatThrottleInterval);
    this.heartbeatTimeoutMillis = info.getHeartbeatTimeout().toMillis();
    this.localHeartbeatTimeoutBufferMillis = localHeartbeatTimeoutBufferMillis;
    if (this.heartbeatTimeoutMillis > 0) {
      this.heartbeatTimeoutDeadlineNanos = computeHeartbeatTimeoutDeadlineNanos();
    }
  }

  /**
   * @see ActivityExecutionContext#heartbeat(Object)
   */
  @Override
  public <V> void heartbeat(V details) throws ActivityCompletionException {
    if (heartbeatExecutor.isShutdown() || scheduledHeartbeats.isShuttingDown()) {
      throw new ActivityWorkerShutdownException(info);
    }
    requestOffloadAbandon();
    lock.lock();
    pendingAbandons.decrementAndGet();
    try {
      checkHeartbeatTimeoutDeadlineLocked();
      if (rejectNewHeartbeats) {
        throw new IllegalStateException("Cannot record heartbeats after async activity completion");
      }
      receivedAHeartbeat = true;
      lastDetails = details;
      hasOutstandingHeartbeat = true;
      // Only do sync heartbeat if there is no such call scheduled.
      if (scheduledHeartbeat == null) {
        doHeartBeatLocked(details);
      }
      if (lastException != null) {
        throw lastException;
      }
      cancellationSource.token().throwIfCancellationRequested();
    } finally {
      lock.unlock();
      reportPendingPayloadLimitFailure();
    }
  }

  /**
   * @see ActivityExecutionContext#getHeartbeatDetails(Class, Type)
   */
  @Override
  @SuppressWarnings("unchecked")
  public <V> Optional<V> getHeartbeatDetails(Class<V> detailsClass, Type detailsGenericType) {
    lock.lock();
    try {
      if (receivedAHeartbeat) {
        return Optional.ofNullable((V) this.lastDetails);
      } else {
        return Optional.ofNullable(
            heartbeatDataConverter.fromPayloads(
                0, prevAttemptHeartbeatDetails, detailsClass, detailsGenericType));
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * @see ActivityExecutionContext#getLastHeartbeatDetails(Class, Type)
   */
  @Override
  @SuppressWarnings("unchecked")
  public <V> Optional<V> getLastHeartbeatDetails(Class<V> detailsClass, Type detailsGenericType) {
    lock.lock();
    try {
      return Optional.ofNullable(
          heartbeatDataConverter.fromPayloads(
              0, prevAttemptHeartbeatDetails, detailsClass, detailsGenericType));
    } finally {
      lock.unlock();
    }
  }

  @Override
  public Object getLatestHeartbeatDetails() {
    lock.lock();
    try {
      if (receivedAHeartbeat) {
        return this.lastDetails;
      }
      return null;
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void cancelOutstandingHeartbeat() {
    requestOffloadAbandon();
    lock.lock();
    pendingAbandons.decrementAndGet();
    try {
      cancelScheduledHeartbeatLocked();
      heartbeatTimeoutDeadlineNanos = 0;
      hasOutstandingHeartbeat = false;
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void cancelFromWorkerCommand() {
    requestOffloadAbandon();
    lock.lock();
    pendingAbandons.decrementAndGet();
    try {
      requestCancelLocked();
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void asyncCompletionStarted() {
    lock.lock();
    try {
      rejectNewHeartbeats = true;
    } finally {
      lock.unlock();
    }
  }

  @Override
  public CancellationToken<ActivityCanceledException> getCancellationToken() {
    return cancellationSource.token();
  }

  private void doHeartBeatLocked(Object details) {
    long nextHeartbeatDelay;
    try {
      // An activity failed for an oversized heartbeat sends no more heartbeats: each would fail
      // the activity again. The violation is checked again after the send, because the send is
      // what finds the first one.
      if (payloadLimitFailure == null) {
        sendHeartbeatRequest(details);
      }
      hasOutstandingHeartbeat = false;
      if (payloadLimitFailure != null) {
        clearScheduledHeartbeatLocked();
        return;
      }
      nextHeartbeatDelay = heartbeatIntervalMillis;
      // Reset the local heartbeat timeout deadline only on successful send.
      // If sends keep failing, the next heartbeat() call after the deadline will cancel the
      // activity.
      if (heartbeatTimeoutDeadlineNanos != 0) {
        heartbeatTimeoutDeadlineNanos = computeHeartbeatTimeoutDeadlineNanos();
      }
    } catch (HeartbeatAbandonedException e) {
      clearScheduledHeartbeatLocked();
      return;
    } catch (StatusRuntimeException e) {
      // Not rethrowing to not fail activity implementation on intermittent connection or Temporal
      // errors.
      log.warn("Heartbeat failed", e);
      nextHeartbeatDelay = HEARTBEAT_RETRY_WAIT_MILLIS;
    } catch (Exception e) {
      log.error("Unexpected exception", e);
      nextHeartbeatDelay = HEARTBEAT_RETRY_WAIT_MILLIS;
    }

    scheduleNextHeartbeatLocked(nextHeartbeatDelay);
  }

  private void scheduleNextHeartbeatLocked(long delay) {
    if (!scheduledHeartbeats.add(this)) {
      // The worker is shutting down, so heartbeats are not throttled anymore.
      clearScheduledHeartbeatLocked();
      return;
    }
    try {
      scheduledHeartbeat =
          heartbeatExecutor.schedule(
              () -> {
                lock.lock();
                try {
                  if (hasOutstandingHeartbeat) {
                    doHeartBeatLocked(lastDetails);
                  } else {
                    // if no new heartbeats have been submitted in the previous time interval, we
                    // don't need to throttle
                    // and the next heartbeat should go immediately without following a schedule.
                    clearScheduledHeartbeatLocked();
                  }
                } finally {
                  lock.unlock();
                  reportPendingPayloadLimitFailure();
                }
              },
              delay,
              TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException e) {
      // The heartbeat executor is shut down. The heartbeat call that follows is rejected with an
      // ActivityWorkerShutdownException.
      clearScheduledHeartbeatLocked();
    }
  }

  private void cancelScheduledHeartbeatLocked() {
    if (scheduledHeartbeat != null) {
      scheduledHeartbeat.cancel(false);
      clearScheduledHeartbeatLocked();
    }
  }

  private void clearScheduledHeartbeatLocked() {
    scheduledHeartbeat = null;
    scheduledHeartbeats.remove(this);
  }

  /**
   * Sends the heartbeat held back by throttling now instead of at the end of the throttle interval.
   * Called after {@link ScheduledHeartbeats#startShutdown()}, before the worker shuts down the
   * heartbeat executor, which cancels the scheduled heartbeats.
   */
  void flushForShutdown() {
    lock.lock();
    try {
      if (scheduledHeartbeat == null) {
        return;
      }
      cancelScheduledHeartbeatLocked();
      if (hasOutstandingHeartbeat) {
        doHeartBeatLocked(lastDetails);
      }
    } finally {
      lock.unlock();
      reportPendingPayloadLimitFailure();
    }
  }

  private long computeHeartbeatTimeoutDeadlineNanos() {
    return System.nanoTime()
        + TimeUnit.MILLISECONDS.toNanos(heartbeatTimeoutMillis + localHeartbeatTimeoutBufferMillis);
  }

  private void checkHeartbeatTimeoutDeadlineLocked() {
    if (heartbeatTimedOut) {
      throw new ActivityCanceledException(
          info, new TimeoutFailure(null, null, TimeoutType.TIMEOUT_TYPE_HEARTBEAT));
    }
    if (heartbeatTimeoutDeadlineNanos != 0 && System.nanoTime() >= heartbeatTimeoutDeadlineNanos) {
      heartbeatTimedOut = true;
      log.warn(
          "Activity heartbeat timed out locally. ActivityId={}, activityType={}",
          info.getActivityId(),
          info.getActivityType());
      throw new ActivityCanceledException(
          info, new TimeoutFailure(null, null, TimeoutType.TIMEOUT_TYPE_HEARTBEAT));
    }
  }

  private StorageDriverTargetInfo activityStorageTarget() {
    return storageTargetForActivity(namespace, info);
  }

  /**
   * Standalone activities target the activity; workflow activities target their workflow, matching
   * where {@link io.temporal.internal.worker.ActivityWorker} stores the activity task payloads. A
   * non-empty {@code activityRunId} marks a standalone activity.
   */
  static StorageDriverTargetInfo storageTargetForActivity(String namespace, ActivityInfo info) {
    return ActivityStorageTargets.newBuilder(namespace)
        .setActivity(info.getActivityId(), info.getActivityRunId(), info.getActivityType())
        .setWorkflow(
            Strings.emptyToNull(info.getWorkflowId()),
            Strings.emptyToNull(info.getWorkflowRunId()),
            info.getWorkflowType())
        .build();
  }

  /**
   * Offloads large heartbeat payloads aborting if the store call runs longer than the heartbeat
   * interval, if a newer heartbeat supersedes this one, or if the activity is cancelled.
   */
  private void offloadHeartbeat(RecordActivityTaskHeartbeatRequest.Builder builder) {
    CancelSource<CancellationException> offloadCancel =
        new CancelSource<>(CancellationException::new);
    CompletableFuture<Void> abandon = new CompletableFuture<>();
    CancellationToken.Registration onActivityCancel =
        cancellationSource
            .token()
            .onCancel(
                () -> {
                  offloadCancel.cancel();
                  abandon.complete(null);
                });
    outstandingOffloadAbandon = abandon;
    try {
      if (pendingAbandons.get() > 0) {
        throw new HeartbeatAbandonedException();
      }
      CompletableFuture<Void> store =
          externalStorage.storeAsync(builder, activityStorageTarget(), null, offloadCancel.token());
      CompletableFuture.anyOf(store, abandon).get(heartbeatIntervalMillis, TimeUnit.MILLISECONDS);
      if (!store.isDone()) {
        offloadCancel.cancel();
        throw new HeartbeatAbandonedException();
      }
      store.get();
      // The interval bounds the storage calls, which can be cancelled. The details already went
      // through this codec untimed on this thread, and so do their references.
      ExternalStorageOperations.encodeReferences(
          externalStorage, builder, HeaderUtils.resolveHeaderCodec(heartbeatDataConverter));
    } catch (TimeoutException e) {
      offloadCancel.cancel();
      throw new CancellationException(
          "External storage did not store the heartbeat details within the heartbeat interval");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      offloadCancel.cancel();
      CancellationException cancelled =
          new CancellationException("External storage store interrupted");
      cancelled.initCause(e);
      throw cancelled;
    } catch (ExecutionException e) {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      Throwables.throwIfUnchecked(cause);
      throw new CompletionException(cause);
    } finally {
      outstandingOffloadAbandon = null;
      onActivityCancel.close();
    }
  }

  private void requestOffloadAbandon() {
    pendingAbandons.incrementAndGet();
    CompletableFuture<Void> outstanding = outstandingOffloadAbandon;
    if (outstanding != null) {
      outstanding.complete(null);
    }
  }

  private void sendHeartbeatRequest(Object details) {
    try {
      RecordActivityTaskHeartbeatRequest.Builder builder =
          RecordActivityTaskHeartbeatRequest.newBuilder()
              .setTaskToken(ByteString.copyFrom(info.getTaskToken()))
              .setNamespace(namespace)
              .setIdentity(identity);
      heartbeatDataConverter.toPayloads(details).ifPresent(builder::setDetails);
      if (externalStorage != null) {
        offloadHeartbeat(builder);
      }
      RecordActivityTaskHeartbeatRequest request = builder.build();
      RecordActivityTaskHeartbeatResponse status =
          ActivityClientHelper.sendHeartbeatRequest(
              service, request, metricsScope, payloadErrorLimits);
      if (status.getCancelRequested()) {
        requestCancelLocked();
      } else if (status.getActivityReset()) {
        lastException = new ActivityResetException(info);
      } else if (status.getActivityPaused()) {
        lastException = new ActivityPausedException(info);
      } else {
        lastException = null;
      }
    } catch (StatusRuntimeException e) {
      Optional<PayloadLimitViolationException> violationException =
          PayloadLimitViolationException.find(e);
      if (violationException.isPresent()) {
        failWithPayloadsTooLargeLocked(violationException.get().getViolation());
        // Cancellation is how the running activity learns that it was failed.
        requestCancelLocked();
      } else if (e.getStatus().getCode() == Status.Code.NOT_FOUND) {
        lastException = new ActivityNotExistsException(info, e);
      } else if (e.getStatus().getCode() == Status.Code.INVALID_ARGUMENT
          || e.getStatus().getCode() == Status.Code.FAILED_PRECONDITION) {
        lastException = new ActivityCompletionFailureException(info, e);
      } else {
        throw e;
      }
    }
  }

  /**
   * Queues the failure for a heartbeat over the payload error limits. {@link
   * #reportPendingPayloadLimitFailure} sends it once the lock is released, so that retrying the
   * call does not hold the lock.
   */
  private void failWithPayloadsTooLargeLocked(PayloadLimitViolation violation) {
    MetricsUtils.countPayloadsTooLargeFailure(
        metricsScope, MetricsType.ACTIVITY_EXEC_FAILED_COUNTER);
    // Set before cancellation is requested, so an activity that sees the cancellation also sees how
    // its outcome must be reported.
    payloadLimitFailure =
        new PayloadLimitFailure(
            violation,
            RespondActivityTaskFailedRequest.newBuilder()
                .setTaskToken(ByteString.copyFrom(info.getTaskToken()))
                .setNamespace(namespace)
                .setIdentity(identity)
                .setFailure(
                    heartbeatDataConverter.exceptionToFailure(
                        FailureUtils.newPayloadsTooLargeFailure(violation)))
                .build());
  }

  /** Sends the failure queued by an oversized heartbeat, if any. Called without the lock held. */
  private void reportPendingPayloadLimitFailure() {
    PayloadLimitFailure failure = payloadLimitFailure;
    if (failure == null) {
      return;
    }
    RespondActivityTaskFailedRequest request = failure.claim();
    if (request == null) {
      return;
    }
    boolean sent = false;
    try {
      grpcRetryer.retry(
          () ->
              service
                  .blockingStub()
                  .withOption(METRICS_TAGS_CALL_OPTIONS_KEY, metricsScope)
                  .respondActivityTaskFailed(request),
          new GrpcRetryer.GrpcRetryerOptions(
              DefaultStubServiceOperationRpcRetryOptions.INSTANCE, null));
      sent = true;
    } catch (Exception e) {
      // Giving up here is OK because the activity will still report the failure itself when it
      // finishes.
      log.warn("Failed to fail activity after an oversized heartbeat", e);
    } finally {
      failure.reported.complete(sent);
    }
  }

  @Override
  public boolean awaitTaskReported() {
    PayloadLimitFailure failure = payloadLimitFailure;
    return failure != null && failure.reported.join();
  }

  @Override
  @Nullable
  public PayloadLimitViolation getPayloadLimitViolation() {
    PayloadLimitFailure failure = payloadLimitFailure;
    return failure == null ? null : failure.violation;
  }

  private void requestCancelLocked() {
    ActivityCanceledException exception = new ActivityCanceledException(info);
    lastException = exception;
    cancellationSource.cancel(exception);
  }

  private static long getHeartbeatIntervalMs(
      Duration activityHeartbeatTimeout,
      Duration maxHeartbeatThrottleInterval,
      Duration defaultHeartbeatThrottleInterval) {
    long interval =
        activityHeartbeatTimeout.isZero()
            ? defaultHeartbeatThrottleInterval.toMillis()
            : (long) (0.8 * activityHeartbeatTimeout.toMillis());
    return Math.min(interval, maxHeartbeatThrottleInterval.toMillis());
  }

  /**
   * The failure of an activity whose heartbeat exceeded the payload error limits. Its request is
   * claimed by the one thread that sends it, and {@link #reported} completes with whether that send
   * succeeded.
   */
  private static final class PayloadLimitFailure {
    final PayloadLimitViolation violation;
    final CompletableFuture<Boolean> reported = new CompletableFuture<>();
    private final AtomicReference<RespondActivityTaskFailedRequest> request;

    PayloadLimitFailure(PayloadLimitViolation violation, RespondActivityTaskFailedRequest request) {
      this.violation = violation;
      this.request = new AtomicReference<>(request);
    }

    /** Returns the request to send, or null if another thread has already claimed it. */
    @Nullable
    RespondActivityTaskFailedRequest claim() {
      return request.getAndSet(null);
    }
  }
}
