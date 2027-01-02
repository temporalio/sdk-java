package io.temporal.internal.sync;

import static io.temporal.client.WorkflowClient.QUERY_TYPE_STACK_TRACE;
import static io.temporal.client.WorkflowClient.QUERY_TYPE_WORKFLOW_METADATA;
import static io.temporal.internal.common.HeaderUtils.intoPayloadMap;
import static io.temporal.internal.common.HeaderUtils.toHeaderGrpc;
import static io.temporal.internal.common.RetryOptionsUtils.toRetryPolicy;
import static io.temporal.internal.common.WorkflowExecutionUtils.makeUserMetaData;
import static io.temporal.internal.sync.WorkflowInternal.DEFAULT_VERSION;

import com.google.common.base.MoreObjects;
import com.google.common.base.Preconditions;
import com.google.common.base.Strings;
import com.uber.m3.tally.Scope;
import io.temporal.activity.ActivityOptions;
import io.temporal.activity.LocalActivityOptions;
import io.temporal.api.command.v1.*;
import io.temporal.api.common.v1.ActivityType;
import io.temporal.api.common.v1.Memo;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.common.v1.SearchAttributes;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.common.v1.WorkflowType;
import io.temporal.api.enums.v1.ParentClosePolicy;
import io.temporal.api.failure.v1.Failure;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.sdk.v1.EventGroupMarker;
import io.temporal.api.sdk.v1.UserMetadata;
import io.temporal.api.sdk.v1.WorkflowDefinition;
import io.temporal.api.sdk.v1.WorkflowInteractionDefinition;
import io.temporal.api.sdk.v1.WorkflowMetadata;
import io.temporal.api.taskqueue.v1.TaskQueue;
import io.temporal.api.workflowservice.v1.PollActivityTaskQueueResponse;
import io.temporal.client.WorkflowException;
import io.temporal.common.RetryOptions;
import io.temporal.common.SearchAttributeUpdate;
import io.temporal.common.VersioningBehavior;
import io.temporal.common.context.ContextPropagator;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.interceptors.Header;
import io.temporal.common.interceptors.WorkflowInboundCallsInterceptor;
import io.temporal.common.interceptors.WorkflowOutboundCallsInterceptor;
import io.temporal.failure.*;
import io.temporal.internal.activity.LocalActivityArguments;
import io.temporal.internal.common.*;
import io.temporal.internal.replay.ChildWorkflowTaskFailedException;
import io.temporal.internal.replay.ReplayWorkflowContext;
import io.temporal.internal.replay.WorkflowContext;
import io.temporal.internal.statemachines.*;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.context.ActivitySerializationContext;
import io.temporal.payload.context.NexusSerializationContext;
import io.temporal.payload.context.SerializationContext;
import io.temporal.payload.context.WorkflowSerializationContext;
import io.temporal.worker.WorkflowImplementationOptions;
import io.temporal.workflow.*;
import io.temporal.workflow.Functions.Func;
import java.lang.reflect.Type;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// TODO separate WorkflowOutboundCallsInterceptor functionality from this class into
// RootWorkflowOutboundInterceptor

/**
 * Root, the most top level WorkflowContext that unites all relevant contexts, handlers, options,
 * states, etc. It's created when SyncWorkflow which represent a context of a workflow type
 * definition on the worker meets ReplayWorkflowContext which contains information from the
 * WorkflowTask
 */
