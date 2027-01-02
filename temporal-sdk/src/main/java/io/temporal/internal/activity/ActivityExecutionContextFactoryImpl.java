package io.temporal.internal.activity;

import com.uber.m3.tally.Scope;
import io.temporal.client.WorkflowClient;
import io.temporal.common.converter.DataConverter;
import io.temporal.internal.client.external.ManualActivityCompletionClientFactory;
import io.temporal.internal.payload.limits.PayloadErrorLimits;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;
import javax.annotation.Nullable;

public class ActivityExecutionContextFactoryImpl implements ActivityExecutionContextFactory {
  private final WorkflowClient client;
  private final String identity;
  private final String namespace;
  private final Duration maxHeartbeatThrottleInterval;
  private final Duration defaultHeartbeatThrottleInterval;
  private final DataConverter dataConverter;
  private final ScheduledExecutorService heartbeatExecutor;
  private final ManualActivityCompletionClientFactory manualCompletionClientFactory;
  private final @Nullable ExternalStorageRunner externalStorage;
  private final Supplier<PayloadErrorLimits> payloadErrorLimits;
  private final ConcurrentMap<ByteBuffer, ActivityExecutionContextImpl> activeContexts =
      new ConcurrentHashMap<>();
  // Unlike activeContexts, also holds the contexts of activities that returned for async completion
  // with a heartbeat still queued.
  private final ScheduledHeartbeats scheduledHeartbeats = new ScheduledHeartbeats();

  /**
   * @param payloadErrorLimits read when each activity starts, because the namespace's limits are
   *     only known once the worker factory has started.
   */
  public ActivityExecutionContextFactoryImpl(
      WorkflowClient client,
      String identity,
      String namespace,
      Duration maxHeartbeatThrottleInterval,
      Duration defaultHeartbeatThrottleInterval,
      DataConverter dataConverter,
      ScheduledExecutorService heartbeatExecutor,
      @Nullable ExternalStorageRunner externalStorage,
      Supplier<PayloadErrorLimits> payloadErrorLimits) {
    this.payloadErrorLimits = Objects.requireNonNull(payloadErrorLimits);
    this.client = Objects.requireNonNull(client);
    this.identity = identity;
    this.namespace = Objects.requireNonNull(namespace);
    this.maxHeartbeatThrottleInterval = Objects.requireNonNull(maxHeartbeatThrottleInterval);
    this.defaultHeartbeatThrottleInterval =
        Objects.requireNonNull(defaultHeartbeatThrottleInterval);
    this.dataConverter = Objects.requireNonNull(dataConverter);
    this.heartbeatExecutor = Objects.requireNonNull(heartbeatExecutor);
    this.externalStorage = externalStorage;
    this.manualCompletionClientFactory =
        ManualActivityCompletionClientFactory.newFactory(
            client.getWorkflowServiceStubs(), namespace, identity, dataConverter, externalStorage);
  }

  @Override
  public InternalActivityExecutionContext createContext(
      ActivityInfoInternal info, Object activity, Scope metricsScope) {
    ByteBuffer taskToken = taskTokenKey(info.getTaskToken());
    ActivityExecutionContextImpl context =
        new ActivityExecutionContextImpl(
            client,
            namespace,
            activity,
            info,
            dataConverter,
            heartbeatExecutor,
            scheduledHeartbeats,
            manualCompletionClientFactory,
            info.getCompletionHandle(),
            metricsScope,
            identity,
            maxHeartbeatThrottleInterval,
            defaultHeartbeatThrottleInterval,
            () -> cleanupContext(info.getTaskToken(), false),
            externalStorage,
            payloadErrorLimits.get());
    activeContexts.put(taskToken, context);
    return context;
  }

  @Override
  public boolean cleanupContext(byte[] taskToken, boolean cancel) {
    ActivityExecutionContextImpl context = activeContexts.remove(taskTokenKey(taskToken));
    if (context == null) {
      return false;
    }
    if (cancel) {
      context.cancelFromWorkerCommand();
    }
    return true;
  }

  /**
   * Sends the heartbeats held back by throttling on the heartbeat executor, without waiting for
   * their throttle intervals to end. From this call on, {@link
   * io.temporal.activity.ActivityExecutionContext#heartbeat} throws {@link
   * io.temporal.client.ActivityWorkerShutdownException}, and heartbeat calls already in progress
   * are sent without throttling. The heartbeat executor must be shut down only after the returned
   * future completes, because the shutdown cancels the scheduled heartbeats and, on Java 8, also
   * the tasks still queued.
   */
  public CompletableFuture<Void> flushHeartbeatsForShutdown() {
    List<HeartbeatContextImpl> contexts = scheduledHeartbeats.startShutdown();
    CompletableFuture<?>[] flushes = new CompletableFuture<?>[contexts.size()];
    for (int i = 0; i < flushes.length; i++) {
      try {
        flushes[i] =
            CompletableFuture.runAsync(contexts.get(i)::flushForShutdown, heartbeatExecutor);
      } catch (RejectedExecutionException e) {
        // The heartbeat executor was already shut down.
        flushes[i] = CompletableFuture.completedFuture(null);
      }
    }
    return CompletableFuture.allOf(flushes);
  }

  private static ByteBuffer taskTokenKey(byte[] taskToken) {
    return ByteBuffer.wrap(Arrays.copyOf(taskToken, taskToken.length)).asReadOnlyBuffer();
  }
}
