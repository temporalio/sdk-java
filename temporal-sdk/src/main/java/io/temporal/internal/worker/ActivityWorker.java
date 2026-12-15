package io.temporal.internal.worker;

import static io.temporal.serviceclient.MetricsTag.METRICS_TAGS_CALL_OPTIONS_KEY;

import com.google.common.base.Strings;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import com.uber.m3.tally.Scope;
import com.uber.m3.tally.Stopwatch;
import com.uber.m3.util.Duration;
import com.uber.m3.util.ImmutableMap;
import io.temporal.activity.ActivityInfo;
import io.temporal.api.command.v1.ScheduleActivityTaskCommandAttributesOrBuilder;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.ActivityTaskFailedCause;
import io.temporal.api.workflowservice.v1.*;
import io.temporal.client.ActivityWorkerShutdownException;
import io.temporal.failure.ApplicationFailure;
import io.temporal.internal.activity.ActivityPollResponseToInfo;
import io.temporal.internal.activity.ActivitySerializationContexts;
import io.temporal.internal.activity.ActivityTaskHandlerImpl;
import io.temporal.internal.common.FailureUtils;
import io.temporal.internal.common.HeaderUtils;
import io.temporal.internal.common.MetricsUtils;
import io.temporal.internal.common.ProtobufTimeUtils;
import io.temporal.internal.concurrent.structured.CancelSource;
import io.temporal.internal.logging.LoggerTag;
import io.temporal.internal.logging.PrefixedMdc;
import io.temporal.internal.nexus.PropagatedNexusSerializationContext;
import io.temporal.internal.payload.limits.PayloadErrorLimits;
import io.temporal.internal.payload.limits.PayloadLimitViolation;
import io.temporal.internal.payload.limits.PayloadLimitViolationException;
import io.temporal.internal.payload.storage.ActivityStorageTargets;
import io.temporal.internal.payload.storage.ExternalStorageException;
import io.temporal.internal.payload.storage.ExternalStorageOperations;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.payload.storage.NexusStorageTargets;
import io.temporal.internal.payload.storage.ReferenceCodecException;
import io.temporal.internal.retryer.GrpcRetryer;
import io.temporal.internal.worker.ActivityTaskHandler.Result;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.context.SerializationContext;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.rpcretry.DefaultStubServiceOperationRpcRetryOptions;
import io.temporal.worker.MetricsType;
import io.temporal.worker.WorkerMetricsTag;
import io.temporal.worker.tuning.*;
import io.temporal.worker.tuning.PollerBehaviorAutoscaling;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class ActivityWorker implements SuspendableWorker {
  private static final Logger log = LoggerFactory.getLogger(ActivityWorker.class);

  private SuspendableWorker poller = new NoopWorker();
  private PollTaskExecutor<ActivityTask> pollTaskExecutor;

  private final ActivityTaskHandler handler;
  private final WorkflowServiceStubs service;
  private final String namespace;
  private final String taskQueue;
  private final SingleWorkerOptions options;
  private final double taskQueueActivitiesPerSecond;
  private PollerOptions pollerOptions;
  private final Scope workerMetricsScope;
  private final GrpcRetryer grpcRetryer;
  private final GrpcRetryer.GrpcRetryerOptions replyGrpcRetryerOptions;
  private final TrackingSlotSupplier<ActivitySlotInfo> slotSupplier;
  private final TaskCounter taskCounter = new TaskCounter();
  private final PollerTracker pollerTracker;
  private final NamespaceCapabilities namespaceCapabilities;

  final CancelSource<CancellationException> storageCancellation =
      new CancelSource<>(() -> new CancellationException("Worker shutdown"));

  public ActivityWorker(
      @Nonnull WorkflowServiceStubs service,
      @Nonnull String namespace,
      @Nonnull String taskQueue,
      double taskQueueActivitiesPerSecond,
      @Nonnull SingleWorkerOptions options,
      @Nonnull ActivityTaskHandler handler,
      @Nonnull SlotSupplier<ActivitySlotInfo> slotSupplier,
      @Nonnull NamespaceCapabilities namespaceCapabilities) {
    this.service = Objects.requireNonNull(service);
    this.namespace = Objects.requireNonNull(namespace);
    this.taskQueue = Objects.requireNonNull(taskQueue);
    this.handler = Objects.requireNonNull(handler);
    this.taskQueueActivitiesPerSecond = taskQueueActivitiesPerSecond;
    this.options = Objects.requireNonNull(options);
    this.pollerOptions = getPollerOptions(options);
    this.workerMetricsScope =
        MetricsTag.tagged(options.getMetricsScope(), WorkerMetricsTag.WorkerType.ACTIVITY_WORKER);
    this.grpcRetryer = new GrpcRetryer(service.getServerCapabilities());
    this.replyGrpcRetryerOptions =
        new GrpcRetryer.GrpcRetryerOptions(
            DefaultStubServiceOperationRpcRetryOptions.INSTANCE, null);

    this.slotSupplier = new TrackingSlotSupplier<>(slotSupplier, this.workerMetricsScope);
    this.pollerTracker = new PollerTracker();
    this.namespaceCapabilities = namespaceCapabilities;
  }

  @Override
  public boolean start() {
    if (handler.isAnyTypeSupported()) {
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
                new AsyncActivityPollTask(
                    service,
                    namespace,
                    taskQueue,
                    options.getIdentity(),
                    options.getWorkerInstanceKey(),
                    options.getWorkerVersioningOptions(),
                    taskQueueActivitiesPerSecond,
                    this.slotSupplier,
                    workerMetricsScope,
                    service.getServerCapabilities(),
                    pollerTracker,
                    workerControlTaskQueue()),
                this.pollTaskExecutor,
                pollerOptions,
                namespaceCapabilities,
                workerMetricsScope);

      } else {
        poller =
            new MultiThreadedPoller<>(
                options.getIdentity(),
                new ActivityPollTask(
                    service,
                    namespace,
                    taskQueue,
                    options.getIdentity(),
                    options.getWorkerInstanceKey(),
                    options.getWorkerVersioningOptions(),
                    taskQueueActivitiesPerSecond,
                    this.slotSupplier,
                    workerMetricsScope,
                    service.getServerCapabilities(),
                    pollerTracker,
                    pollerOptions.getFixedPollerCount(),
                    workerControlTaskQueue()),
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

  private String workerControlTaskQueue() {
    return namespaceCapabilities.isWorkerCommands() ? options.getWorkerControlTaskQueue() : null;
  }

  @Override
  public CompletableFuture<Void> shutdown(ShutdownManager shutdownManager, boolean interruptTasks) {
    if (interruptTasks) {
      storageCancellation.cancel();
    }
    String supplierName = this + "#executorSlots";
    return poller
        .shutdown(shutdownManager, interruptTasks)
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
    // relies on the fact that the pollTaskExecutor is the last one to be shutdown, no need to
    // wait separately for intermediate steps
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

  public EagerActivityDispatcher getEagerActivityDispatcher() {
    return new EagerActivityDispatcherImpl();
  }

  private PollerOptions getPollerOptions(SingleWorkerOptions options) {
    PollerOptions pollerOptions = options.getPollerOptions();
    if (pollerOptions.getPollThreadNamePrefix() == null) {
      pollerOptions =
          PollerOptions.newBuilder(pollerOptions)
              .setPollThreadNamePrefix(
                  WorkerThreadsNameHelper.getActivityPollerThreadPrefix(namespace, taskQueue))
              .build();
    }
    return pollerOptions;
  }

  public TrackingSlotSupplier<ActivitySlotInfo> getSlotSupplier() {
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
        "ActivityWorker{identity=%s, namespace=%s, taskQueue=%s}",
        options.getIdentity(), namespace, taskQueue);
  }

  static StorageDriverTargetInfo storageTargetForActivityTask(
      String namespace, PollActivityTaskQueueResponseOrBuilder pollResponse) {
    WorkflowExecution execution = pollResponse.getWorkflowExecution();
    return ActivityStorageTargets.newBuilder(namespace)
        .setActivity(
            pollResponse.getActivityId(),
            Strings.emptyToNull(pollResponse.getActivityRunId()),
            pollResponse.getActivityType().getName())
        .setWorkflow(
            Strings.emptyToNull(execution.getWorkflowId()),
            Strings.emptyToNull(execution.getRunId()),
            pollResponse.getWorkflowType().getName())
        .build();
  }

  // A standalone activity started from a Nexus operation handler returns its result and failure to
  // the Nexus caller. Its heartbeat details never reach the caller: they go back to the activity's
  // own next attempt.
  static StorageDriverTargetInfo completionStorageTargetForActivityTask(
      String namespace, PollActivityTaskQueueResponseOrBuilder pollResponse) {
    if (pollResponse.hasPropagatedNexusSerializationContext()) {
      return NexusStorageTargets.of(
          PropagatedNexusSerializationContext.fromProto(
              pollResponse.getPropagatedNexusSerializationContext()));
    }
    return storageTargetForActivityTask(namespace, pollResponse);
  }

  private class TaskHandlerImpl implements PollTaskExecutor.TaskHandler<ActivityTask> {

    final ActivityTaskHandler handler;

    private TaskHandlerImpl(ActivityTaskHandler handler) {
      this.handler = handler;
    }

    @Override
    public void handle(ActivityTask task) throws Exception {
      PollActivityTaskQueueResponseOrBuilder pollResponse = task.getResponse();

      slotSupplier.markSlotUsed(
          new ActivitySlotInfo(
              ActivityPollResponseToInfo.toActivityInfoImpl(
                  pollResponse, namespace, taskQueue, false),
              options.getIdentity(),
              options.getBuildId()),
          task.getPermit());

      Scope metricsScope =
          workerMetricsScope.tagged(
              ImmutableMap.of(
                  MetricsTag.ACTIVITY_TYPE,
                  pollResponse.getActivityType().getName(),
                  MetricsTag.WORKFLOW_TYPE,
                  pollResponse.getWorkflowType().getName()));

      PrefixedMdc mdc = options.getLoggerMdc();
      mdc.put(LoggerTag.ACTIVITY_ID, pollResponse.getActivityId());
      mdc.put(LoggerTag.ACTIVITY_TYPE, pollResponse.getActivityType().getName());
      mdc.put(LoggerTag.WORKFLOW_ID, pollResponse.getWorkflowExecution().getWorkflowId());
      mdc.put(LoggerTag.WORKFLOW_TYPE, pollResponse.getWorkflowType().getName());
      mdc.put(LoggerTag.RUN_ID, pollResponse.getWorkflowExecution().getRunId());
      mdc.put(LoggerTag.ATTEMPT, Integer.toString(pollResponse.getAttempt()));

      ActivityTaskHandler.Result result = null;
      boolean taskFailed = false;
      try {
        // Schedule to start latency does not depend on the activity type, so it is reported with
        // the worker scope.
        workerMetricsScope
            .timer(MetricsType.ACTIVITY_SCHEDULE_TO_START_LATENCY)
            .record(
                ProtobufTimeUtils.toM3DurationSinceNow(
                    pollResponse.getCurrentAttemptScheduledTime()));
        result = handleActivity(task, metricsScope);
        if (result.getTaskFailed() != null
            && !io.temporal.internal.common.FailureUtils.isBenignApplicationFailure(
                result.getTaskFailed().getFailure())) {
          taskFailed = true;
        }
      } catch (Exception e) {
        taskFailed = true;
        throw e;
      } finally {
        taskCounter.recordProcessed();
        if (taskFailed) {
          taskCounter.recordFailed();
        }
        mdc.remove(LoggerTag.ACTIVITY_ID);
        mdc.remove(LoggerTag.ACTIVITY_TYPE);
        mdc.remove(LoggerTag.WORKFLOW_ID);
        mdc.remove(LoggerTag.WORKFLOW_TYPE);
        mdc.remove(LoggerTag.RUN_ID);
        mdc.remove(LoggerTag.ATTEMPT);
        if (
        // handleActivity throw an exception (not a normal scenario)
        result == null
            // completed synchronously or manual completion hasn't been requested
            || !result.isManualCompletion()) {
          task.getCompletionCallback().apply();
        }
      }

      if (result.getTaskFailed() != null && result.getTaskFailed().getFailure() instanceof Error) {
        // don't just swallow Errors, we need to propagate it to the top
        throw (Error) result.getTaskFailed().getFailure();
      }
    }

    private ActivityTaskHandler.Result handleActivity(ActivityTask task, Scope metricsScope) {
      ByteString taskToken = task.getResponse().getTaskToken();
      try {
        task = retrieveInboundPayloads(task);
      } catch (Exception e) {
        if (isShutdownCancellation(e)) {
          return reportWorkerShutdown(task.getResponse(), metricsScope, e);
        }
        if (e instanceof ReferenceCodecException) {
          return sendReferenceCodecFailure(
              task.getResponse(), metricsScope, (ReferenceCodecException) e);
        }
        RespondActivityTaskFailedRequest sent =
            sendStorageFailure(
                task.getResponse(),
                metricsScope,
                e instanceof ExternalStorageException
                    ? (ExternalStorageException) e
                    : new ExternalStorageException("External storage retrieve failed", e));
        return new ActivityTaskHandler.Result(
            task.getResponse().getActivityId(),
            null,
            new ActivityTaskHandler.Result.TaskFailedResult(sent, e),
            null,
            false);
      }
      PollActivityTaskQueueResponseOrBuilder pollResponse = task.getResponse();
      ActivityTaskHandler.Result result;

      Stopwatch sw = metricsScope.timer(MetricsType.ACTIVITY_EXEC_LATENCY).start();
      try {
        result = handler.handle(task, metricsScope, false);
      } catch (Throwable ex) {
        // handler.handle if expected to never throw an exception and return result
        // that can be used for a workflow callback if this method throws, it's a bug.
        log.error("[BUG] Code that expected to never throw an exception threw an exception", ex);
        throw ex;
      } finally {
        sw.stop();
      }

      try {
        sendReply(taskToken, result, metricsScope, pollResponse);
      } catch (ExternalStorageException e) {
        sendStorageFailure(pollResponse, metricsScope, e);
        return result;
      } catch (StoreCancelledByShutdown e) {
        return reportWorkerShutdown(pollResponse, metricsScope, e.getCause());
      } catch (ReferenceCodecException e) {
        return sendReferenceCodecFailure(pollResponse, metricsScope, e);
      } catch (Exception e) {
        Optional<PayloadLimitViolationException> violationException =
            PayloadLimitViolationException.find(e);
        if (violationException.isPresent()) {
          sendPayloadsTooLargeFailure(
              pollResponse, metricsScope, violationException.get().getViolation());
          return result;
        }
        logExceptionDuringResultReporting(e, pollResponse, result);
        // TODO this class doesn't report activity success and failure metrics now, instead it's
        //  located inside an activity handler. We should lift it up to this level,
        //  so we can increment a failure counter instead of success if send result failed.
        //  This will also align the behavior of ActivityWorker with WorkflowWorker.
        throw e;
      }

      if (result.getTaskCompleted() != null) {
        Duration e2eDuration =
            ProtobufTimeUtils.toM3DurationSinceNow(pollResponse.getScheduledTime());
        metricsScope.timer(MetricsType.ACTIVITY_SUCCEED_E2E_LATENCY).record(e2eDuration);
      }

      return result;
    }

    @Override
    public Throwable wrapFailure(ActivityTask t, Throwable failure) {
      PollActivityTaskQueueResponseOrBuilder response = t.getResponse();
      WorkflowExecution execution = response.getWorkflowExecution();
      return new RuntimeException(
          "Failure processing activity response. WorkflowId="
              + execution.getWorkflowId()
              + ", RunId="
              + execution.getRunId()
              + ", ActivityType="
              + response.getActivityType().getName()
              + ", ActivityId="
              + response.getActivityId(),
          failure);
    }

    // TODO: Suppress warning until the SDK supports deployment
    @SuppressWarnings("deprecation")
    private void sendReply(
        ByteString taskToken,
        ActivityTaskHandler.Result response,
        Scope metricsScope,
        PollActivityTaskQueueResponseOrBuilder pollResponse) {
      RespondActivityTaskCompletedRequest taskCompleted = response.getTaskCompleted();
      if (taskCompleted != null) {
        RespondActivityTaskCompletedRequest.Builder completedBuilder =
            taskCompleted.toBuilder()
                .setTaskToken(taskToken)
                .setIdentity(options.getIdentity())
                .setNamespace(namespace)
                .setWorkerVersion(options.workerVersionStamp());
        if (pollResponse.hasPropagatedNexusSerializationContext()) {
          completedBuilder.setPropagatedNexusSerializationContext(
              pollResponse.getPropagatedNexusSerializationContext());
        }
        storeOutboundPayloads(completedBuilder, pollResponse);
        RespondActivityTaskCompletedRequest request = completedBuilder.build();

        grpcRetryer.retry(
            () ->
                service
                    .blockingStub()
                    .withOption(METRICS_TAGS_CALL_OPTIONS_KEY, metricsScope)
                    .withOption(
                        PayloadErrorLimits.CALL_OPTIONS_KEY,
                        options.payloadErrorLimits(namespaceCapabilities))
                    .respondActivityTaskCompleted(request),
            replyGrpcRetryerOptions);
      } else {
        Result.TaskFailedResult taskFailed = response.getTaskFailed();
        if (taskFailed != null) {
          RespondActivityTaskFailedRequest.Builder failedBuilder =
              taskFailed.getTaskFailedRequest().toBuilder()
                  .setTaskToken(taskToken)
                  .setIdentity(options.getIdentity())
                  .setNamespace(namespace)
                  .setWorkerVersion(options.workerVersionStamp());
          if (pollResponse.hasPropagatedNexusSerializationContext()) {
            failedBuilder.setPropagatedNexusSerializationContext(
                pollResponse.getPropagatedNexusSerializationContext());
          }
          storeOutboundPayloads(failedBuilder, pollResponse);
          RespondActivityTaskFailedRequest request = failedBuilder.build();

          grpcRetryer.retry(
              () ->
                  service
                      .blockingStub()
                      .withOption(METRICS_TAGS_CALL_OPTIONS_KEY, metricsScope)
                      .respondActivityTaskFailed(request),
              replyGrpcRetryerOptions);
        } else {
          RespondActivityTaskCanceledRequest taskCanceled = response.getTaskCanceled();
          if (taskCanceled != null) {
            RespondActivityTaskCanceledRequest.Builder canceledBuilder =
                taskCanceled.toBuilder()
                    .setTaskToken(taskToken)
                    .setIdentity(options.getIdentity())
                    .setNamespace(namespace)
                    .setWorkerVersion(options.workerVersionStamp());
            if (pollResponse.hasPropagatedNexusSerializationContext()) {
              canceledBuilder.setPropagatedNexusSerializationContext(
                  pollResponse.getPropagatedNexusSerializationContext());
            }
            storeOutboundPayloads(canceledBuilder, pollResponse);
            RespondActivityTaskCanceledRequest request = canceledBuilder.build();

            grpcRetryer.retry(
                () ->
                    service
                        .blockingStub()
                        .withOption(METRICS_TAGS_CALL_OPTIONS_KEY, metricsScope)
                        .withOption(
                            PayloadErrorLimits.CALL_OPTIONS_KEY,
                            options.payloadErrorLimits(namespaceCapabilities))
                        .respondActivityTaskCanceled(request),
                replyGrpcRetryerOptions);
          }
        }
      }
      // Manual activity completion
    }

    private ActivityTask retrieveInboundPayloads(ActivityTask task) {
      ExternalStorageRunner externalStorageRunner = options.getExternalStorageRunner();
      PollActivityTaskQueueResponseOrBuilder response = task.getResponse();
      PollActivityTaskQueueResponse built =
          response instanceof PollActivityTaskQueueResponse
              ? (PollActivityTaskQueueResponse) response
              : ((PollActivityTaskQueueResponse.Builder) response).build();
      if (externalStorageRunner == null) {
        ExternalStorageRunner.throwIfContainsReference(built);
        return task;
      }
      ActivityInfo info = activityInfo(built);
      // Heartbeat details were written with the result context and the rest of the task with the
      // activity context. Both are in one message, so the details go first.
      PollActivityTaskQueueResponse.Builder builder = built.toBuilder();
      if (built.hasHeartbeatDetails()) {
        builder.setHeartbeatDetails(
            ExternalStorageOperations.retrieve(
                externalStorageRunner,
                built.getHeartbeatDetails(),
                codec(ActivitySerializationContexts.result(namespace, info)),
                storageCancellation.token()));
      }
      return new ActivityTask(
          ExternalStorageOperations.retrieve(
              externalStorageRunner,
              builder.build(),
              codec(ActivitySerializationContexts.activity(namespace, info)),
              storageCancellation.token()),
          task.getPermit(),
          task.getCompletionCallback());
    }

    private void storeOutboundPayloads(
        Message.Builder builder, PollActivityTaskQueueResponseOrBuilder pollResponse) {
      ExternalStorageRunner externalStorageRunner = options.getExternalStorageRunner();
      if (externalStorageRunner == null) {
        return;
      }
      try {
        ExternalStorageOperations.store(
            externalStorageRunner,
            builder,
            completionStorageTargetForActivityTask(namespace, pollResponse),
            null,
            codec(ActivitySerializationContexts.result(namespace, activityInfo(pollResponse))),
            storageCancellation.token());
      } catch (ReferenceCodecException e) {
        throw e;
      } catch (Throwable e) {
        if (isShutdownCancellation(e)) {
          throw new StoreCancelledByShutdown(e);
        }
        throw new ExternalStorageException("External storage store failed", e);
      }
    }

    /**
     * True when {@code e} is external storage aborting because this worker is shutting down. A
     * storage driver that breaks at the same moment is still reported to the server.
     */
    private boolean isShutdownCancellation(Throwable e) {
      return e instanceof CancellationException
          && storageCancellation.token().isCancellationRequested();
    }

    /**
     * Fails a task that a forced worker shutdown interrupted, as an activity that the shutdown
     * interrupts fails. The failure is retryable, so the server retries the activity now rather
     * than after its timeout.
     */
    private ActivityTaskHandler.Result reportWorkerShutdown(
        PollActivityTaskQueueResponseOrBuilder pollResponse, Scope metricsScope, Throwable e) {
      log.debug("A forced worker shutdown interrupted an activity task", e);
      ActivityInfo info = activityInfo(pollResponse);
      ActivityTaskHandler.Result result =
          mapToActivityFailure(
              pollResponse, metricsScope, new ActivityWorkerShutdownException(info));
      RespondActivityTaskFailedRequest sent = failedRequest(pollResponse, result);
      // The shutdown interrupts this thread, possibly more than once, and an interrupt cancels a
      // blocking call. A future stub's call does not depend on the waiting thread.
      try {
        Uninterruptibles.getUninterruptibly(
            service
                .futureStub()
                .withOption(METRICS_TAGS_CALL_OPTIONS_KEY, metricsScope)
                .respondActivityTaskFailed(sent));
      } catch (ExecutionException reportFailure) {
        log.warn(
            "Could not report an activity task interrupted by worker shutdown; it is retried after"
                + " its timeout",
            reportFailure.getCause());
      }
      return result;
    }

    /**
     * Fails a task whose payload codec failed on an external storage reference, as the handler
     * fails an activity whose codec fails on its result.
     */
    private ActivityTaskHandler.Result sendReferenceCodecFailure(
        PollActivityTaskQueueResponseOrBuilder pollResponse,
        Scope metricsScope,
        ReferenceCodecException e) {
      log.warn("The payload codec failed on an external storage reference of an activity task", e);
      ActivityTaskHandler.Result result =
          mapToActivityFailure(pollResponse, metricsScope, e.getCause());
      RespondActivityTaskFailedRequest request = failedRequest(pollResponse, result);
      grpcRetryer.retry(
          () ->
              service
                  .blockingStub()
                  .withOption(METRICS_TAGS_CALL_OPTIONS_KEY, metricsScope)
                  .respondActivityTaskFailed(request),
          replyGrpcRetryerOptions);
      return result;
    }

    /** Fails the task with {@code failure}, as the handler fails an activity that throws it. */
    private ActivityTaskHandler.Result mapToActivityFailure(
        PollActivityTaskQueueResponseOrBuilder pollResponse,
        Scope metricsScope,
        Throwable failure) {
      return ActivityTaskHandlerImpl.mapToActivityFailure(
          failure,
          pollResponse.getActivityId(),
          null,
          metricsScope,
          false,
          options
              .getDataConverter()
              .withContext(
                  ActivitySerializationContexts.result(namespace, activityInfo(pollResponse))));
    }

    /** The request that reports {@code result}, a failure, for the task of {@code pollResponse}. */
    @SuppressWarnings("deprecation")
    private RespondActivityTaskFailedRequest failedRequest(
        PollActivityTaskQueueResponseOrBuilder pollResponse, ActivityTaskHandler.Result result) {
      RespondActivityTaskFailedRequest.Builder request =
          result.getTaskFailed().getTaskFailedRequest().toBuilder()
              .setTaskToken(pollResponse.getTaskToken())
              .setIdentity(options.getIdentity())
              .setNamespace(namespace)
              .setWorkerVersion(options.workerVersionStamp());
      if (pollResponse.hasPropagatedNexusSerializationContext()) {
        request.setPropagatedNexusSerializationContext(
            pollResponse.getPropagatedNexusSerializationContext());
      }
      return request.build();
    }

    private RespondActivityTaskFailedRequest sendStorageFailure(
        PollActivityTaskQueueResponseOrBuilder pollResponse,
        Scope metricsScope,
        ExternalStorageException e) {
      log.warn("External storage failed for an activity task", e);
      MetricsUtils.countExternalStorageFailure(
          metricsScope, MetricsType.ACTIVITY_EXEC_FAILED_COUNTER);
      return sendFailure(
          pollResponse,
          metricsScope,
          FailureUtils.newExternalStorageFailure(null, e),
          ActivityTaskFailedCause.ACTIVITY_TASK_FAILED_CAUSE_EXTERNAL_STORAGE_FAILURE);
    }

    private void sendPayloadsTooLargeFailure(
        PollActivityTaskQueueResponseOrBuilder pollResponse,
        Scope metricsScope,
        PayloadLimitViolation violation) {
      MetricsUtils.countPayloadsTooLargeFailure(
          metricsScope, MetricsType.ACTIVITY_EXEC_FAILED_COUNTER);
      sendFailure(
          pollResponse,
          metricsScope,
          FailureUtils.newPayloadsTooLargeFailure(violation),
          ActivityTaskFailedCause.ACTIVITY_TASK_FAILED_CAUSE_UNSPECIFIED);
    }

    private RespondActivityTaskFailedRequest sendFailure(
        PollActivityTaskQueueResponseOrBuilder pollResponse,
        Scope metricsScope,
        ApplicationFailure applicationFailure,
        ActivityTaskFailedCause cause) {
      RespondActivityTaskFailedRequest request =
          failureRequest(pollResponse, applicationFailure, cause);
      grpcRetryer.retry(
          () ->
              service
                  .blockingStub()
                  .withOption(METRICS_TAGS_CALL_OPTIONS_KEY, metricsScope)
                  .respondActivityTaskFailed(request),
          replyGrpcRetryerOptions);
      return request;
    }

    @SuppressWarnings("deprecation")
    private RespondActivityTaskFailedRequest failureRequest(
        PollActivityTaskQueueResponseOrBuilder pollResponse,
        ApplicationFailure applicationFailure,
        ActivityTaskFailedCause cause) {
      RespondActivityTaskFailedRequest.Builder request =
          RespondActivityTaskFailedRequest.newBuilder()
              .setTaskToken(pollResponse.getTaskToken())
              .setIdentity(options.getIdentity())
              .setNamespace(namespace)
              .setWorkerVersion(options.workerVersionStamp())
              .setFailure(options.getDataConverter().exceptionToFailure(applicationFailure))
              .setCause(cause);
      if (pollResponse.hasPropagatedNexusSerializationContext()) {
        request.setPropagatedNexusSerializationContext(
            pollResponse.getPropagatedNexusSerializationContext());
      }
      return request.build();
    }

    private ActivityInfo activityInfo(PollActivityTaskQueueResponseOrBuilder pollResponse) {
      return ActivityPollResponseToInfo.toActivityInfoImpl(
          pollResponse, namespace, taskQueue, false);
    }

    /** The codec for the references of a task in {@code context}. */
    @Nullable
    private PayloadCodec codec(SerializationContext context) {
      return ReferenceCodecException.thrownBy(
          HeaderUtils.withContext(
              HeaderUtils.resolveHeaderCodec(options.getDataConverter()), context));
    }

    private void logExceptionDuringResultReporting(
        Exception e,
        PollActivityTaskQueueResponseOrBuilder pollResponse,
        ActivityTaskHandler.Result result) {
      PrefixedMdc mdc = options.getLoggerMdc();
      mdc.put(LoggerTag.ACTIVITY_ID, pollResponse.getActivityId());
      mdc.put(LoggerTag.ACTIVITY_TYPE, pollResponse.getActivityType().getName());
      mdc.put(LoggerTag.WORKFLOW_ID, pollResponse.getWorkflowExecution().getWorkflowId());
      mdc.put(LoggerTag.RUN_ID, pollResponse.getWorkflowExecution().getRunId());

      if (log.isDebugEnabled()) {
        log.debug(
            "Failure during reporting of activity result to the server. ActivityId = {}, ActivityType = {}, WorkflowId={}, WorkflowType={}, RunId={}, ActivityResult={}",
            pollResponse.getActivityId(),
            pollResponse.getActivityType().getName(),
            pollResponse.getWorkflowExecution().getWorkflowId(),
            pollResponse.getWorkflowType().getName(),
            pollResponse.getWorkflowExecution().getRunId(),
            result,
            e);
      } else {
        log.warn(
            "Failure during reporting of activity result to the server. ActivityId = {}, ActivityType = {}, WorkflowId={}, WorkflowType={}, RunId={}",
            pollResponse.getActivityId(),
            pollResponse.getActivityType().getName(),
            pollResponse.getWorkflowExecution().getWorkflowId(),
            pollResponse.getWorkflowType().getName(),
            pollResponse.getWorkflowExecution().getRunId(),
            e);
      }
    }
  }

  private final class EagerActivityDispatcherImpl implements EagerActivityDispatcher {
    @Override
    public Optional<SlotPermit> tryReserveActivitySlot(
        ScheduleActivityTaskCommandAttributesOrBuilder commandAttributes) {
      if (!WorkerLifecycleState.ACTIVE.equals(ActivityWorker.this.getLifecycleState())
          || !Objects.equals(
              commandAttributes.getTaskQueue().getName(), ActivityWorker.this.taskQueue)) {
        return Optional.empty();
      }
      return ActivityWorker.this.slotSupplier.tryReserveSlot(
          new SlotReservationData(
              ActivityWorker.this.taskQueue, options.getIdentity(), options.getBuildId()));
    }

    @Override
    public void releaseActivitySlotReservations(Iterable<SlotPermit> permits) {
      for (SlotPermit permit : permits) {
        ActivityWorker.this.slotSupplier.releaseSlot(SlotReleaseReason.neverUsed(), permit);
      }
    }

    @Override
    public void dispatchActivity(PollActivityTaskQueueResponse activity, SlotPermit permit) {
      ActivityWorker.this.pollTaskExecutor.process(
          new ActivityTask(
              activity,
              permit,
              () ->
                  ActivityWorker.this.slotSupplier.releaseSlot(
                      SlotReleaseReason.taskComplete(), permit)));
    }
  }

  /**
   * A result store that a forced shutdown cancelled. A reply that the shutdown's interrupt cancels
   * is a {@link CancellationException} too, and must still be reported as is.
   */
  private static final class StoreCancelledByShutdown extends RuntimeException {
    StoreCancelledByShutdown(Throwable cancellation) {
      super(cancellation);
    }
  }
}
