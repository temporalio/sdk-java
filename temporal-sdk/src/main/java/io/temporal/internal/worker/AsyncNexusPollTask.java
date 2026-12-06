package io.temporal.internal.worker;

import static io.temporal.serviceclient.MetricsTag.METRICS_TAGS_CALL_OPTIONS_KEY;
import static io.temporal.serviceclient.MetricsTag.WORKER_COMMANDS_CALL_OPTIONS_KEY;

import com.google.protobuf.Timestamp;
import com.uber.m3.tally.Scope;
import io.grpc.Context;
import io.temporal.api.common.v1.WorkerVersionCapabilities;
import io.temporal.api.enums.v1.TaskQueueKind;
import io.temporal.api.taskqueue.v1.PollerPoolInfo;
import io.temporal.api.taskqueue.v1.TaskQueue;
import io.temporal.api.workflowservice.v1.GetSystemInfoResponse;
import io.temporal.api.workflowservice.v1.PollNexusTaskQueueRequest;
import io.temporal.api.workflowservice.v1.PollNexusTaskQueueResponse;
import io.temporal.api.workflowservice.v1.WorkflowServiceGrpc;
import io.temporal.internal.common.GrpcUtils;
import io.temporal.internal.common.ProtobufTimeUtils;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.worker.MetricsType;
import io.temporal.worker.PollerTypeMetricsTag;
import io.temporal.worker.tuning.SlotPermit;
import io.temporal.worker.tuning.SlotReleaseReason;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import javax.annotation.Nonnull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AsyncNexusPollTask implements AsyncPoller.PollTaskAsync<NexusTask> {
  private static final Logger log = LoggerFactory.getLogger(AsyncNexusPollTask.class);

  private final TrackingSlotSupplier<?> slotSupplier;
  private final WorkflowServiceGrpc.WorkflowServiceFutureStub serviceStub;
  private final Scope metricsScope;
  private final PollNexusTaskQueueRequest pollRequest;
  private final Context.CancellableContext grpcContext = Context.ROOT.withCancellation();
  private final PollerTracker pollerTracker;

  public AsyncNexusPollTask(
      @Nonnull WorkflowServiceStubs service,
      @Nonnull String namespace,
      @Nonnull String taskQueue,
      @Nonnull String identity,
      @Nonnull String workerInstanceKey,
      @Nonnull WorkerVersioningOptions versioningOptions,
      @Nonnull Scope metricsScope,
      @Nonnull Supplier<GetSystemInfoResponse.Capabilities> serverCapabilities,
      TrackingSlotSupplier<?> slotSupplier,
      @Nonnull PollerTracker pollerTracker) {
    this(
        service,
        namespace,
        taskQueue,
        identity,
        workerInstanceKey,
        versioningOptions,
        metricsScope,
        serverCapabilities,
        slotSupplier,
        pollerTracker,
        false);
  }

  public AsyncNexusPollTask(
      @Nonnull WorkflowServiceStubs service,
      @Nonnull String namespace,
      @Nonnull String taskQueue,
      @Nonnull String identity,
      @Nonnull String workerInstanceKey,
      @Nonnull WorkerVersioningOptions versioningOptions,
      @Nonnull Scope metricsScope,
      @Nonnull Supplier<GetSystemInfoResponse.Capabilities> serverCapabilities,
      TrackingSlotSupplier<?> slotSupplier,
      @Nonnull PollerTracker pollerTracker,
      boolean workerCommandsTaskQueue) {
    this(
        service,
        namespace,
        taskQueue,
        identity,
        workerInstanceKey,
        versioningOptions,
        metricsScope,
        metricsScope,
        serverCapabilities,
        slotSupplier,
        pollerTracker,
        workerCommandsTaskQueue);
  }

  @SuppressWarnings("deprecation")
  public AsyncNexusPollTask(
      @Nonnull WorkflowServiceStubs service,
      @Nonnull String namespace,
      @Nonnull String taskQueue,
      @Nonnull String identity,
      @Nonnull String workerInstanceKey,
      @Nonnull WorkerVersioningOptions versioningOptions,
      @Nonnull Scope metricsScope,
      @Nonnull Scope rpcMetricsScope,
      @Nonnull Supplier<GetSystemInfoResponse.Capabilities> serverCapabilities,
      TrackingSlotSupplier<?> slotSupplier,
      @Nonnull PollerTracker pollerTracker,
      boolean workerCommandsTaskQueue) {
    this.serviceStub =
        Objects.requireNonNull(service)
            .futureStub()
            .withOption(METRICS_TAGS_CALL_OPTIONS_KEY, Objects.requireNonNull(rpcMetricsScope))
            .withOption(WORKER_COMMANDS_CALL_OPTIONS_KEY, workerCommandsTaskQueue);
    this.metricsScope = Objects.requireNonNull(metricsScope);
    this.slotSupplier = slotSupplier;
    this.pollerTracker = Objects.requireNonNull(pollerTracker);

    PollNexusTaskQueueRequest.Builder pollRequest =
        PollNexusTaskQueueRequest.newBuilder()
            .setNamespace(namespace)
            .setIdentity(identity)
            .setTaskQueue(
                TaskQueue.newBuilder()
                    .setName(taskQueue)
                    .setKind(
                        workerCommandsTaskQueue
                            ? TaskQueueKind.TASK_QUEUE_KIND_WORKER_COMMANDS
                            : TaskQueueKind.TASK_QUEUE_KIND_NORMAL));

    pollRequest.setWorkerInstanceKey(workerInstanceKey);

    if (!workerCommandsTaskQueue) {
      if (versioningOptions.getWorkerDeploymentOptions() != null) {
        pollRequest.setDeploymentOptions(
            WorkerVersioningProtoUtils.deploymentOptionsToProto(
                versioningOptions.getWorkerDeploymentOptions()));
      } else if (serverCapabilities.get().getBuildIdBasedVersioning()) {
        pollRequest.setWorkerVersionCapabilities(
            WorkerVersionCapabilities.newBuilder()
                .setBuildId(versioningOptions.getBuildId())
                .setUseVersioning(versioningOptions.isUsingVersioning())
                .build());
      }
    }
    this.pollRequest = pollRequest.build();
  }

  private volatile IntSupplier pollerTargetSupplier;

  @Override
  public void setPollerTargetSupplier(IntSupplier pollerTargetSupplier) {
    this.pollerTargetSupplier = pollerTargetSupplier;
    pollerTracker.setPollerTargetSupplier(pollerTargetSupplier);
  }

  /**
   * The poll request with the pool's current scaling target attached. Rebuilt per poll because the
   * target moves.
   */
  private PollNexusTaskQueueRequest pollRequestWithScalingInfo() {
    IntSupplier supplier = pollerTargetSupplier;
    if (supplier == null) {
      return pollRequest;
    }
    return pollRequest.toBuilder()
        .setPollerPoolInfo(
            PollerPoolInfo.newBuilder().setTargetPollers(supplier.getAsInt()).build())
        .build();
  }

  @Override
  @SuppressWarnings("deprecation")
  public CompletableFuture<NexusTask> poll(SlotPermit permit) {
    PollNexusTaskQueueRequest request = pollRequestWithScalingInfo();
    if (log.isTraceEnabled()) {
      log.trace("poll request begin: " + request);
    }

    MetricsTag.tagged(metricsScope, PollerTypeMetricsTag.PollerType.NEXUS_TASK)
        .gauge(MetricsType.NUM_POLLERS)
        .update(pollerTracker.pollStarted());

    CompletableFuture<PollNexusTaskQueueResponse> response = null;
    try {
      response =
          grpcContext.call(
              () -> GrpcUtils.toCompletableFuture(serviceStub.pollNexusTaskQueue(request)));
    } catch (Exception e) {
      MetricsTag.tagged(metricsScope, PollerTypeMetricsTag.PollerType.NEXUS_TASK)
          .gauge(MetricsType.NUM_POLLERS)
          .update(pollerTracker.pollCompleted());
      throw new RuntimeException(e);
    }

    return response
        .thenApply(
            r -> {
              if (r == null || r.getTaskToken().isEmpty()) {
                metricsScope.counter(MetricsType.NEXUS_POLL_NO_TASK_COUNTER).inc(1);
                return null;
              }
              pollerTracker.pollSucceeded();
              Timestamp startedTime = ProtobufTimeUtils.getCurrentProtoTime();
              metricsScope
                  .timer(MetricsType.NEXUS_SCHEDULE_TO_START_LATENCY)
                  .record(
                      ProtobufTimeUtils.toM3Duration(
                          startedTime, r.getRequest().getScheduledTime()));
              return new NexusTask(
                  r,
                  permit,
                  () -> slotSupplier.releaseSlot(SlotReleaseReason.taskComplete(), permit));
            })
        .whenComplete(
            (r, e) -> {
              MetricsTag.tagged(metricsScope, PollerTypeMetricsTag.PollerType.NEXUS_TASK)
                  .gauge(MetricsType.NUM_POLLERS)
                  .update(pollerTracker.pollCompleted());
            });
  }

  @Override
  public void cancel(Throwable cause) {
    grpcContext.cancel(cause);
  }

  @Override
  public String getLabel() {
    return "AsyncNexusPollTask";
  }

  @Override
  public String toString() {
    return "AsyncNexusPollTask{}";
  }
}