final class SyncWorkflowContext
    extends io.temporal.workflow.SystemNexusWorkflowOutboundInterceptor.Terminal
    implements WorkflowContext, WorkflowOutboundCallsInterceptor {
  private static final Logger log = LoggerFactory.getLogger(SyncWorkflowContext.class);

  private final String namespace;
  private final WorkflowExecution workflowExecution;
  private final SyncWorkflowDefinition workflowDefinition;
  private final WorkflowImplementationOptions workflowImplementationOptions;
  private final DataConverter dataConverter;
  private final @Nullable PayloadCodec headerCodec;
  // to be used in this class, should not be passed down. Pass the original #dataConverter instead
  private final DataConverter dataConverterWithCurrentWorkflowContext;
  private final List<ContextPropagator> contextPropagators;
  private final SignalDispatcher signalDispatcher;
  private final QueryDispatcher queryDispatcher;
  private final UpdateDispatcher updateDispatcher;

  // initialized later when these entities are created
  private ReplayWorkflowContext replayContext;
  private DeterministicRunner runner;

  private WorkflowInboundCallsInterceptor headInboundInterceptor;
  private WorkflowOutboundCallsInterceptor headOutboundInterceptor;

  private ActivityOptions defaultActivityOptions = null;
  private Map<String, ActivityOptions> activityOptionsMap;
  private LocalActivityOptions defaultLocalActivityOptions = null;
  private Map<String, LocalActivityOptions> localActivityOptionsMap;
  private NexusServiceOptions defaultNexusServiceOptions = null;
  private Map<String, NexusServiceOptions> nexusServiceOptionsMap;
  private boolean readOnly = false;
  private final WorkflowThreadLocal<UpdateInfo> currentUpdateInfo = new WorkflowThreadLocal<>();
  @Nullable private String currentDetails;
  // Set when the workflow was started by a Nexus operation handler. Its result and the failure that
  // closes it are returned to the Nexus caller, so they are serialized with the handler's Nexus
  // context instead of the workflow context. Everything else keeps the workflow context.
  @Nullable private DataConverter dataConverterWithPropagatedNexusContext;

  public SyncWorkflowContext(
      @Nonnull String namespace,
      @Nonnull WorkflowExecution workflowExecution,
      @Nullable SyncWorkflowDefinition workflowDefinition,
      SignalDispatcher signalDispatcher,
      QueryDispatcher queryDispatcher,
      UpdateDispatcher updateDispatcher,
      @Nullable WorkflowImplementationOptions workflowImplementationOptions,
      DataConverter dataConverter,
      List<ContextPropagator> contextPropagators) {
    this.namespace = namespace;
    this.workflowExecution = workflowExecution;
    this.workflowDefinition = workflowDefinition;
    this.dataConverter = dataConverter;
    this.headerCodec = HeaderUtils.resolveHeaderCodec(dataConverter);
    this.dataConverterWithCurrentWorkflowContext =
        dataConverter.withContext(
            new WorkflowSerializationContext(namespace, workflowExecution.getWorkflowId()));
    this.contextPropagators = contextPropagators;
    this.signalDispatcher = signalDispatcher;
    this.queryDispatcher = queryDispatcher;
    this.updateDispatcher = updateDispatcher;
    if (workflowImplementationOptions != null) {
      this.defaultActivityOptions = workflowImplementationOptions.getDefaultActivityOptions();
      this.activityOptionsMap = new HashMap<>(workflowImplementationOptions.getActivityOptions());
      this.defaultLocalActivityOptions =
          workflowImplementationOptions.getDefaultLocalActivityOptions();
      this.localActivityOptionsMap =
          new HashMap<>(workflowImplementationOptions.getLocalActivityOptions());
      this.defaultNexusServiceOptions =
          workflowImplementationOptions.getDefaultNexusServiceOptions();
      this.nexusServiceOptionsMap =
          new HashMap<>(workflowImplementationOptions.getNexusServiceOptions());
    }
    this.workflowImplementationOptions =
        workflowImplementationOptions == null
            ? WorkflowImplementationOptions.getDefaultInstance()
            : workflowImplementationOptions;
    // initial values for headInboundInterceptor and headOutboundInterceptor until they initialized
    // with actual interceptors through #initHeadInboundCallsInterceptor and
    // #initHeadOutboundCallsInterceptor during initialization phase.
    // See workflow.initialize() performed inside the workflow root thread inside
    // SyncWorkflow#start(HistoryEvent, ReplayWorkflowContext)
    this.headInboundInterceptor = new InitialWorkflowInboundCallsInterceptor(this);
    this.headOutboundInterceptor = this;
  }

  public void setReplayContext(ReplayWorkflowContext context) {
    this.replayContext = context;
  }

  /**
   * Using setter, as runner is initialized with this context, so it is not ready during
   * construction of this.
   */
  public void setRunner(DeterministicRunner runner) {
    this.runner = runner;
  }

  public DeterministicRunner getRunner() {
    return runner;
  }

  public WorkflowOutboundCallsInterceptor getWorkflowOutboundInterceptor() {
    return headOutboundInterceptor;
  }

  public WorkflowInboundCallsInterceptor getWorkflowInboundInterceptor() {
    return headInboundInterceptor;
  }

  public void initHeadOutboundCallsInterceptor(WorkflowOutboundCallsInterceptor head) {
    headOutboundInterceptor = head;
  }

  public void initHeadInboundCallsInterceptor(WorkflowInboundCallsInterceptor head) {
    headInboundInterceptor = head;
    signalDispatcher.setInboundCallsInterceptor(head);
    queryDispatcher.setInboundCallsInterceptor(head);
    updateDispatcher.setInboundCallsInterceptor(head);
  }

  public ActivityOptions getDefaultActivityOptions() {
    return defaultActivityOptions;
  }

  public @Nonnull Map<String, ActivityOptions> getActivityOptions() {
    return activityOptionsMap != null
        ? Collections.unmodifiableMap(activityOptionsMap)
        : Collections.emptyMap();
  }

  public LocalActivityOptions getDefaultLocalActivityOptions() {
    return defaultLocalActivityOptions;
  }

  public @Nonnull Map<String, LocalActivityOptions> getLocalActivityOptions() {
    return localActivityOptionsMap != null
        ? Collections.unmodifiableMap(localActivityOptionsMap)
        : Collections.emptyMap();
  }

  public NexusServiceOptions getDefaultNexusServiceOptions() {
    return defaultNexusServiceOptions;
  }

  public @Nonnull Map<String, NexusServiceOptions> getNexusServiceOptions() {
    return nexusServiceOptionsMap != null
        ? Collections.unmodifiableMap(nexusServiceOptionsMap)
        : Collections.emptyMap();
  }

  /**
   * Unlike the activity options above, the child workflow options have no runtime mutators, so they
   * are served directly from the immutable {@link WorkflowImplementationOptions}.
   */
  public ChildWorkflowOptions getDefaultChildWorkflowOptions() {
    return workflowImplementationOptions.getDefaultChildWorkflowOptions();
  }

  public @Nonnull Map<String, ChildWorkflowOptions> getChildWorkflowOptions() {
    return workflowImplementationOptions.getChildWorkflowOptions();
  }

  public void setDefaultActivityOptions(ActivityOptions defaultActivityOptions) {
    this.defaultActivityOptions =
        (this.defaultActivityOptions == null)
            ? defaultActivityOptions
            : this.defaultActivityOptions.toBuilder()
                .mergeActivityOptions(defaultActivityOptions)
                .build();
  }

  public void applyActivityOptions(Map<String, ActivityOptions> activityTypeToOption) {
    Objects.requireNonNull(activityTypeToOption);
    if (this.activityOptionsMap == null) {
      this.activityOptionsMap = new HashMap<>(activityTypeToOption);
      return;
    }
    ActivityOptionUtils.mergePredefinedActivityOptions(activityOptionsMap, activityTypeToOption);
  }

  public void setDefaultLocalActivityOptions(LocalActivityOptions defaultLocalActivityOptions) {
    this.defaultLocalActivityOptions =
        (this.defaultLocalActivityOptions == null)
            ? defaultLocalActivityOptions
            : this.defaultLocalActivityOptions.toBuilder()
                .mergeActivityOptions(defaultLocalActivityOptions)
                .build();
  }

  public void applyLocalActivityOptions(Map<String, LocalActivityOptions> activityTypeToOption) {
    Objects.requireNonNull(activityTypeToOption);
    if (this.localActivityOptionsMap == null) {
      this.localActivityOptionsMap = new HashMap<>(activityTypeToOption);
      return;
    }
    ActivityOptionUtils.mergePredefinedLocalActivityOptions(
        localActivityOptionsMap, activityTypeToOption);
  }

  @Override
  public <T> ActivityOutput<T> executeActivity(ActivityInput<T> input) {
    DataConverter dataConverterWithActivityContext =
        dataConverter.withContext(
            activityContext(
                input.getActivityName(),
                MoreObjects.firstNonNull(
                    input.getOptions().getTaskQueue(), replayContext.getTaskQueue()),
                false));
    Optional<Payloads> args = dataConverterWithActivityContext.toPayloads(input.getArgs());

    ActivityOutput<Optional<Payloads>> output =
        executeActivityOnce(
            input.getActivityName(),
            input.getActivityId(),
            input.getOptions(),
            input.getHeader(),
            args);

    // Avoid passing the input to the output handle as it causes the input to be retained for the
    // duration of the operation.
    Type resultType = input.getResultType();
    Class<T> resultClass = input.getResultClass();
    return new ActivityOutput<>(
        output.getActivityId(),
        output
            .getResult()
            .handle(
                (r, f) -> {
                  if (f == null) {
                    return resultType != Void.TYPE
                        ? dataConverterWithActivityContext.fromPayloads(
                            0, r, resultClass, resultType)
                        : null;
                  } else {
                    throw dataConverterWithActivityContext.failureToException(
                        ((FailureWrapperException) f).getFailure());
                  }
                }));
  }

  private ActivityOutput<Optional<Payloads>> executeActivityOnce(
      String activityTypeName,
      @Nullable String activityId,
      ActivityOptions options,
      Header header,
      Optional<Payloads> input) {
    ExecuteActivityParameters params =
        constructExecuteActivityParameters(activityTypeName, activityId, options, header, input);
    ActivityCallback callback = new ActivityCallback();
    ReplayWorkflowContext.ScheduleActivityTaskOutput activityOutput =
        replayContext.scheduleActivityTask(params, callback::invoke);
    CancellationScope.current()
        .getCancellationRequest()
        .thenApply(
            (reason) -> {
              activityOutput.getCancellationHandle().apply(new CanceledFailure(reason));
              return null;
            });
    return new ActivityOutput<>(activityOutput.getActivityId(), callback.result);
  }

  public void handleInterceptedSignal(WorkflowInboundCallsInterceptor.SignalInput input) {
    signalDispatcher.handleInterceptedSignal(input);
  }

  public void handleSignal(
      String signalName, Optional<Payloads> input, long eventId, Header header) {
    signalDispatcher.handleSignal(signalName, input, eventId, header);
  }

  public void handleValidateUpdate(
      String updateName, String updateId, Optional<Payloads> input, long eventId, Header header) {
    updateDispatcher.handleValidateUpdate(updateName, updateId, input, eventId, header);
  }

  public Optional<Payloads> handleExecuteUpdate(
      String updateName,
      String updateId,
      Optional<Payloads> input,
      long eventId,
      Header header,
      DataConverter resultDataConverter) {
    return updateDispatcher.handleExecuteUpdate(
        updateName, updateId, input, eventId, header, resultDataConverter);
  }

  public void handleInterceptedValidateUpdate(WorkflowInboundCallsInterceptor.UpdateInput input) {
    updateDispatcher.handleInterceptedValidateUpdate(input);
  }

  public WorkflowInboundCallsInterceptor.UpdateOutput handleInterceptedExecuteUpdate(
      WorkflowInboundCallsInterceptor.UpdateInput input) {
    return updateDispatcher.handleInterceptedExecuteUpdate(input);
  }

  public WorkflowInboundCallsInterceptor.QueryOutput handleInterceptedQuery(
      WorkflowInboundCallsInterceptor.QueryInput input) {
    return queryDispatcher.handleInterceptedQuery(input);
  }

  public Optional<Payloads> handleQuery(String queryName, Header header, Optional<Payloads> input) {
    return queryDispatcher.handleQuery(this, queryName, header, input);
  }

  public boolean isEveryHandlerFinished() {
    return updateDispatcher.getRunningUpdateHandlers().isEmpty()
        && signalDispatcher.getRunningSignalHandlers().isEmpty();
  }

  public WorkflowMetadata getWorkflowMetadata() {
    WorkflowMetadata.Builder workflowMetadata = WorkflowMetadata.newBuilder();
    WorkflowDefinition.Builder workflowDefinition = WorkflowDefinition.newBuilder();
    // Set the workflow type
    if (replayContext.getWorkflowType() != null) {
      workflowDefinition.setType(replayContext.getWorkflowType().getName());
    }
    // Set built in queries
    workflowDefinition.addQueryDefinitions(
        WorkflowInteractionDefinition.newBuilder()
            .setName(QUERY_TYPE_STACK_TRACE)
            .setDescription("Current stack trace")
            .build());
    workflowDefinition.addQueryDefinitions(
        WorkflowInteractionDefinition.newBuilder()
            .setName(QUERY_TYPE_WORKFLOW_METADATA)
            .setDescription("Metadata about the workflow")
            .build());
    // Add user defined queries
    workflowDefinition.addAllQueryDefinitions(queryDispatcher.getQueryHandlers());
    // Add user defined signals
    workflowDefinition.addAllSignalDefinitions(signalDispatcher.getSignalHandlers());
    // Add user defined update handlers
    workflowDefinition.addAllUpdateDefinitions(updateDispatcher.getUpdateHandlers());
    // Set the workflow definition
    workflowMetadata.setDefinition(workflowDefinition.build());
    // Add the current workflow details
    if (currentDetails != null) {
      workflowMetadata.setCurrentDetails(currentDetails);
    }
    return workflowMetadata.build();
  }

  private class ActivityCallback {
    private final CompletablePromise<Optional<Payloads>> result = Workflow.newPromise();

    public void invoke(Optional<Payloads> output, Failure failure) {
      if (failure != null) {
        runner.executeInWorkflowThread(
            "activity failure callback",
            () -> result.completeExceptionally(new FailureWrapperException(failure)));
      } else {
        runner.executeInWorkflowThread(
            "activity completion callback", () -> result.complete(output));
      }
    }
  }

  private class LocalActivityCallbackImpl implements LocalActivityCallback {
    private final CompletablePromise<LocalActivityCallback.Output> result = Workflow.newPromise();

    @Override
    public void apply(
        LocalActivityCallback.Output successOutput, LocalActivityFailedException exception) {
      if (exception != null) {
        runner.executeInWorkflowThread(
            "local activity failure callback", () -> result.completeExceptionally(exception));
      } else {
        runner.executeInWorkflowThread(
            "local activity completion callback", () -> result.complete(successOutput));
      }
    }
  }

  @Override
  public <R> LocalActivityOutput<R> executeLocalActivity(LocalActivityInput<R> input) {
    DataConverter dataConverterWithActivityContext =
        dataConverter.withContext(
            activityContext(input.getActivityName(), replayContext.getTaskQueue(), true));
    LocalActivityArguments arguments = LocalActivityArguments.capture(input.getArgs());
    Optional<Payloads> payloads =
        arguments == null
            ? dataConverterWithActivityContext.toPayloads(input.getArgs())
            : input.getOptions().isDoNotIncludeArgumentsIntoMarker()
                ? Optional.empty()
                : arguments.toPayloads(dataConverterWithActivityContext);

    long originalScheduledTime = System.currentTimeMillis();
    CompletablePromise<LocalActivityCallback.Output> localActivityResult =
        WorkflowInternal.newCompletablePromise();

    // Retries and backoff timers are issued from callback threads, which don't inherit
    // the active EG scope from this thread. Capture the current scope (merging in direct
    // assignments passed to this LA), and reuse it for the backoff timers and later attempts.
    EventGroupScope eventGroupScope =
        EventGroupScope.current().withExplicitGroups(input.getOptions().getEventGroups());

    executeLocalActivityOverLocalRetryThreshold(
        input.getActivityName(),
        input.getActivityId(),
        input.getOptions(),
        input.getHeader(),
        payloads,
        arguments,
        originalScheduledTime,
        1,
        null,
        eventGroupScope,
        localActivityResult);

    // Avoid passing the input to the output handle as it causes the input to be retained for the
    // duration of the operation.
    Type resultType = input.getResultType();
    Class<R> resultClass = input.getResultClass();
    Promise<R> result =
        localActivityResult.handle(
            (r, f) -> {
              if (f == null) {
                if (resultClass == Void.TYPE) {
                  return null;
                }
                if (resultClass.isInstance(r.copiedResult)) {
                  return resultClass.cast(r.copiedResult);
                }
                return dataConverterWithActivityContext.fromPayloads(
                    0, r.payloads, resultClass, resultType);
              } else {
                throw dataConverterWithActivityContext.failureToException(
                    ((LocalActivityCallback.LocalActivityFailedException) f).getFailure());
              }
            });

    return new LocalActivityOutput<>(result);
  }

  private void executeLocalActivityOverLocalRetryThreshold(
      String activityTypeName,
      @Nullable String activityId,
      LocalActivityOptions options,
      Header header,
      Optional<Payloads> input,
      @Nullable LocalActivityArguments arguments,
      long originalScheduledTime,
      int attempt,
      @Nullable Failure previousExecutionFailure,
      EventGroupScope eventGroupScope,
      CompletablePromise<LocalActivityCallback.Output> result) {
    CompletablePromise<LocalActivityCallback.Output> localExecutionResult =
        executeLocalActivityLocally(
            activityTypeName,
            activityId,
            options,
            header,
            input,
            arguments,
            originalScheduledTime,
            attempt,
            previousExecutionFailure,
            eventGroupScope);

    localExecutionResult.handle(
        (r, e) -> {
          if (e == null) {
            result.complete(r);
          } else {
            if ((e instanceof LocalActivityCallback.LocalActivityFailedException)) {
              LocalActivityCallback.LocalActivityFailedException laException =
                  (LocalActivityCallback.LocalActivityFailedException) e;
              @Nullable Duration backoff = laException.getBackoff();
              if (backoff != null) {
                eventGroupScope
                    .run(() -> WorkflowInternal.newTimer(backoff))
                    .thenApply(
                        unused -> {
                          executeLocalActivityOverLocalRetryThreshold(
                              activityTypeName,
                              activityId,
                              options,
                              header,
                              input,
                              arguments,
                              originalScheduledTime,
                              laException.getLastAttempt() + 1,
                              // Carry the attempt failure, not the local ActivityFailure wrapper.
                              laException.getFailure().getCause(),
                              eventGroupScope,
                              result);
                          return null;
                        });
              } else {
                // final failure, report back
                result.completeExceptionally(laException);
              }
            } else {
              // Only LocalActivityFailedException is expected
              String exceptionMessage =
                  String.format(
                      "[BUG] Local Activity State Machine callback for activityType %s returned unexpected exception",
                      activityTypeName);
              log.warn(exceptionMessage, e);
              replayContext.failWorkflowTask(new IllegalStateException(exceptionMessage, e));
            }
          }
          return null;
        });
  }

  private CompletablePromise<LocalActivityCallback.Output> executeLocalActivityLocally(
      String activityTypeName,
      @Nullable String activityId,
      LocalActivityOptions options,
      Header header,
      Optional<Payloads> input,
      @Nullable LocalActivityArguments arguments,
      long originalScheduledTime,
      int attempt,
      @Nullable Failure previousExecutionFailure,
      EventGroupScope eventGroupScope) {

    LocalActivityCallbackImpl callback = new LocalActivityCallbackImpl();
    ExecuteLocalActivityParameters params =
        constructExecuteLocalActivityParameters(
            activityTypeName,
            activityId,
            options,
            header,
            input,
            arguments,
            attempt,
            originalScheduledTime,
            previousExecutionFailure,
            eventGroupScope);
    Functions.Proc cancellationCallback = replayContext.scheduleLocalActivityTask(params, callback);
    CancellationScope.current()
        .getCancellationRequest()
        .thenApply(
            (reason) -> {
              cancellationCallback.apply();
              return null;
            });
    return callback.result;
  }

  private ActivitySerializationContext activityContext(
      String name, String taskQueue, boolean local) {
    return new ActivitySerializationContext(
        replayContext.getNamespace(),
        replayContext.getWorkflowId(),
        replayContext.getWorkflowType().getName(),
        name,
        taskQueue,
        local);
  }

  @SuppressWarnings("deprecation")
  private ExecuteActivityParameters constructExecuteActivityParameters(
      String name,
      @Nullable String activityId,
      ActivityOptions options,
      Header header,
      Optional<Payloads> input) {
    String taskQueue = options.getTaskQueue();
    if (taskQueue == null) {
      taskQueue = replayContext.getTaskQueue();
    }
    ScheduleActivityTaskCommandAttributes.Builder attributes =
        ScheduleActivityTaskCommandAttributes.newBuilder()
            .setActivityType(ActivityType.newBuilder().setName(name))
            .setTaskQueue(TaskQueue.newBuilder().setName(taskQueue))
            .setScheduleToStartTimeout(
                ProtobufTimeUtils.toProtoDuration(options.getScheduleToStartTimeout()))
            .setStartToCloseTimeout(
                ProtobufTimeUtils.toProtoDuration(options.getStartToCloseTimeout()))
            .setScheduleToCloseTimeout(
                ProtobufTimeUtils.toProtoDuration(options.getScheduleToCloseTimeout()))
            .setHeartbeatTimeout(ProtobufTimeUtils.toProtoDuration(options.getHeartbeatTimeout()))
            .setRequestEagerExecution(
                !options.isEagerExecutionDisabled()
                    && Objects.equals(taskQueue, replayContext.getTaskQueue()));

    if (activityId != null) {
      attributes.setActivityId(activityId);
    }

    input.ifPresent(attributes::setInput);
    RetryOptions retryOptions = options.getRetryOptions();
    if (retryOptions != null) {
      attributes.setRetryPolicy(toRetryPolicy(retryOptions));
    }

    // Set the context value.  Use the context propagators from the ActivityOptions
    // if present, otherwise use the ones configured on the WorkflowContext
    List<ContextPropagator> propagators = options.getContextPropagators();
    if (propagators == null) {
      propagators = this.contextPropagators;
    }
    io.temporal.api.common.v1.Header grpcHeader =
        toHeaderGrpc(
            header,
            HeaderUtils.fromContextPropagators(propagators),
            HeaderUtils.withContext(headerCodec, activityContext(name, taskQueue, false)));
    attributes.setHeader(grpcHeader);

    if (options.getVersioningIntent() != null) {
      attributes.setUseWorkflowBuildId(
          options
              .getVersioningIntent()
              .determineUseCompatibleFlag(
                  replayContext.getTaskQueue().equals(options.getTaskQueue())));
    }

    @Nullable
    UserMetadata userMetadata =
        makeUserMetaData(options.getSummary(), null, dataConverterWithCurrentWorkflowContext);

    if (options.getPriority() != null) {
      attributes.setPriority(ProtoConverters.toProto(options.getPriority()));
    }

    return new ExecuteActivityParameters(
        attributes,
        options.getCancellationType(),
        userMetadata,
        eventGroupMarkers(options.getEventGroups()));
  }

  private ExecuteLocalActivityParameters constructExecuteLocalActivityParameters(
      String name,
      @Nullable String activityId,
      LocalActivityOptions options,
      Header header,
      Optional<Payloads> input,
      @Nullable LocalActivityArguments arguments,
      int attempt,
      long originalScheduledTime,
      @Nullable Failure previousExecutionFailure,
      EventGroupScope eventGroupScope) {
    options = LocalActivityOptions.newBuilder(options).validateAndBuildWithDefaults();

    PollActivityTaskQueueResponse.Builder activityTask =
        PollActivityTaskQueueResponse.newBuilder()
            .setActivityId(
                activityId != null ? activityId : this.replayContext.randomUUID().toString())
            .setWorkflowNamespace(this.replayContext.getNamespace())
            .setWorkflowType(this.replayContext.getWorkflowType())
            .setWorkflowExecution(this.replayContext.getWorkflowExecution())
            // used to pass scheduled time to the local activity code inside
            // ActivityExecutionContext#getInfo
            // setCurrentAttemptScheduledTime is called inside LocalActivityWorker before submitting
            // into the LA queue
            .setScheduledTime(
                ProtobufTimeUtils.toProtoTimestamp(Instant.ofEpochMilli(originalScheduledTime)))
            .setActivityType(ActivityType.newBuilder().setName(name))
            .setAttempt(attempt);

    Duration scheduleToCloseTimeout = options.getScheduleToCloseTimeout();
    if (scheduleToCloseTimeout != null) {
      activityTask.setScheduleToCloseTimeout(
          ProtobufTimeUtils.toProtoDuration(scheduleToCloseTimeout));
    }

    Duration startToCloseTimeout = options.getStartToCloseTimeout();
    if (startToCloseTimeout != null) {
      activityTask.setStartToCloseTimeout(ProtobufTimeUtils.toProtoDuration(startToCloseTimeout));
    }

    io.temporal.api.common.v1.Header grpcHeader =
        toHeaderGrpc(
            header,
            HeaderUtils.fromContextPropagators(contextPropagators),
            HeaderUtils.withContext(
                headerCodec, activityContext(name, replayContext.getTaskQueue(), true)));
    activityTask.setHeader(grpcHeader);
    input.ifPresent(activityTask::setInput);
    RetryOptions retryOptions = options.getRetryOptions();
    activityTask.setRetryPolicy(
        toRetryPolicy(RetryOptions.newBuilder(retryOptions).validateBuildWithDefaults()));
    Duration localRetryThreshold = options.getLocalRetryThreshold();
    if (localRetryThreshold == null) {
      localRetryThreshold = replayContext.getWorkflowTaskTimeout().multipliedBy(3);
    }

    @Nullable
    UserMetadata userMetadata =
        makeUserMetaData(options.getSummary(), null, dataConverterWithCurrentWorkflowContext);

    return new ExecuteLocalActivityParameters(
        activityTask,
        options.getScheduleToStartTimeout(),
        originalScheduledTime,
        previousExecutionFailure,
        options.isDoNotIncludeArgumentsIntoMarker(),
        localRetryThreshold,
        userMetadata,
        eventGroupScope.toMarkers(
            // Direct assignments have already been applied to the eventGroupScope, hence
            // emptyList() here
            Collections.emptyList(), dataConverterWithCurrentWorkflowContext),
        arguments);
  }

  @Override
  public <R> ChildWorkflowOutput<R> executeChildWorkflow(ChildWorkflowInput<R> input) {
    if (CancellationScope.current().isCancelRequested()) {
      CanceledFailure canceledFailure = new CanceledFailure("execute called from a canceled scope");
      return new ChildWorkflowOutput<>(
          Workflow.newFailedPromise(canceledFailure), Workflow.newFailedPromise(canceledFailure));
    }

    CompletablePromise<WorkflowExecution> executionPromise = Workflow.newPromise();
    CompletablePromise<Optional<Payloads>> resultPromise = Workflow.newPromise();

    DataConverter dataConverterWithChildWorkflowContext =
        dataConverter.withContext(
            new WorkflowSerializationContext(replayContext.getNamespace(), input.getWorkflowId()));
    Optional<Payloads> payloads = dataConverterWithChildWorkflowContext.toPayloads(input.getArgs());

    @Nullable
    Memo memo =
        (input.getOptions().getMemo() != null)
            ? Memo.newBuilder()
                .putAllFields(
                    intoPayloadMap(
                        dataConverterWithChildWorkflowContext, input.getOptions().getMemo()))
                .build()
            : null;

    @Nullable
    UserMetadata userMetadata =
        makeUserMetaData(
            input.getOptions().getStaticSummary(),
            input.getOptions().getStaticDetails(),
            dataConverterWithChildWorkflowContext);

    StartChildWorkflowExecutionParameters parameters =
        createChildWorkflowParameters(
            input.getWorkflowId(),
            input.getWorkflowType(),
            input.getOptions(),
            input.getHeader(),
            payloads,
            memo,
            userMetadata);

    Functions.Proc1<Exception> cancellationCallback =
        replayContext.startChildWorkflow(
            parameters,
            (execution, failure) -> {
              if (failure != null) {
                runner.executeInWorkflowThread(
                    "child workflow start failed callback",
                    () ->
                        executionPromise.completeExceptionally(
                            mapChildWorkflowException(
                                failure, dataConverterWithChildWorkflowContext)));
              } else {
                runner.executeInWorkflowThread(
                    "child workflow started callback", () -> executionPromise.complete(execution));
              }
            },
            (result, failure) -> {
              if (failure != null) {
                runner.executeInWorkflowThread(
                    "child workflow failure callback",
                    () ->
                        resultPromise.completeExceptionally(
                            mapChildWorkflowException(
                                failure, dataConverterWithChildWorkflowContext)));
              } else {
                runner.executeInWorkflowThread(
                    "child workflow completion callback", () -> resultPromise.complete(result));
              }
            });
    AtomicBoolean callbackCalled = new AtomicBoolean();
    CancellationScope.current()
        .getCancellationRequest()
        .thenApply(
            (reason) -> {
              if (!callbackCalled.getAndSet(true)) {
                cancellationCallback.apply(new CanceledFailure(reason));
              }
              return null;
            });

    // Avoid passing the input to the output handle as it causes the input to be retained for the
    // duration of the operation.
    Type resultType = input.getResultType();
    Class<R> resultClass = input.getResultClass();
    Promise<R> result =
        resultPromise.thenApply(
            (b) ->
                dataConverterWithChildWorkflowContext.fromPayloads(0, b, resultClass, resultType));
    return new ChildWorkflowOutput<>(result, executionPromise);
  }

  @Nullable
  @Override
  protected Map<String, Payload> propagateSystemNexusHeaders(
      @Nullable Map<String, Payload> headers, @Nullable SerializationContext context) {
    io.temporal.api.common.v1.Header propagated =
        toHeaderGrpc(
            new Header(headers == null ? Collections.emptyMap() : headers),
            HeaderUtils.fromContextPropagators(contextPropagators),
            context == null ? headerCodec : HeaderUtils.withContext(headerCodec, context));
    return headers == null && propagated.getFieldsCount() == 0 ? null : propagated.getFieldsMap();
  }

  @Override
  protected <R> ExecuteNexusOperationOutput<R> executeSystemNexusOperation(
      ExecuteNexusOperationInput<R> input) {
    // Execute on this terminal directly, without re-entering the outbound interceptor chain.
    return executeNexusOperation(input);
  }

  @Override
  public <R> ExecuteNexusOperationOutput<R> executeNexusOperation(
      ExecuteNexusOperationInput<R> input) {
    Preconditions.checkArgument(
        input.getEndpoint() != null && !input.getEndpoint().isEmpty(), "endpoint must be set");
    Preconditions.checkArgument(
        input.getService() != null && !input.getService().isEmpty(), "service must be set");

    if (CancellationScope.current().isCancelRequested()) {
      CanceledFailure canceledFailure =
          new CanceledFailure("execute nexus operation called from a canceled scope");
      return new ExecuteNexusOperationOutput<>(
          Workflow.newFailedPromise(canceledFailure), Workflow.newFailedPromise(canceledFailure));
    }

    CompletablePromise<NexusOperationExecution> operationPromise = Workflow.newPromise();
    CompletablePromise<Optional<Payload>> resultPromise = Workflow.newPromise();

    // The caller workflow is not available to the operation handler, so Nexus payloads are
    // contextualized by the endpoint, service and operation instead. The same converter decodes the
    // result and converts failures, so each operation keeps the converter selected for it even when
    // several operations are in flight at once.
    final DataConverter nexusDataConverter;
    final DataConverter userMetadataDataConverter;
    if (io.temporal.internal.nexus.system.SystemNexusDataConverter.ENDPOINT.equals(
        input.getEndpoint())) {
      io.temporal.payload.context.SerializationContext context =
          io.temporal.workflow.internal.SystemNexusOperations.serializationContext(
              input.getService(), input.getOperation(), input.getArg());
      userMetadataDataConverter =
          context == null ? dataConverter : dataConverter.withContext(context);
      nexusDataConverter =
          new io.temporal.internal.nexus.system.SystemNexusDataConverter(userMetadataDataConverter);
    } else {
      nexusDataConverter =
          dataConverter.withContext(
              new NexusSerializationContext(
                  input.getEndpoint(), input.getService(), input.getOperation()));
      userMetadataDataConverter = nexusDataConverter;
    }

    Optional<Payload> payload = nexusDataConverter.toPayload(input.getArg());

    ScheduleNexusOperationCommandAttributes.Builder attributes =
        ScheduleNexusOperationCommandAttributes.newBuilder();
    payload.ifPresent(attributes::setInput);
    attributes.setOperation(input.getOperation());
    attributes.setService(input.getService());
    attributes.setEndpoint(input.getEndpoint());
    // Ensure that the headers are lowercase
    input.getHeaders().forEach((k, v) -> attributes.putNexusHeader(k.toLowerCase(), v));
    attributes.setScheduleToCloseTimeout(
        ProtobufTimeUtils.toProtoDuration(input.getOptions().getScheduleToCloseTimeout()));
    attributes.setScheduleToStartTimeout(
        ProtobufTimeUtils.toProtoDuration(input.getOptions().getScheduleToStartTimeout()));
    attributes.setStartToCloseTimeout(
        ProtobufTimeUtils.toProtoDuration(input.getOptions().getStartToCloseTimeout()));

    @Nullable
    UserMetadata userMetadata =
        makeUserMetaData(input.getOptions().getSummary(), null, userMetadataDataConverter);

    StartNexusOperationParameters parameters =
        new StartNexusOperationParameters(
            attributes,
            input.getOptions().getCancellationType(),
            userMetadata,
            eventGroupMarkers(input.getOptions().getEventGroups()));

    Functions.Proc1<Exception> cancellationCallback =
        replayContext.startNexusOperation(
            parameters,
            (operationExec, failure) -> {
              if (failure != null) {
                runner.executeInWorkflowThread(
                    "nexus operation start failed callback",
                    () ->
                        operationPromise.completeExceptionally(
                            nexusDataConverter.failureToException(failure)));
              } else {
                runner.executeInWorkflowThread(
                    "nexus operation started callback",
                    () ->
                        operationPromise.complete(new NexusOperationExecutionImpl(operationExec)));
              }
            },
            (Optional<Payload> result, Failure failure) -> {
              if (failure != null) {
                runner.executeInWorkflowThread(
                    "nexus operation failure callback",
                    () ->
                        resultPromise.completeExceptionally(
                            nexusDataConverter.failureToException(failure)));
              } else {
                runner.executeInWorkflowThread(
                    "nexus operation completion callback", () -> resultPromise.complete(result));
              }
            });
    AtomicBoolean callbackCalled = new AtomicBoolean();
    CancellationScope.current()
        .getCancellationRequest()
        .thenApply(
            (reason) -> {
              if (!callbackCalled.getAndSet(true)) {
                cancellationCallback.apply(new CanceledFailure(reason));
              }
              return null;
            });
    Promise<R> result =
        resultPromise.thenApply(
            (b) ->
                input.getResultClass() != Void.class
                    ? nexusDataConverter.fromPayload(
                        b.get(), input.getResultClass(), input.getResultType())
                    : null);
    // We register an empty handler to make sure that this promise is always "accessed" and never
    // leads to a log about it being completed exceptionally and non-accessed.
    // The "main" operation promise is the one returned from the execute method and that
    // promise will always be logged if not accessed.
    operationPromise.handle((ex, failure) -> null);
    return new ExecuteNexusOperationOutput<>(result, operationPromise);
  }

  @SuppressWarnings("deprecation")
  private StartChildWorkflowExecutionParameters createChildWorkflowParameters(
      String workflowId,
      String name,
      ChildWorkflowOptions options,
      Header header,
      Optional<Payloads> input,
      @Nullable Memo memo,
      @Nullable UserMetadata metadata) {
    final StartChildWorkflowExecutionCommandAttributes.Builder attributes =
        StartChildWorkflowExecutionCommandAttributes.newBuilder()
            .setWorkflowType(WorkflowType.newBuilder().setName(name).build());
    attributes.setWorkflowId(workflowId);
    attributes.setNamespace(OptionsUtils.safeGet(options.getNamespace()));
    input.ifPresent(attributes::setInput);
    attributes.setWorkflowRunTimeout(
        ProtobufTimeUtils.toProtoDuration(options.getWorkflowRunTimeout()));
    attributes.setWorkflowExecutionTimeout(
        ProtobufTimeUtils.toProtoDuration(options.getWorkflowExecutionTimeout()));
    attributes.setWorkflowTaskTimeout(
        ProtobufTimeUtils.toProtoDuration(options.getWorkflowTaskTimeout()));
    String taskQueue = options.getTaskQueue();
    if (taskQueue != null) {
      attributes.setTaskQueue(TaskQueue.newBuilder().setName(taskQueue));
    }
    if (options.getWorkflowIdReusePolicy() != null) {
      attributes.setWorkflowIdReusePolicy(options.getWorkflowIdReusePolicy());
    }
    RetryOptions retryOptions = options.getRetryOptions();
    if (retryOptions != null) {
      attributes.setRetryPolicy(toRetryPolicy(retryOptions));
    }
    attributes.setCronSchedule(OptionsUtils.safeGet(options.getCronSchedule()));

    if (memo != null) {
      attributes.setMemo(memo);
    }

    Map<String, Object> searchAttributes = options.getSearchAttributes();
    if (searchAttributes != null && !searchAttributes.isEmpty()) {
      if (options.getTypedSearchAttributes() != null) {
        throw new IllegalArgumentException(
            "Cannot have both typed search attributes and search attributes");
      }
      attributes.setSearchAttributes(SearchAttributesUtil.encode(searchAttributes));
    } else if (options.getTypedSearchAttributes() != null
        && options.getTypedSearchAttributes().size() > 0) {
      attributes.setSearchAttributes(
          SearchAttributesUtil.encodeTyped(options.getTypedSearchAttributes()));
    }

    List<ContextPropagator> propagators = options.getContextPropagators();
    if (propagators == null) {
      propagators = this.contextPropagators;
    }
    io.temporal.api.common.v1.Header grpcHeader =
        toHeaderGrpc(
            header,
            HeaderUtils.fromContextPropagators(propagators),
            HeaderUtils.withContext(
                headerCodec,
                new WorkflowSerializationContext(
                    Strings.isNullOrEmpty(options.getNamespace())
                        ? replayContext.getNamespace()
                        : options.getNamespace(),
                    workflowId)));
    attributes.setHeader(grpcHeader);

    ParentClosePolicy parentClosePolicy = options.getParentClosePolicy();
    if (parentClosePolicy != null) {
      attributes.setParentClosePolicy(parentClosePolicy);
    }

    if (options.getVersioningIntent() != null) {
      attributes.setInheritBuildId(
          options
              .getVersioningIntent()
              .determineUseCompatibleFlag(
                  replayContext.getTaskQueue().equals(options.getTaskQueue())));
    }
    if (options.getPriority() != null) {
      attributes.setPriority(ProtoConverters.toProto(options.getPriority()));
    }
    if (options.getVersioningOverride() != null) {
      attributes.setVersioningOverride(ProtoConverters.toProto(options.getVersioningOverride()));
    }
    return new StartChildWorkflowExecutionParameters(
        attributes,
        options.getCancellationType(),
        metadata,
        eventGroupMarkers(options.getEventGroups()));
  }

  private static RuntimeException mapChildWorkflowException(
      Exception failure, DataConverter dataConverterWithChildWorkflowContext) {
    if (failure == null) {
      return null;
    }
    if (failure instanceof TemporalFailure) {
      ((TemporalFailure) failure).setDataConverter(dataConverterWithChildWorkflowContext);
    }
    if (failure instanceof CanceledFailure) {
      return (CanceledFailure) failure;
    }
    if (failure instanceof WorkflowException) {
      return (RuntimeException) failure;
    }
    if (failure instanceof ChildWorkflowFailure) {
      return (ChildWorkflowFailure) failure;
    }
    if (!(failure instanceof ChildWorkflowTaskFailedException)) {
      return new IllegalArgumentException("Unexpected exception type: ", failure);
    }
    ChildWorkflowTaskFailedException taskFailed = (ChildWorkflowTaskFailedException) failure;
    Throwable cause =
        dataConverterWithChildWorkflowContext.failureToException(
            taskFailed.getOriginalCauseFailure());
    ChildWorkflowFailure exception = taskFailed.getException();
    return new ChildWorkflowFailure(
        exception.getInitiatedEventId(),
        exception.getStartedEventId(),
        exception.getWorkflowType(),
        exception.getExecution(),
        exception.getNamespace(),
        exception.getRetryState(),
        cause);
  }

  @Override
  public Promise<Void> newTimer(Duration delay) {
    return newTimer(delay, TimerOptions.newBuilder().build());
  }

  @Override
  public Promise<Void> newTimer(Duration delay, TimerOptions options) {
    CompletablePromise<Void> p = Workflow.newPromise();

    @Nullable
    UserMetadata userMetadata =
        makeUserMetaData(options.getSummary(), null, dataConverterWithCurrentWorkflowContext);

    Functions.Proc1<RuntimeException> cancellationHandler =
        replayContext.newTimer(
            delay,
            userMetadata,
            eventGroupMarkers(options.getEventGroups()),
            (e) ->
                runner.executeInWorkflowThread(
                    "timer-callback",
                    () -> {
                      if (e == null) {
                        p.complete(null);
                      } else {
                        p.completeExceptionally(e);
                      }
                    }));
    CancellationScope.current()
        .getCancellationRequest()
        .thenApply(
            (r) -> {
              cancellationHandler.apply(new CanceledFailure(r));
              return r;
            });
    return p;
  }

  @Override
  public <R> R sideEffect(Class<R> resultClass, Type resultType, Func<R> func) {
    return sideEffect(resultClass, resultType, func, SideEffectOptions.newBuilder().build());
  }

  @Override
  public <R> R sideEffect(
      Class<R> resultClass, Type resultType, Func<R> func, SideEffectOptions options) {
    @Nullable
    UserMetadata userMetadata =
        makeUserMetaData(options.getSummary(), null, dataConverterWithCurrentWorkflowContext);
    List<EventGroupMarker> eventGroupMarkers = eventGroupMarkers(options.getEventGroups());
    try {
      CompletablePromise<Optional<Payloads>> result = Workflow.newPromise();
      replayContext.sideEffect(
          () -> {
            try {
              readOnly = true;
              R r = func.apply();
              return dataConverterWithCurrentWorkflowContext.toPayloads(r);
            } finally {
              readOnly = false;
            }
          },
          userMetadata,
          eventGroupMarkers,
          (p) ->
              runner.executeInWorkflowThread(
                  "side-effect-callback", () -> result.complete(Objects.requireNonNull(p))));
      return dataConverterWithCurrentWorkflowContext.fromPayloads(
          0, result.get(), resultClass, resultType);
    } catch (Exception e) {
      // SideEffect cannot throw normal exception as it can lead to non-deterministic behavior. So
      // fail the workflow task by throwing an Error.
      throw new Error(e);
    }
  }

  @Override
  public <R> R mutableSideEffect(
      String id, Class<R> resultClass, Type resultType, BiPredicate<R, R> updated, Func<R> func) {
    return mutableSideEffect(
        id, resultClass, resultType, updated, func, MutableSideEffectOptions.newBuilder().build());
  }

  @Override
  public <R> R mutableSideEffect(
      String id,
      Class<R> resultClass,
      Type resultType,
      BiPredicate<R, R> updated,
      Func<R> func,
      MutableSideEffectOptions options) {
    @Nullable
    UserMetadata userMetadata =
        makeUserMetaData(options.getSummary(), null, dataConverterWithCurrentWorkflowContext);
    List<EventGroupMarker> eventGroupMarkers = eventGroupMarkers(options.getEventGroups());
    try {
      return mutableSideEffectImpl(
          id, userMetadata, eventGroupMarkers, resultClass, resultType, updated, func);
    } catch (Exception e) {
      // MutableSideEffect cannot throw normal exception as it can lead to non-deterministic
      // behavior. So fail the workflow task by throwing an Error.
      throw new Error(e);
    }
  }

  private <R> R mutableSideEffectImpl(
      String id,
      UserMetadata metadata,
      List<EventGroupMarker> eventGroupMarkers,
      Class<R> resultClass,
      Type resultType,
      BiPredicate<R, R> updated,
      Func<R> func) {
    CompletablePromise<Optional<Payloads>> result = Workflow.newPromise();
    AtomicReference<R> unserializedResult = new AtomicReference<>();
    replayContext.mutableSideEffect(
        id,
        metadata,
        eventGroupMarkers,
        (storedBinary) -> {
          Optional<R> stored =
              storedBinary.map(
                  (b) ->
                      dataConverterWithCurrentWorkflowContext.fromPayloads(
                          0, Optional.of(b), resultClass, resultType));
          try {
            readOnly = true;
            R funcResult =
                Objects.requireNonNull(
                    func.apply(), "mutableSideEffect function " + "returned null");
            if (!stored.isPresent() || updated.test(stored.get(), funcResult)) {
              unserializedResult.set(funcResult);
              return dataConverterWithCurrentWorkflowContext.toPayloads(funcResult);
            }
            return Optional.empty(); // returned only when value doesn't need to be updated
          } finally {
            readOnly = false;
          }
        },
        (p) ->
            runner.executeInWorkflowThread(
                "mutable-side-effect-callback", () -> result.complete(Objects.requireNonNull(p))));

    if (!result.get().isPresent()) {
      throw new IllegalArgumentException("No value found for mutableSideEffectId=" + id);
    }
    // An optimization that avoids unnecessary deserialization of the result.
    R unserialized = unserializedResult.get();
    if (unserialized != null) {
      return unserialized;
    }
    return dataConverterWithCurrentWorkflowContext.fromPayloads(
        0, result.get(), resultClass, resultType);
  }

  @Override
  public int getVersion(String changeId, int minSupported, int maxSupported) {
    return getVersion(changeId, minSupported, maxSupported, GetVersionOptions.getDefaultInstance());
  }

  @Override
  public int getVersion(
      String changeId, int minSupported, int maxSupported, GetVersionOptions options) {
    CompletablePromise<Integer> result = Workflow.newPromise();
    Integer versionToUse;
    try {
      versionToUse =
          replayContext.getVersion(
              changeId,
              minSupported,
              maxSupported,
              eventGroupMarkers(options.getEventGroups()),
              (v, e) ->
                  runner.executeInWorkflowThread(
                      "version-callback",
                      () -> {
                        if (v != null) {
                          result.complete(v);
                        } else {
                          result.completeExceptionally(e);
                        }
                      }));
    } catch (UnsupportedVersion.UnsupportedVersionException ex) {
      throw new UnsupportedVersion(ex);
    }
    /*
     * If we are replaying a workflow and encounter a getVersion call it is possible that this call did not exist
     * on the original execution. If the call did not exist on the original execution then we cannot block on results
     * because it can lead to non-deterministic scheduling.
     * */
    if (replayContext.isReplaying()
        && versionToUse == null
        && replayContext.tryUseSdkFlag(SdkFlag.SKIP_YIELD_ON_DEFAULT_VERSION)
        && minSupported == DEFAULT_VERSION) {
      return DEFAULT_VERSION;
    }

    /*
     * Previously the SDK would yield on the getVersion call to the scheduler. This is not ideal because it can lead to non-deterministic
     * scheduling if the getVersion call was removed.
     * */
    if (replayContext.tryUseSdkFlag(SdkFlag.SKIP_YIELD_ON_VERSION)) {
      // This can happen if we are replaying a workflow and encounter a getVersion call that did not
      // exist on the original execution and the range does not include the default version.
      if (versionToUse == null) {
        versionToUse = DEFAULT_VERSION;
      }
      if (versionToUse < minSupported || versionToUse > maxSupported) {
        throw new UnsupportedVersion(
            new UnsupportedVersion.UnsupportedVersionException(
                String.format(
                    "Version %d of changeId %s is not supported. Supported v is between %d and %d.",
                    versionToUse, changeId, minSupported, maxSupported)));
      }
      return versionToUse;
    }
    // Legacy behavior if SKIP_YIELD_ON_VERSION is not set. This means this thread will yield on the
    // getVersion call.
    // while it waits for the result.
    try {
      return result.get();
    } catch (UnsupportedVersion.UnsupportedVersionException ex) {
      throw new UnsupportedVersion(ex);
    }
  }

  @Override
  public void registerQuery(RegisterQueryInput request) {
    queryDispatcher.registerQueryHandlers(request);
  }

  @Override
  public void registerSignalHandlers(RegisterSignalHandlersInput input) {
    // Enable this flag with tryUseSdkFlag only in a release after it is introduced.
    signalDispatcher.registerSignalHandlers(
        input, replayContext.checkSdkFlag(SdkFlag.CONSUME_BUFFERED_SIGNALS));
  }

  @Override
  public void registerUpdateHandlers(RegisterUpdateHandlersInput input) {
    updateDispatcher.registerUpdateHandlers(input);
  }

  @Override
  public void registerDynamicSignalHandler(RegisterDynamicSignalHandlerInput input) {
    signalDispatcher.registerDynamicSignalHandler(
        input, replayContext.checkSdkFlag(SdkFlag.CONSUME_BUFFERED_SIGNALS));
  }

  @Override
  public void registerDynamicQueryHandler(RegisterDynamicQueryHandlerInput input) {
    queryDispatcher.registerDynamicQueryHandler(input);
  }

  @Override
  public void registerDynamicUpdateHandler(RegisterDynamicUpdateHandlerInput input) {
    updateDispatcher.registerDynamicUpdateHandler(input);
  }

  @Override
  public UUID randomUUID() {
    return replayContext.randomUUID();
  }

  @Override
  public Random newRandom() {
    return replayContext.newRandom();
  }

  public DataConverter getDataConverter() {
    return dataConverter;
  }

  public DataConverter getDataConverterWithCurrentWorkflowContext() {
    return dataConverterWithCurrentWorkflowContext;
  }

  /**
   * Records the serialization context of the Nexus operation handler that started this workflow, as
   * propagated by the server in the WorkflowExecutionStarted event.
   */
  void setPropagatedNexusSerializationContext(
      @Nullable NexusSerializationContext propagatedNexusSerializationContext) {
    this.dataConverterWithPropagatedNexusContext =
        propagatedNexusSerializationContext == null
            ? null
            : dataConverter.withContext(propagatedNexusSerializationContext);
  }

  /**
   * The data converter for the workflow result and the failure that closes the workflow, which are
   * returned to the Nexus caller: the propagated Nexus context if the workflow was started by a
   * Nexus operation handler, otherwise the workflow context. Input, memo, signals and queries
   * always use the workflow context. Updates use {@link #getDataConverterForUpdateOutcome}.
   */
  DataConverter getDataConverterForResult() {
    return dataConverterWithPropagatedNexusContext != null
        ? dataConverterWithPropagatedNexusContext
        : dataConverterWithCurrentWorkflowContext;
  }

  boolean isReplaying() {
    return replayContext.isReplaying();
  }

  boolean isReadOnly() {
    return readOnly;
  }

  void setReadOnly(boolean readOnly) {
    this.readOnly = readOnly;
  }

  @Override
  public Map<Long, SignalHandlerInfo> getRunningSignalHandlers() {
    return signalDispatcher.getRunningSignalHandlers();
  }

  @Override
  public Map<String, UpdateHandlerInfo> getRunningUpdateHandlers() {
    return updateDispatcher.getRunningUpdateHandlers();
  }

  @Override
  public ReplayWorkflowContext getReplayContext() {
    return replayContext;
  }

  @Override
  public SignalExternalOutput signalExternalWorkflow(SignalExternalInput input) {
    WorkflowExecution childExecution = input.getExecution();
    DataConverter dataConverterWithChildWorkflowContext =
        dataConverter.withContext(
            new WorkflowSerializationContext(
                replayContext.getNamespace(), childExecution.getWorkflowId()));
    SignalExternalWorkflowExecutionCommandAttributes.Builder attributes =
        SignalExternalWorkflowExecutionCommandAttributes.newBuilder();
    attributes.setSignalName(input.getSignalName());
    attributes.setExecution(childExecution);
    attributes.setHeader(
        HeaderUtils.toHeaderGrpc(
            input.getHeader(),
            null,
            HeaderUtils.withContext(
                headerCodec,
                new WorkflowSerializationContext(
                    replayContext.getNamespace(), childExecution.getWorkflowId()))));
    Optional<Payloads> payloads = dataConverterWithChildWorkflowContext.toPayloads(input.getArgs());
    payloads.ifPresent(attributes::setInput);
    CompletablePromise<Void> result = Workflow.newPromise();
    Functions.Proc1<Exception> cancellationCallback =
        replayContext.signalExternalWorkflowExecution(
            attributes,
            eventGroupMarkers(input.getOptions().getEventGroups()),
            (output, failure) -> {
              if (failure != null) {
                runner.executeInWorkflowThread(
                    "child workflow failure callback",
                    () ->
                        result.completeExceptionally(
                            dataConverterWithChildWorkflowContext.failureToException(failure)));
              } else {
                runner.executeInWorkflowThread(
                    "child workflow completion callback", () -> result.complete(output));
              }
            });
    CancellationScope.current()
        .getCancellationRequest()
        .thenApply(
            (reason) -> {
              cancellationCallback.apply(new CanceledFailure(reason));
              return null;
            });
    return new SignalExternalOutput(result);
  }

  @Override
  public void sleep(Duration duration) {
    sleep(duration, TimerOptions.newBuilder().build());
  }

  @Override
  public void sleep(Duration duration, TimerOptions options) {
    newTimer(duration, options).get();
  }

  @Override
  public boolean await(Duration timeout, String reason, Supplier<Boolean> unblockCondition) {
    return await(timeout, TimerOptions.newBuilder().build(), reason, unblockCondition);
  }

  @Override
  public boolean await(
      Duration timeout, TimerOptions options, String reason, Supplier<Boolean> unblockCondition) {
    boolean cancelTimerOnCondition =
        replayContext.tryUseSdkFlag(SdkFlag.CANCEL_AWAIT_TIMER_ON_CONDITION);

    if (cancelTimerOnCondition) {
      // If condition is already satisfied, skip creating timer
      if (unblockCondition.get()) {
        return true;
      }
      // Create timer in a cancellation scope so we can cancel it when condition is satisfied
      CompletablePromise<Void> timer = Workflow.newPromise();
      CancellationScope timerScope =
          Workflow.newCancellationScope(() -> timer.completeFrom(newTimer(timeout, options)));
      timerScope.run();

      WorkflowThread.await(reason, () -> (timer.isCompleted() || unblockCondition.get()));

      boolean conditionSatisfied = !timer.isCompleted();
      if (conditionSatisfied) {
        timerScope.cancel("await condition resolved");
      }
      return conditionSatisfied;
    } else {
      // Old behavior: timer is not cancelled when condition is satisfied
      Promise<Void> timer = newTimer(timeout, options);
      WorkflowThread.await(reason, () -> (timer.isCompleted() || unblockCondition.get()));
      return !timer.isCompleted();
    }
  }

  @Override
  public void await(String reason, Supplier<Boolean> unblockCondition) {
    WorkflowThread.await(reason, unblockCondition);
  }

  @SuppressWarnings("deprecation")
  @Override
  public void continueAsNew(ContinueAsNewInput input) {
    ContinueAsNewWorkflowExecutionCommandAttributes.Builder attributes =
        ContinueAsNewWorkflowExecutionCommandAttributes.newBuilder();
    String workflowType = input.getWorkflowType();
    if (workflowType != null) {
      attributes.setWorkflowType(WorkflowType.newBuilder().setName(workflowType));
    }
    @Nullable ContinueAsNewOptions options = input.getOptions();
    if (options != null) {
      if (options.getWorkflowRunTimeout() != null) {
        attributes.setWorkflowRunTimeout(
            ProtobufTimeUtils.toProtoDuration(options.getWorkflowRunTimeout()));
      }
      if (options.getWorkflowTaskTimeout() != null) {
        attributes.setWorkflowTaskTimeout(
            ProtobufTimeUtils.toProtoDuration(options.getWorkflowTaskTimeout()));
      }
      if (options.getBackoffStartInterval() != null) {
        attributes.setBackoffStartInterval(
            ProtobufTimeUtils.toProtoDuration(options.getBackoffStartInterval()));
      }
      if (options.getTaskQueue() != null && !options.getTaskQueue().isEmpty()) {
        attributes.setTaskQueue(TaskQueue.newBuilder().setName(options.getTaskQueue()));
      }
      if (options.getRetryOptions() != null) {
        attributes.setRetryPolicy(toRetryPolicy(options.getRetryOptions()));
      } else if (replayContext.getRetryOptions() != null) {
        attributes.setRetryPolicy(toRetryPolicy(replayContext.getRetryOptions()));
      }
      Map<String, Object> searchAttributes = options.getSearchAttributes();
      if (searchAttributes != null && !searchAttributes.isEmpty()) {
        if (options.getTypedSearchAttributes() != null) {
          throw new IllegalArgumentException(
              "Cannot have typed search attributes and search attributes");
        }
        attributes.setSearchAttributes(SearchAttributesUtil.encode(searchAttributes));
      } else if (options.getTypedSearchAttributes() != null
          && options.getTypedSearchAttributes().size() > 0) {
        attributes.setSearchAttributes(
            SearchAttributesUtil.encodeTyped(options.getTypedSearchAttributes()));
      } else if (options.getTypedSearchAttributes() == null && searchAttributes == null) {
        // Carry over existing search attributes if none are specified.
        SearchAttributes existing = replayContext.getSearchAttributes();
        if (existing != null && !existing.getIndexedFieldsMap().isEmpty()) {
          attributes.setSearchAttributes(existing);
        }
      }
      Map<String, Object> memo = options.getMemo();
      if (memo != null) {
        attributes.setMemo(
            Memo.newBuilder()
                .putAllFields(intoPayloadMap(dataConverterWithCurrentWorkflowContext, memo)));
      }
      if (options.getVersioningIntent() != null) {
        attributes.setInheritBuildId(
            options
                .getVersioningIntent()
                .determineUseCompatibleFlag(
                    replayContext.getTaskQueue().equals(options.getTaskQueue())));
      }
      if (options.getInitialVersioningBehavior() != null) {
        switch (options.getInitialVersioningBehavior()) {
          case AUTO_UPGRADE:
            attributes.setInitialVersioningBehavior(
                io.temporal.api.enums.v1.ContinueAsNewVersioningBehavior
                    .CONTINUE_AS_NEW_VERSIONING_BEHAVIOR_AUTO_UPGRADE);
            break;
          case USE_RAMPING_VERSION:
            attributes.setInitialVersioningBehavior(
                io.temporal.api.enums.v1.ContinueAsNewVersioningBehavior
                    .CONTINUE_AS_NEW_VERSIONING_BEHAVIOR_USE_RAMPING_VERSION);
            break;
        }
      }
    }

    if (options == null && replayContext.getRetryOptions() != null) {
      // Have to copy certain options as server doesn't copy them.
      attributes.setRetryPolicy(toRetryPolicy(replayContext.getRetryOptions()));
    }

    if (options == null && replayContext.getSearchAttributes() != null) {
      // Carry over existing search attributes if none are specified.
      SearchAttributes existing = replayContext.getSearchAttributes();
      if (existing != null && !existing.getIndexedFieldsMap().isEmpty()) {
        attributes.setSearchAttributes(existing);
      }
    }

    List<ContextPropagator> propagators =
        options != null && options.getContextPropagators() != null
            ? options.getContextPropagators()
            : this.contextPropagators;
    io.temporal.api.common.v1.Header grpcHeader =
        toHeaderGrpc(
            input.getHeader(),
            HeaderUtils.fromContextPropagators(propagators),
            HeaderUtils.withContext(
                headerCodec,
                new WorkflowSerializationContext(namespace, workflowExecution.getWorkflowId())));
    attributes.setHeader(grpcHeader);

    Optional<Payloads> payloads =
        dataConverterWithCurrentWorkflowContext.toPayloads(input.getArgs());
    payloads.ifPresent(attributes::setInput);

    replayContext.continueAsNewOnCompletion(
        new ContinueAsNewWorkflowParameters(
            attributes.build(),
            eventGroupMarkers(
                options != null ? options.getEventGroups() : Collections.emptyList())));
    WorkflowThread.exit();
  }

  @Override
  public CancelWorkflowOutput cancelWorkflow(CancelWorkflowInput input) {
    CompletablePromise<Void> result = Workflow.newPromise();
    replayContext.requestCancelExternalWorkflowExecution(
        input.getExecution(),
        input.getOptions().getReason(),
        eventGroupMarkers(input.getOptions().getEventGroups()),
        (r, exception) -> {
          if (exception == null) {
            result.complete(null);
          } else {
            result.completeExceptionally(exception);
          }
        });
    return new CancelWorkflowOutput(result);
  }

  @Override
  public Scope getMetricsScope() {
    return replayContext.getMetricsScope();
  }

  public boolean isLoggingEnabledInReplay() {
    return replayContext.getEnableLoggingInReplay();
  }

  @Override
  public void upsertSearchAttributes(Map<String, ?> searchAttributes) {
    Preconditions.checkArgument(searchAttributes != null, "null search attributes");
    Preconditions.checkArgument(!searchAttributes.isEmpty(), "empty search attributes");
    SearchAttributes attr = SearchAttributesUtil.encode(searchAttributes);
    replayContext.upsertSearchAttributes(attr, eventGroupMarkers(Collections.emptyList()));
  }

  @Override
  public void upsertTypedSearchAttributes(SearchAttributeUpdate<?>... searchAttributeUpdates) {
    upsertTypedSearchAttributes(
        UpsertSearchAttributesOptions.getDefaultInstance(), searchAttributeUpdates);
  }

  @Override
  public void upsertTypedSearchAttributes(
      UpsertSearchAttributesOptions options, SearchAttributeUpdate<?>... searchAttributeUpdates) {
    SearchAttributes attr = SearchAttributesUtil.encodeTypedUpdates(searchAttributeUpdates);
    replayContext.upsertSearchAttributes(attr, eventGroupMarkers(options.getEventGroups()));
  }

  @Override
  public void upsertMemo(Map<String, Object> memo) {
    upsertMemo(memo, UpsertMemoOptions.getDefaultInstance());
  }

  @Override
  public void upsertMemo(Map<String, Object> memo, UpsertMemoOptions options) {
    Preconditions.checkArgument(memo != null, "null memo");
    Preconditions.checkArgument(!memo.isEmpty(), "empty memo");
    replayContext.upsertMemo(
        Memo.newBuilder()
            .putAllFields(intoPayloadMap(dataConverterWithCurrentWorkflowContext, memo))
            .build(),
        eventGroupMarkers(options.getEventGroups()));
  }

  @Nonnull
  public Object newWorkflowMethodThreadIntercepted(Runnable runnable, @Nullable String name) {
    return runner.newWorkflowThread(runnable, false, name);
  }

  @Nonnull
  public Object newWorkflowCallbackThreadIntercepted(Runnable runnable, @Nullable String name) {
    return runner.newCallbackThread(runnable, name);
  }

  @Override
  public Object newChildThread(Runnable runnable, boolean detached, String name) {
    return runner.newWorkflowThread(runnable, detached, name);
  }

  @Override
  public long currentTimeMillis() {
    return replayContext.currentTimeMillis();
  }

  /**
   * This WorkflowInboundCallsInterceptor is used during creation of the initial root workflow
   * thread and should be replaced with another specific implementation during initialization stage
   * {@code workflow.initialize()} performed inside the workflow root thread.
   *
   * @see SyncWorkflow#start(HistoryEvent, ReplayWorkflowContext)
   */
  private static final class InitialWorkflowInboundCallsInterceptor
      extends BaseRootWorkflowInboundCallsInterceptor {

    public InitialWorkflowInboundCallsInterceptor(SyncWorkflowContext workflowContext) {
      super(workflowContext);
    }

    @Override
    public WorkflowOutput execute(WorkflowInput input) {
      throw new UnsupportedOperationException(
          "SyncWorkflowContext should be initialized with a non-initial WorkflowInboundCallsInterceptor "
              + "before #execute can be called");
    }
  }

  @Nonnull
  @Override
  public WorkflowImplementationOptions getWorkflowImplementationOptions() {
    return workflowImplementationOptions;
  }

  @Override
  public Failure mapWorkflowExceptionToFailure(Throwable failure) {
    return getDataConverterForResult().exceptionToFailure(failure);
  }

  /**
   * The data converter for an update's result, failure and rejection, which are returned to the
   * update's caller: the Nexus context of the Nexus operation handler that sent the update, if it
   * was sent by one, otherwise the workflow context. Unlike {@link #getDataConverterForResult},
   * this doesn't depend on how the workflow was started, because the outcome belongs to the update
   * rather than closing the workflow. The update's arguments always use the workflow context.
   */
  DataConverter getDataConverterForUpdateOutcome(
      @Nullable NexusSerializationContext nexusSerializationContext) {
    return nexusSerializationContext != null
        ? dataConverter.withContext(nexusSerializationContext)
        : dataConverterWithCurrentWorkflowContext;
  }

  @Nullable
  @Override
  public <R> R getLastCompletionResult(Class<R> resultClass, Type resultType) {
    return dataConverterWithCurrentWorkflowContext.fromPayloads(
        0, Optional.ofNullable(replayContext.getLastCompletionResult()), resultClass, resultType);
  }

  @Override
  public List<ContextPropagator> getContextPropagators() {
    return contextPropagators;
  }

  Header headerWithCodec(io.temporal.api.common.v1.Header header) {
    return new Header(
        header,
        HeaderUtils.withContext(
            headerCodec,
            new WorkflowSerializationContext(namespace, workflowExecution.getWorkflowId())));
  }

  @Override
  public Map<String, Object> getPropagatedContexts() {
    if (contextPropagators == null || contextPropagators.isEmpty()) {
      return new HashMap<>();
    }

    Map<String, Object> contextData = new HashMap<>();
    Header header =
        headerWithCodec(
            io.temporal.api.common.v1.Header.newBuilder()
                .putAllFields(replayContext.getHeader())
                .build());
    for (ContextPropagator propagator : contextPropagators) {
      Map<String, Payload> headerData =
          propagator.encodeHeaders()
              ? header.getCodecDecodedValues()
              : new HashMap<>(header.getValues());
      contextData.put(propagator.getName(), propagator.deserializeContext(headerData));
    }

    return contextData;
  }

  @Override
  public VersioningBehavior getVersioningBehavior() {
    return workflowDefinition.getVersioningBehavior();
  }

  public void setCurrentUpdateInfo(UpdateInfo updateInfo) {
    currentUpdateInfo.set(updateInfo);
  }

  public void setCurrentDetails(String details) {
    currentDetails = details;
  }

  @Nullable
  public Object getInstance() {
    return workflowDefinition.getInstance();
  }

  @Nullable
  public String getCurrentDetails() {
    return currentDetails;
  }

  public Optional<UpdateInfo> getCurrentUpdateInfo() {
    return Optional.ofNullable(currentUpdateInfo.get());
  }

  private List<EventGroupMarker> eventGroupMarkers(List<EventGroup> directGroups) {
    return EventGroupScope.current()
        .toMarkers(directGroups, dataConverterWithCurrentWorkflowContext);
  }

  /** Simple wrapper over a failure just to allow completing the CompletablePromise as a failure */
  private static class FailureWrapperException extends RuntimeException {
    private final Failure failure;

    public FailureWrapperException(Failure failure) {
      this.failure = failure;
    }

    public Failure getFailure() {
      return failure;
    }
  }
}
