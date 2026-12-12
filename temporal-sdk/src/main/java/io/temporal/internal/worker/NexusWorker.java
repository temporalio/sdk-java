package io.temporal.internal.worker;

import static io.temporal.serviceclient.MetricsTag.METRICS_TAGS_CALL_OPTIONS_KEY;
import static io.temporal.serviceclient.MetricsTag.TASK_FAILURE_TYPE;
import static io.temporal.serviceclient.MetricsTag.WORKER_COMMANDS_CALL_OPTIONS_KEY;

import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import com.uber.m3.tally.NoopScope;
import com.uber.m3.tally.Scope;
import com.uber.m3.tally.Stopwatch;
import com.uber.m3.util.Duration;
import com.uber.m3.util.ImmutableMap;
import io.grpc.Deadline;
import io.grpc.StatusRuntimeException;
import io.nexusrpc.OperationState;
import io.nexusrpc.handler.HandlerException;
import io.temporal.api.enums.v1.TaskQueueType;
import io.temporal.api.failure.v1.Failure;
import io.temporal.api.nexus.v1.*;
import io.temporal.api.workflowservice.v1.*;
import io.temporal.common.converter.DataConverter;
import io.temporal.internal.common.FailureUtils;
import io.temporal.internal.common.HeaderUtils;
import io.temporal.internal.common.MetricsUtils;
import io.temporal.internal.common.NexusUtil;
import io.temporal.internal.common.ProtobufTimeUtils;
import io.temporal.internal.common.env.EnvironmentVariableUtils;
import io.temporal.internal.concurrent.structured.CancelSource;
import io.temporal.internal.logging.LoggerTag;
import io.temporal.internal.logging.PrefixedMdc;
import io.temporal.internal.nexus.NexusSerializationContexts;
import io.temporal.internal.payload.limits.PayloadErrorLimits;
import io.temporal.internal.payload.limits.PayloadLimitViolation;
import io.temporal.internal.payload.limits.PayloadLimitViolationException;
import io.temporal.internal.payload.storage.ExternalStorageException;
import io.temporal.internal.payload.storage.ExternalStorageNotConfiguredException;
import io.temporal.internal.payload.storage.ExternalStorageOperations;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.payload.storage.NexusStorageTargets;
import io.temporal.internal.payload.storage.ReferenceCodecException;
import io.temporal.internal.payload.visitor.SystemPayloadException;
import io.temporal.internal.retryer.GrpcRetryer;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.context.NexusSerializationContext;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.rpcretry.DefaultStubServiceOperationRpcRetryOptions;
import io.temporal.worker.MetricsType;
import io.temporal.worker.WorkerMetricsTag;
import io.temporal.worker.tuning.*;
import io.temporal.worker.tuning.PollerBehaviorAutoscaling;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class NexusWorker implements SuspendableWorker {
  private static final Logger log = LoggerFactory.getLogger(NexusWorker.class);
  private static final String ENABLE_WORKER_COMMAND_METRICS =
      "TEMPORAL_ENABLE_WORKER_COMMAND_METRICS";
  private static final String WORKER_COMMAND_METRICS_TASK_QUEUE = "temporal-sys-worker-commands";

  private SuspendableWorker poller = new NoopWorker();
  private PollTaskExecutor<NexusTask> pollTaskExecutor;

  private final NexusTaskHandler handler;
  private final WorkflowServiceStubs service;
  private final String namespace;
  private final String taskQueue;
  private final SingleWorkerOptions options;
  private PollerOptions pollerOptions;
  private final Scope workerMetricsScope;
  private final Scope rpcMetricsScope;
  private final DataConverter dataConverter;
  private final GrpcRetryer grpcRetryer;
  private final GrpcRetryer.GrpcRetryerOptions replyGrpcRetryerOptions;
  private final TrackingSlotSupplier<NexusSlotInfo> slotSupplier;
  private final NamespaceCapabilities namespaceCapabilities;

  final CancelSource<CancellationException> storageCancellation =
      new CancelSource<>(() -> new CancellationException("Worker shutdown"));
  private final boolean forceOldFailureFormat;
  private final boolean workerCommandsTaskQueue;
  private final TaskCounter taskCounter = new TaskCounter();
  private final PollerTracker pollerTracker = new PollerTracker();

  public NexusWorker(
      @Nonnull WorkflowServiceStubs service,
      @Nonnull String namespace,
      @Nonnull String taskQueue,
      @Nonnull SingleWorkerOptions options,
      @Nonnull NexusTaskHandler handler,
      @Nonnull DataConverter dataConverter,
      @Nonnull SlotSupplier<NexusSlotInfo> slotSupplier,
      @Nonnull NamespaceCapabilities namespaceCapabilities) {
    this(
        service,
        namespace,
        taskQueue,
        options,
        handler,
        dataConverter,
        slotSupplier,
        namespaceCapabilities,
        false);
  }

  public NexusWorker(
      @Nonnull WorkflowServiceStubs service,
      @Nonnull String namespace,
      @Nonnull String taskQueue,
      @Nonnull SingleWorkerOptions options,
      @Nonnull NexusTaskHandler handler,
      @Nonnull DataConverter dataConverter,
      @Nonnull SlotSupplier<NexusSlotInfo> slotSupplier,
      @Nonnull NamespaceCapabilities namespaceCapabilities,
      boolean workerCommandsTaskQueue) {
    this.service = Objects.requireNonNull(service);
    this.namespace = Objects.requireNonNull(namespace);
    this.taskQueue = Objects.requireNonNull(taskQueue);
    this.handler = Objects.requireNonNull(handler);
    this.dataConverter = Objects.requireNonNull(dataConverter);
    this.options = Objects.requireNonNull(options);
    this.pollerOptions = getPollerOptions(options);
    this.rpcMetricsScope =
        MetricsTag.tagged(options.getMetricsScope(), WorkerMetricsTag.WorkerType.NEXUS_WORKER);
    if (!workerCommandsTaskQueue) {
      this.workerMetricsScope = rpcMetricsScope;
    } else if (Boolean.parseBoolean(
        EnvironmentVariableUtils.readString(ENABLE_WORKER_COMMAND_METRICS))) {
      this.workerMetricsScope =
          MetricsTag.tagged(
              rpcMetricsScope, MetricsTag.TASK_QUEUE, WORKER_COMMAND_METRICS_TASK_QUEUE);
    } else {
      this.workerMetricsScope = new NoopScope();
    }
    this.grpcRetryer = new GrpcRetryer(service.getServerCapabilities());
    this.replyGrpcRetryerOptions =
        new GrpcRetryer.GrpcRetryerOptions(
            DefaultStubServiceOperationRpcRetryOptions.INSTANCE,
            null,
            workerCommandsTaskQueue ? taskQueue : null);

    this.slotSupplier = new TrackingSlotSupplier<>(slotSupplier, this.workerMetricsScope);
    this.namespaceCapabilities = namespaceCapabilities;
    this.workerCommandsTaskQueue = workerCommandsTaskQueue;
    // Allow tests to force old format for backward compatibility testing
    String forceOldFormat = System.getProperty("temporal.nexus.forceOldFailureFormat");
    this.forceOldFailureFormat = "true".equalsIgnoreCase(forceOldFormat);
  }

  @Override
  public boolean start() {
    if (handler.start()) {
      // Auto-enroll into poller autoscaling if the namespace advertises the capability and this
      // poller type was left at its default. Resolved here (after namespace capabilities are known)
      // so the poller built below reflects the effective behavior.
      this.pollerOptions =
          PollerOptions.maybeEnrollInPollerAutoscaling(pollerOptions, namespaceCapabilities);
      this.pollTaskExecutor =
          new PollTaskExecutor<>(
              namespace,
              taskQueue,
              options.getIdentity(),
              new TaskHandlerImpl(handler),
              pollerOptions,
              slotSupplier.maximumSlots().orElse(Integer.MAX_VALUE),
              options.isUsingVirtualThreads(),
              options.getLoggerMdc());
      boolean useAsyncPoller =
          pollerOptions.getPollerBehavior() instanceof PollerBehaviorAutoscaling;
      if (useAsyncPoller) {
        poller =
            new AsyncPoller<>(
                slotSupplier,
                new SlotReservationData(taskQueue, options.getIdentity(), options.getBuildId()),
                new AsyncNexusPollTask(
                    service,
                    namespace,
                    taskQueue,
                    options.getIdentity(),
                    options.getWorkerInstanceKey(),
                    options.getWorkerVersioningOptions(),
                    workerMetricsScope,
                    rpcMetricsScope,
                    service.getServerCapabilities(),
                    this.slotSupplier,
                    pollerTracker,
                    workerCommandsTaskQueue),
                this.pollTaskExecutor,
                pollerOptions,
                namespaceCapabilities,
                workerMetricsScope);
      } else {
        poller =
            new MultiThreadedPoller<>(
                options.getIdentity(),
                new NexusPollTask(
                    service,
                    namespace,
                    taskQueue,
                    options.getIdentity(),
                    options.getWorkerInstanceKey(),
                    options.getWorkerVersioningOptions(),
                    this.slotSupplier,
                    workerMetricsScope,
                    rpcMetricsScope,
                    service.getServerCapabilities(),
                    pollerTracker,
                    pollerOptions.getFixedPollerCount(),
                    workerCommandsTaskQueue),
                this.pollTaskExecutor,
                pollerOptions,
                workerMetricsScope,
                namespaceCapabilities);
      }
      poller.start();
      workerMetricsScope.counter(MetricsType.WORKER_START_COUNTER).inc(1);
      return true;
    } else {
      return false;
    }
  }

  @Override
  public CompletableFuture<Void> shutdown(ShutdownManager shutdownManager, boolean interruptTasks) {
    if (interruptTasks) {
      storageCancellation.cancel();
    }
    String supplierName = this + "#executorSlots";
    CompletableFuture<Void> pollerShutdown = poller.shutdown(shutdownManager, interruptTasks);
    if (workerCommandsTaskQueue
        && !interruptTasks
        && namespaceCapabilities.isGracefulPollShutdown()) {
      // Poller shutdown closes admission immediately. Wake any suspended poller so it can exit.
      poller.resumePolling();
      ShutdownWorkerRequest request =
          ShutdownWorkerRequest.newBuilder()
              .setNamespace(namespace)
              .setIdentity(options.getIdentity())
              .setWorkerInstanceKey(options.getWorkerInstanceKey())
              .setTaskQueue(taskQueue)
              .setReason("graceful shutdown")
              .addTaskQueueTypes(TaskQueueType.TASK_QUEUE_TYPE_NEXUS)
              .build();
      CompletableFuture<Void> gracefulPollerShutdown = pollerShutdown;
      // The RPC and poll completion share one timeout budget.
      Deadline deadline =
          Deadline.after(service.getOptions().getRpcTimeout().toMillis(), TimeUnit.MILLISECONDS);
      CompletableFuture<Boolean> gracefulShutdown =
          shutdownManager
              .waitOnWorkerShutdownRequestResult(
                  service.futureStub().withDeadline(deadline).shutdownWorker(request))
              .thenCompose(
                  succeeded ->
                      succeeded
                          ? gracefulPollerShutdown.thenApply(ignored -> true)
                          : CompletableFuture.completedFuture(false));
      pollerShutdown =
          shutdownManager
              .waitForCompletionUntil(gracefulShutdown, deadline)
              .thenCompose(
                  completed ->
                      completed
                          ? CompletableFuture.completedFuture(null)
                          : poller.shutdown(shutdownManager, true));
    }
    return pollerShutdown
        .thenCompose(
            ignore ->
                !interruptTasks
                    ? shutdownManager.waitForSupplierPermitsReleasedUnlimited(
                        slotSupplier, supplierName)
                    : CompletableFuture.completedFuture(null))
        .thenCompose(
            ignore ->
                pollTaskExecutor != null
                    ? pollTaskExecutor.shutdown(shutdownManager, interruptTasks)
                    : CompletableFuture.completedFuture(null))
        .exceptionally(
            e -> {
              log.error("Unexpected exception during shutdown", e);
              return null;
            });
  }

  @Override
  public void awaitTermination(long timeout, TimeUnit unit) {
    long timeoutMillis = ShutdownManager.awaitTermination(poller, unit.toMillis(timeout));
    ShutdownManager.awaitTermination(pollTaskExecutor, timeoutMillis);
  }

  @Override
  public void suspendPolling() {
    poller.suspendPolling();
  }

  @Override
  public void resumePolling() {
    poller.resumePolling();
  }

  @Override
  public boolean isShutdown() {
    return poller.isShutdown();
  }

  @Override
  public boolean isTerminated() {
    return poller.isTerminated() && (pollTaskExecutor == null || pollTaskExecutor.isTerminated());
  }

  @Override
  public boolean isSuspended() {
    return poller.isSuspended();
  }

  @Override
  public WorkerLifecycleState getLifecycleState() {
    return poller.getLifecycleState();
  }

  private PollerOptions getPollerOptions(SingleWorkerOptions options) {
    PollerOptions pollerOptions = options.getPollerOptions();
    if (pollerOptions.getPollThreadNamePrefix() == null) {
      pollerOptions =
          PollerOptions.newBuilder(pollerOptions)
              .setPollThreadNamePrefix(
                  WorkerThreadsNameHelper.getNexusPollerThreadPrefix(namespace, taskQueue))
              .build();
    }
    return pollerOptions;
  }

  public TrackingSlotSupplier<NexusSlotInfo> getSlotSupplier() {
    return slotSupplier;
  }

  public TaskCounter getTaskCounter() {
    return taskCounter;
  }

  public PollerOptions getPollerOptions() {
    return pollerOptions;
  }

  public PollerTracker getPollerTracker() {
    return pollerTracker;
  }

  @Override
  public String toString() {
    return String.format(
        "NexusWorker{identity=%s, namespace=%s, taskQueue=%s}",
        options.getIdentity(), namespace, taskQueue);
  }

  private static @Nullable SystemPayloadException findSystemPayloadException(Throwable e) {
    // The identity set stops the search if the causes make a loop.
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Throwable cause = e; cause != null && seen.add(cause); cause = cause.getCause()) {
      if (cause instanceof SystemPayloadException) {
        return (SystemPayloadException) cause;
      }
    }
    return null;
  }

  /**
   * Converts an invalid system Nexus envelope to a handler error. Only an unknown message type is
   * retryable, because a worker with a newer SDK can know it.
   */
  private static HandlerException systemPayloadToHandlerException(SystemPayloadException e) {
    if (e.getReason() == SystemPayloadException.Reason.UNKNOWN_MESSAGE_TYPE) {
      return new HandlerException(
          HandlerException.ErrorType.INTERNAL,
          "unrecognized system Nexus envelope message type \"" + e.getMessageType() + "\"",
          e,
          HandlerException.RetryBehavior.RETRYABLE);
    }
    return new HandlerException(
        HandlerException.ErrorType.BAD_REQUEST, "invalid system Nexus operation input", e);
  }

  private class TaskHandlerImpl implements PollTaskExecutor.TaskHandler<NexusTask> {

    final NexusTaskHandler handler;

    private TaskHandlerImpl(NexusTaskHandler handler) {
      this.handler = handler;
    }

    private String getNexusTaskService(PollNexusTaskQueueResponseOrBuilder pollResponse) {
      Request request = pollResponse.getRequest();
      if (request.hasStartOperation()) {
        return request.getStartOperation().getService();
      } else if (request.hasCancelOperation()) {
        return request.getCancelOperation().getService();
      }
      return "";
    }

    private String getNexusTaskOperation(PollNexusTaskQueueResponseOrBuilder pollResponse) {
      Request request = pollResponse.getRequest();
      if (request.hasStartOperation()) {
        return request.getStartOperation().getOperation();
      } else if (request.hasCancelOperation()) {
        return request.getCancelOperation().getOperation();
      }
      return "";
    }

    @Override
    public void handle(NexusTask task) {
      PollNexusTaskQueueResponseOrBuilder pollResponse = task.getResponse();
      // Extract service and operation from the request and set them as MDC and metrics
      // scope tags. If the request does not have a service or operation, do not set the tags.
      // If we don't know how to handle the task, we will fail the task further down the line.
      Scope metricsScope = workerMetricsScope;
      String service = getNexusTaskService(pollResponse);
      PrefixedMdc mdc = options.getLoggerMdc();

      if (!service.isEmpty()) {
        mdc.put(LoggerTag.NEXUS_SERVICE, service);
        metricsScope = metricsScope.tagged(ImmutableMap.of(MetricsTag.NEXUS_SERVICE, service));
      }
      String operation = getNexusTaskOperation(pollResponse);
      if (!operation.isEmpty()) {
        mdc.put(LoggerTag.NEXUS_OPERATION, operation);
        metricsScope = metricsScope.tagged(ImmutableMap.of(MetricsTag.NEXUS_OPERATION, operation));
      }
      // Must happen before payload retrieval so the slot is accounted for while storage runs.
      slotSupplier.markSlotUsed(
          new NexusSlotInfo(
              service, operation, taskQueue, options.getIdentity(), options.getBuildId()),
          task.getPermit());

      boolean taskFailed = false;
      try {
        try {
          task = retrieveInboundPayloads(task);
        } catch (Throwable e) {
          if (isShutdownCancellation(e)) {
            log.trace("Abandoned a nexus task while the worker was shutting down", e);
            return;
          }
          taskFailed = true;
          SystemPayloadException invalidEnvelope = findSystemPayloadException(e);
          if (invalidEnvelope != null) {
            sendInvalidSystemPayloadFailure(
                pollResponse.getTaskToken(),
                supportsTemporalFailure(pollResponse),
                metricsScope,
                invalidEnvelope,
                NexusSerializationContexts.forRequest(pollResponse.getRequest()));
            return;
          }
          recordInternalHandlerError(metricsScope);
          if (e instanceof ReferenceCodecException) {
            sendReferenceCodecFailure(
                pollResponse.getTaskToken(),
                supportsTemporalFailure(pollResponse),
                metricsScope,
                (ReferenceCodecException) e,
                NexusSerializationContexts.forRequest(pollResponse.getRequest()));
          } else {
            sendStorageFailure(
                pollResponse.getTaskToken(),
                supportsTemporalFailure(pollResponse),
                metricsScope,
                e);
          }
          return;
        }

        taskFailed = handleNexusTask(task, metricsScope);
      } catch (Throwable e) {
        if (isShutdownCancellation(e)) {
          log.trace("Abandoned a nexus task while the worker was shutting down", e);
          return;
        }
        taskFailed = true;
        throw e;
      } finally {
        taskCounter.recordProcessed();
        if (taskFailed) {
          taskCounter.recordFailed();
        }
        task.getCompletionCallback().apply();
        mdc.remove(LoggerTag.NEXUS_SERVICE);
        mdc.remove(LoggerTag.NEXUS_OPERATION);
      }
    }

    @Override
    public Throwable wrapFailure(NexusTask task, Throwable failure) {
      PollNexusTaskQueueResponseOrBuilder response = task.getResponse();
      return new RuntimeException(
          "Failure processing nexus response: " + response.getRequest().toString(), failure);
    }

    @SuppressWarnings("deprecation") // Uses hasOperationError()/getOperationError() for compat
    private boolean handleNexusTask(NexusTask task, Scope metricsScope) {
      PollNexusTaskQueueResponseOrBuilder pollResponse = task.getResponse();
      ByteString taskToken = pollResponse.getTaskToken();

      NexusTaskHandler.Result result;
      boolean failed = false;

      Stopwatch sw = metricsScope.timer(MetricsType.NEXUS_EXEC_LATENCY).start();
      try {
        result = handler.handle(task, metricsScope);
        if (result.getHandlerException() != null) {
          failed = true;
          metricsScope
              .tagged(
                  Collections.singletonMap(
                      TASK_FAILURE_TYPE,
                      "handler_error_" + result.getHandlerException().getErrorType()))
              .counter(MetricsType.NEXUS_EXEC_FAILED_COUNTER)
              .inc(1);
        } else if (result.getResponse().hasStartOperation()
            && result.getResponse().getStartOperation().hasOperationError()) {
          failed = true;
          String operationState =
              result.getResponse().getStartOperation().getOperationError().getOperationState();
          metricsScope
              .tagged(Collections.singletonMap(TASK_FAILURE_TYPE, "operation_" + operationState))
              .counter(MetricsType.NEXUS_EXEC_FAILED_COUNTER)
              .inc(1);
        } else if (result.getResponse().hasStartOperation()
            && result.getResponse().getStartOperation().hasFailure()) {
          failed = true;
          Failure f = result.getResponse().getStartOperation().getFailure();
          String taskFailureValue;
          if (f.hasApplicationFailureInfo()) {
            taskFailureValue = MetricsTag.TASK_FAILURE_VALUE_OPERATION_FAILED;
          } else {
            taskFailureValue = MetricsTag.TASK_FAILURE_VALUE_OPERATION_CANCELED;
          }
          metricsScope
              .tagged(Collections.singletonMap(TASK_FAILURE_TYPE, taskFailureValue))
              .counter(MetricsType.NEXUS_EXEC_FAILED_COUNTER)
              .inc(1);
        }
      } catch (TimeoutException e) {
        log.warn("Nexus task timed out while processing", e);
        metricsScope
            .tagged(
                Collections.singletonMap(TASK_FAILURE_TYPE, MetricsTag.TASK_FAILURE_VALUE_TIMEOUT))
            .counter(MetricsType.NEXUS_EXEC_FAILED_COUNTER)
            .inc(1);
        return true;
      } catch (Throwable e) {
        metricsScope
            .tagged(
                Collections.singletonMap(
                    TASK_FAILURE_TYPE, MetricsTag.TASK_FAILURE_VALUE_INTERNAL_SDK_ERROR))
            .counter(MetricsType.NEXUS_EXEC_FAILED_COUNTER)
            .inc(1);
        // handler.handle if expected to never throw an exception and return result
        // that can be used for a workflow callback if this method throws, it's a bug.
        log.error("[BUG] Code that expected to never throw an exception threw an exception", e);
        throw e;
      } finally {
        sw.stop();
      }

      try {
        sendReply(taskToken, supportsTemporalFailure(pollResponse), result, metricsScope, true);
      } catch (ReferenceCodecException e) {
        if (!failed) {
          recordInternalHandlerError(metricsScope);
        }
        sendReferenceCodecFailure(
            taskToken,
            supportsTemporalFailure(pollResponse),
            metricsScope,
            e,
            result.getSerializationContext());
        return true;
      } catch (ExternalStorageException e) {
        if (!failed) {
          recordInternalHandlerError(metricsScope);
        }
        sendStorageFailure(
            taskToken, supportsTemporalFailure(pollResponse), metricsScope, e.getCause());
        return true;
      } catch (CancellationException e) {
        // Absorbed by handle() when this worker is shutting down.
        throw e;
      } catch (StatusRuntimeException e) {
        // No Nexus reply field has an error limit today (see PayloadLimitValidatorGenerator), so
        // this never runs yet. It is here so that a field classified later fails the task cleanly
        // instead of surfacing as a reporting failure.
        Optional<PayloadLimitViolationException> violationException =
            PayloadLimitViolationException.find(e);
        if (!violationException.isPresent()) {
          logExceptionDuringResultReporting(e, result);
          throw e;
        }
        // The validator already logged the violation.
        if (!failed) {
          MetricsUtils.countPayloadsTooLargeFailure(
              metricsScope, MetricsType.NEXUS_EXEC_FAILED_COUNTER);
        }
        sendPayloadsTooLargeFailure(
            taskToken,
            supportsTemporalFailure(pollResponse),
            metricsScope,
            violationException.get().getViolation());
        return true;
      } catch (Exception e) {
        logExceptionDuringResultReporting(e, result);
        throw e;
      }

      Duration e2eDuration =
          ProtobufTimeUtils.toM3DurationSinceNow(pollResponse.getRequest().getScheduledTime());
      metricsScope.timer(MetricsType.NEXUS_TASK_E2E_LATENCY).record(e2eDuration);
      return failed;
    }

    private void logExceptionDuringResultReporting(Exception e, NexusTaskHandler.Result result) {
      String taskQueueContext = workerCommandsTaskQueue ? " TaskQueue=" + taskQueue : "";
      if (log.isDebugEnabled()) {
        log.debug(
            "Failure during reporting of nexus task result to the server.{} TaskResult={}",
            taskQueueContext,
            result,
            e);
      } else {
        log.warn(
            "Failure during reporting of nexus task result to the server.{}", taskQueueContext, e);
      }
    }

    @SuppressWarnings("deprecation") // Uses deprecated setOperationError
    private Response getResponseForOldServer(Response response) {
      Response.Builder b = response.toBuilder();
      Failure failure = response.getStartOperation().getFailure();
      String operationState;
      if (failure.hasApplicationFailureInfo()) {
        operationState = OperationState.FAILED.toString().toLowerCase();
      } else if (failure.hasCanceledFailureInfo()) {
        operationState = OperationState.CANCELED.toString().toLowerCase();
      } else {
        throw new IllegalArgumentException(
            "[BUG] Failure must have either ApplicationFailureInfo or CanceledFailureInfo");
      }
      return b.setStartOperation(
              response.getStartOperation().toBuilder()
                  .setOperationError(
                      UnsuccessfulOperationError.newBuilder()
                          .setOperationState(operationState)
                          .setFailure(NexusUtil.temporalFailureToNexusFailure(failure.getCause()))))
          .build();
    }

    @SuppressWarnings("deprecation") // Uses setError() for backward compat with old servers
    private void sendReply(
        ByteString taskToken,
        boolean supportTemporalFailure,
        NexusTaskHandler.Result response,
        Scope metricsScope,
        boolean useExternalStorage) {
      Scope replyMetricsScope = workerCommandsTaskQueue ? rpcMetricsScope : metricsScope;
      WorkflowServiceGrpc.WorkflowServiceBlockingStub replyStub =
          service
              .blockingStub()
              .withOption(METRICS_TAGS_CALL_OPTIONS_KEY, replyMetricsScope)
              .withOption(WORKER_COMMANDS_CALL_OPTIONS_KEY, workerCommandsTaskQueue);
      Response taskResponse = response.getResponse();
      if (taskResponse != null) {
        // For old servers that do not support TemporalFailure in Failure proto,
        // we need to convert the Failure to a UnsuccessfulOperationError
        if (!supportTemporalFailure && taskResponse.getStartOperation().hasFailure()) {
          taskResponse = getResponseForOldServer(taskResponse);
        }
        RespondNexusTaskCompletedRequest.Builder requestBuilder =
            RespondNexusTaskCompletedRequest.newBuilder()
                .setTaskToken(taskToken)
                .setIdentity(options.getIdentity())
                .setNamespace(namespace)
                .setResponse(taskResponse);
        if (useExternalStorage) {
          storeOutbound(requestBuilder, response.getSerializationContext());
        }
        RespondNexusTaskCompletedRequest request = requestBuilder.build();

        grpcRetryer.retry(
            () ->
                replyStub
                    .withOption(
                        PayloadErrorLimits.CALL_OPTIONS_KEY,
                        options.payloadErrorLimits(namespaceCapabilities))
                    .respondNexusTaskCompleted(request),
            replyGrpcRetryerOptions);
      } else {
        HandlerException handlerException = response.getHandlerException();
        if (handlerException != null) {
          RespondNexusTaskFailedRequest.Builder request =
              RespondNexusTaskFailedRequest.newBuilder()
                  .setTaskToken(taskToken)
                  .setIdentity(options.getIdentity())
                  .setNamespace(namespace);
          // The caller decodes this failure with the operation's context, so it has to be encoded
          // with the same one. The context rides on the result because it is no longer in scope by
          // the time the reply is built.
          NexusSerializationContext serializationContext = response.getSerializationContext();
          DataConverter dataConverterWithContext =
              serializationContext != null
                  ? dataConverter.withContext(serializationContext)
                  : dataConverter;
          if (supportTemporalFailure) {
            request.setFailure(dataConverterWithContext.exceptionToFailure(handlerException));
          } else {
            request.setError(
                NexusUtil.handlerErrorToNexusError(handlerException, dataConverterWithContext));
          }
          if (useExternalStorage) {
            storeOutbound(request, serializationContext);
          }
          RespondNexusTaskFailedRequest failedRequest = request.build();
          grpcRetryer.retry(
              () ->
                  replyStub
                      .withOption(
                          PayloadErrorLimits.CALL_OPTIONS_KEY,
                          options.payloadErrorLimits(namespaceCapabilities))
                      .respondNexusTaskFailed(failedRequest),
              replyGrpcRetryerOptions);
        } else {
          throw new IllegalArgumentException("[BUG] Either response or failure must be set");
        }
      }
    }

    private boolean supportsTemporalFailure(PollNexusTaskQueueResponseOrBuilder pollResponse) {
      return !forceOldFailureFormat
          && pollResponse.getRequest().getCapabilities().getTemporalFailureResponses();
    }

    private void recordInternalHandlerError(Scope metricsScope) {
      metricsScope
          .tagged(
              Collections.singletonMap(
                  TASK_FAILURE_TYPE, MetricsTag.TASK_FAILURE_VALUE_HANDLER_ERROR_INTERNAL))
          .counter(MetricsType.NEXUS_EXEC_FAILED_COUNTER)
          .inc(1);
    }

    /**
     * Reports a storage failure to the server as an internal handler error. This is the only
     * recovery attempt and it bypasses external storage.
     */
    private void sendStorageFailure(
        ByteString taskToken, boolean supportTemporalFailure, Scope metricsScope, Throwable e) {
      String message =
          e instanceof ExternalStorageNotConfiguredException
              ? "Nexus task has externally stored payloads but this worker has no external storage"
                  + " configured"
              : "External storage failed for a nexus task";
      log.warn(message, e);
      sendReply(
          taskToken,
          supportTemporalFailure,
          new NexusTaskHandler.Result(
              new HandlerException(HandlerException.ErrorType.INTERNAL, message, e)),
          metricsScope,
          false);
    }

    /**
     * Reports an input that has the system Nexus marker but is not a valid system Nexus envelope.
     * The handler does not run. The reply bypasses external storage.
     */
    private void sendInvalidSystemPayloadFailure(
        ByteString taskToken,
        boolean supportTemporalFailure,
        Scope metricsScope,
        SystemPayloadException e,
        @Nullable NexusSerializationContext serializationContext) {
      log.warn("Invalid system Nexus operation input", e);
      HandlerException handlerException = systemPayloadToHandlerException(e);
      metricsScope
          .tagged(
              Collections.singletonMap(
                  TASK_FAILURE_TYPE, "handler_error_" + handlerException.getErrorType()))
          .counter(MetricsType.NEXUS_EXEC_FAILED_COUNTER)
          .inc(1);
      sendReply(
          taskToken,
          supportTemporalFailure,
          new NexusTaskHandler.Result(handlerException, serializationContext),
          metricsScope,
          false);
    }

    /**
     * Reports a payload codec that failed on an external storage reference as the handler reports a
     * codec that fails on any other payload. It bypasses external storage.
     */
    private void sendReferenceCodecFailure(
        ByteString taskToken,
        boolean supportTemporalFailure,
        Scope metricsScope,
        ReferenceCodecException e,
        @Nullable NexusSerializationContext serializationContext) {
      log.warn("The payload codec failed on an external storage reference of a nexus task", e);
      sendReply(
          taskToken,
          supportTemporalFailure,
          new NexusTaskHandler.Result(
              new HandlerException(
                  HandlerException.ErrorType.INTERNAL, "internal handler error", e.getCause()),
              serializationContext),
          metricsScope,
          false);
    }

    /**
     * Reports a completion over the payload error limits as a retryable internal handler error. The
     * failure carries no payloads, so it bypasses external storage.
     */
    private void sendPayloadsTooLargeFailure(
        ByteString taskToken,
        boolean supportTemporalFailure,
        Scope metricsScope,
        PayloadLimitViolation violation) {
      sendReply(
          taskToken,
          supportTemporalFailure,
          new NexusTaskHandler.Result(
              new HandlerException(
                  HandlerException.ErrorType.INTERNAL,
                  violation.getMessage(),
                  FailureUtils.newPayloadsTooLargeFailure(violation),
                  HandlerException.RetryBehavior.RETRYABLE)),
          metricsScope,
          false);
    }

    /**
     * True when {@code e} is external storage aborting because this worker is shutting down. A
     * storage driver that genuinely breaks at the same moment is a different thing and must still
     * be reported to the server.
     */
    private boolean isShutdownCancellation(Throwable e) {
      return e instanceof CancellationException
          && storageCancellation.token().isCancellationRequested();
    }

    private NexusTask retrieveInboundPayloads(NexusTask task) {
      ExternalStorageRunner externalStorageRunner = options.getExternalStorageRunner();
      PollNexusTaskQueueResponseOrBuilder response = task.getResponse();
      PollNexusTaskQueueResponse built =
          response instanceof PollNexusTaskQueueResponse
              ? (PollNexusTaskQueueResponse) response
              : ((PollNexusTaskQueueResponse.Builder) response).build();
      if (externalStorageRunner == null) {
        ExternalStorageRunner.throwIfContainsReference(built);
        return task;
      }
      return new NexusTask(
          ExternalStorageOperations.retrieve(
              externalStorageRunner,
              built,
              // The context the handler scopes its converter to once it runs.
              codec(NexusSerializationContexts.forRequest(built.getRequest())),
              storageCancellation.token()),
          task.getPermit(),
          task.getCompletionCallback());
    }

    /** The codec for the references of a task in {@code context}. */
    private @Nullable PayloadCodec codec(@Nullable NexusSerializationContext context) {
      PayloadCodec codec = HeaderUtils.resolveHeaderCodec(dataConverter);
      return ReferenceCodecException.thrownBy(
          context != null ? HeaderUtils.withContext(codec, context) : codec);
    }

    private void storeOutbound(
        Message.Builder builder, @Nullable NexusSerializationContext serializationContext) {
      ExternalStorageRunner externalStorageRunner = options.getExternalStorageRunner();
      if (externalStorageRunner == null) {
        return;
      }
      try {
        ExternalStorageOperations.store(
            externalStorageRunner,
            builder,
            serializationContext != null ? NexusStorageTargets.of(serializationContext) : null,
            null,
            codec(serializationContext),
            storageCancellation.token());
      } catch (ReferenceCodecException e) {
        throw e;
      } catch (CancellationException e) {
        // A shutdown cancellation is not a task failure. Let it reach handle(), which abandons the
        // task rather than telling the server the handler failed.
        throw e;
      } catch (Exception e) {
        throw new ExternalStorageException("External storage store failed", e);
      }
    }
  }
}
