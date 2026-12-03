package io.temporal.internal.client;

import static io.temporal.internal.common.RetryOptionsUtils.toRetryPolicy;
import static io.temporal.internal.common.WorkflowExecutionUtils.makeUserMetaData;

import com.google.common.base.Strings;
import com.google.common.collect.Iterators;
import com.google.protobuf.FieldMask;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.api.activity.v1.ActivityExecutionOutcome;
import io.temporal.api.activity.v1.ActivityOptions;
import io.temporal.api.common.v1.ActivityType;
import io.temporal.api.common.v1.Callback;
import io.temporal.api.common.v1.Link;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.errordetails.v1.ActivityExecutionAlreadyStartedFailure;
import io.temporal.api.nexus.v1.PropagatedSerializationContext;
import io.temporal.api.sdk.v1.UserMetadata;
import io.temporal.api.taskqueue.v1.TaskQueue;
import io.temporal.api.workflowservice.v1.*;
import io.temporal.client.*;
import io.temporal.client.ActivityOptionsUpdate;
import io.temporal.common.CancellationToken;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.interceptors.ActivityClientCallsInterceptor;
import io.temporal.internal.client.external.GenericWorkflowClient;
import io.temporal.internal.common.HeaderUtils;
import io.temporal.internal.common.InternalUtils;
import io.temporal.internal.common.ProtoConverters;
import io.temporal.internal.common.ProtobufTimeUtils;
import io.temporal.internal.common.SearchAttributesUtil;
import io.temporal.internal.nexus.CurrentNexusOperationContext;
import io.temporal.internal.nexus.InternalNexusOperationContext;
import io.temporal.internal.nexus.NexusOperationMetadata;
import io.temporal.internal.nexus.PropagatedNexusSerializationContext;
import io.temporal.internal.payload.storage.ExternalStorageDataConverter;
import io.temporal.internal.payload.storage.ExternalStorageOperations;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.context.ActivitySerializationContext;
import io.temporal.payload.context.SerializationContext;
import io.temporal.payload.storage.StorageDriverActivityInfo;
import io.temporal.serviceclient.StatusUtils;
import java.lang.reflect.Type;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.stream.StreamSupport;
import javax.annotation.Nullable;

/**
 * Terminus of the activity interceptor chain. Implements all activity RPCs against the Temporal
 * service.
 */
public class RootActivityClientInvoker implements ActivityClientCallsInterceptor {

  private final GenericWorkflowClient genericClient;
  private final String namespace;
  private final String identity;
  private final ExternalStorageDataConverter dataConverter;
  private final @Nullable ExternalStorageRunner externalStorage;
  private final @Nullable PayloadCodec headerCodec;

  public RootActivityClientInvoker(
      GenericWorkflowClient genericClient,
      String namespace,
      String identity,
      DataConverter dataConverter) {
    this(genericClient, namespace, identity, dataConverter, null);
  }

  public RootActivityClientInvoker(
      GenericWorkflowClient genericClient,
      String namespace,
      String identity,
      DataConverter dataConverter,
      @Nullable ExternalStorageRunner externalStorage) {
    this.genericClient = genericClient;
    this.namespace = namespace;
    this.identity = identity;
    // Activity reads must reject storage references even when no driver is configured.
    this.dataConverter = ClientDataConverterFactory.withStorage(dataConverter, externalStorage);
    this.externalStorage = externalStorage;
    this.headerCodec = HeaderUtils.resolveHeaderCodec(dataConverter);
  }

  @Override
  public StartActivityOutput startActivity(StartActivityInput input) {
    StartActivityOptions options = input.getOptions();
    if (Strings.isNullOrEmpty(options.getTaskQueue())) {
      throw new IllegalArgumentException("taskQueue must not be null or empty");
    }
    // An activity started from a Nexus operation handler returns its result and failure to the
    // Nexus caller, so they are serialized with the handler's Nexus context. It is sent with the
    // request so the server can propagate it to the activity worker and to clients reading the
    // result. The input and user metadata keep the activity context.
    @Nullable
    PropagatedSerializationContext propagatedNexusSerializationContext =
        PropagatedNexusSerializationContext.current();
    StorageDriverActivityInfo storageTarget =
        new StorageDriverActivityInfo(
            namespace,
            Strings.emptyToNull(options.getId()),
            null,
            Strings.emptyToNull(input.getActivityType()));
    ActivitySerializationContext serializationContext =
        new ActivitySerializationContext(
            namespace, null, null, input.getActivityType(), options.getTaskQueue(), false);
    DataConverter dc =
        dataConverter.withStorageTarget(storageTarget).withContext(serializationContext);

    InternalNexusOperationContext nexusContext = CurrentNexusOperationContext.getOrNull();
    NexusOperationMetadata nexusOperationMetadata =
        nexusContext == null ? null : nexusContext.getNexusOperationMetadata();

    String requestId =
        nexusContext != null && !Strings.isNullOrEmpty(nexusContext.getRequestId())
            ? nexusContext.getRequestId()
            : UUID.randomUUID().toString();

    StartActivityExecutionRequest.Builder request =
        StartActivityExecutionRequest.newBuilder()
            .setNamespace(namespace)
            .setIdentity(identity)
            .setRequestId(requestId)
            .setActivityId(options.getId())
            .setActivityType(ActivityType.newBuilder().setName(input.getActivityType()).build())
            .setTaskQueue(TaskQueue.newBuilder().setName(options.getTaskQueue()).build())
            .setIdReusePolicy(options.getIdReusePolicy())
            .setIdConflictPolicy(options.getIdConflictPolicy());
    if (propagatedNexusSerializationContext != null) {
      request.setPropagatedNexusSerializationContext(propagatedNexusSerializationContext);
    }

    Optional<Payloads> activityInput = dc.toPayloads(input.getArgs().toArray());
    activityInput.ifPresent(request::setInput);

    if (options.getScheduleToCloseTimeout() != null) {
      request.setScheduleToCloseTimeout(
          ProtobufTimeUtils.toProtoDuration(options.getScheduleToCloseTimeout()));
    }
    if (options.getScheduleToStartTimeout() != null) {
      request.setScheduleToStartTimeout(
          ProtobufTimeUtils.toProtoDuration(options.getScheduleToStartTimeout()));
    }
    if (options.getStartToCloseTimeout() != null) {
      request.setStartToCloseTimeout(
          ProtobufTimeUtils.toProtoDuration(options.getStartToCloseTimeout()));
    }
    if (options.getHeartbeatTimeout() != null) {
      request.setHeartbeatTimeout(ProtobufTimeUtils.toProtoDuration(options.getHeartbeatTimeout()));
    }
    if (options.getRetryOptions() != null) {
      request.setRetryPolicy(toRetryPolicy(options.getRetryOptions()));
    }
    if (options.getTypedSearchAttributes() != null
        && options.getTypedSearchAttributes().size() > 0) {
      request.setSearchAttributes(
          SearchAttributesUtil.encodeTyped(options.getTypedSearchAttributes()));
    }
    if (options.getSummary() != null || options.getStaticDetails() != null) {
      UserMetadata userMetadata =
          makeUserMetaData(options.getSummary(), options.getStaticDetails(), dc);
      if (userMetadata != null) {
        request.setUserMetadata(userMetadata);
      }
    }
    if (options.getPriority() != null) {
      request.setPriority(ProtoConverters.toProto(options.getPriority()));
    }
    if (options.getStartDelay() != null) {
      request.setStartDelay(ProtobufTimeUtils.toProtoDuration(options.getStartDelay()));
    }

    PayloadCodec contextHeaderCodec = HeaderUtils.withContext(headerCodec, serializationContext);
    io.temporal.api.common.v1.Header.Builder grpcHeader =
        HeaderUtils.toHeaderGrpc(input.getHeader(), null, contextHeaderCodec).toBuilder();
    if (externalStorage != null && grpcHeader.getFieldsCount() > 0) {
      ExternalStorageOperations.store(
          externalStorage,
          grpcHeader,
          storageTarget,
          null,
          contextHeaderCodec,
          CancellationToken.none());
    }
    request.setHeader(grpcHeader);

    List<Link> protoLinks = Collections.emptyList();
    if (nexusContext != null) {
      // Propagate the inbound Nexus request ID and links to every activity start on the
      // operation-handler thread, including starts through a raw ActivityClient.
      // Completion callbacks remain limited to the metadata-backed start because only it
      // completes the Nexus operation.
      protoLinks = nexusContext.getRequestLinks();
      request.addAllLinks(protoLinks);
    }

    boolean willAttachCompletionCallback =
        nexusOperationMetadata != null
            && !Strings.isNullOrEmpty(nexusOperationMetadata.callbackUrl);
    if (!protoLinks.isEmpty() || willAttachCompletionCallback) {
      // The server rejects attach_request_id unless the request also carries at least one link
      // or completion callback to attach on conflict.
      request.setOnConflictOptions(
          io.temporal.api.common.v1.OnConflictOptions.newBuilder()
              .setAttachRequestId(true)
              .setAttachLinks(!protoLinks.isEmpty())
              .setAttachCompletionCallbacks(willAttachCompletionCallback));
    }

    if (nexusOperationMetadata != null) {
      // Generate the operation token from the user-supplied activity ID and namespace so the
      // dual OPERATION_ID + OPERATION_TOKEN headers can be injected before the start RPC fires.
      try {
        nexusOperationMetadata.operationToken =
            io.temporal.internal.nexus.OperationTokenUtil.generateActivityExecutionOperationToken(
                options.getId(), namespace);
      } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
        throw new io.nexusrpc.handler.HandlerException(
            io.nexusrpc.handler.HandlerException.ErrorType.BAD_REQUEST,
            "failed to generate activity operation token",
            e);
      }
      if (willAttachCompletionCallback) {
        Callback cb =
            InternalUtils.buildNexusCallback(
                nexusOperationMetadata.callbackUrl,
                nexusOperationMetadata.callbackHeaders,
                nexusOperationMetadata.operationToken,
                protoLinks);
        request.addCompletionCallbacks(cb);
      }
    }

    StartActivityExecutionResponse response;
    try {
      response = genericClient.startActivity(request.build());
    } catch (StatusRuntimeException e) {
      if (e.getStatus().getCode() == Status.Code.ALREADY_EXISTS) {
        ActivityExecutionAlreadyStartedFailure detail =
            StatusUtils.getFailure(e, ActivityExecutionAlreadyStartedFailure.class);
        if (detail != null) {
          String runId = detail.getRunId().isEmpty() ? null : detail.getRunId();
          throw new ActivityAlreadyStartedException(
              options.getId(), input.getActivityType(), runId, e);
        }
      }
      throw e;
    }

    if (nexusContext != null && response.hasLink()) {
      nexusContext.addResponseLink(response.getLink());
    }

    String runId = response.getRunId().isEmpty() ? null : response.getRunId();
    return new StartActivityOutput(options.getId(), runId);
  }

  @Override
  public <R> GetActivityResultOutput<R> getActivityResult(GetActivityResultInput<R> input)
      throws TimeoutException {
    Deadline deadline = Deadline.after(input.getTimeout(), input.getTimeoutUnit());

    while (true) {
      PollActivityExecutionRequest.Builder pollRequest =
          PollActivityExecutionRequest.newBuilder()
              .setNamespace(namespace)
              .setActivityId(input.getActivityId());
      if (input.getRunId() != null) {
        pollRequest.setRunId(input.getRunId());
      }

      PollActivityExecutionResponse pollResponse;
      try {
        pollResponse = genericClient.pollActivity(pollRequest.build(), deadline);
      } catch (StatusRuntimeException e) {
        if (deadline.isExpired() && Status.Code.DEADLINE_EXCEEDED.equals(e.getStatus().getCode())) {
          throw new TimeoutException(
              "Activity did not complete within timeout: activityId='"
                  + input.getActivityId()
                  + "'");
        }
        throw e;
      }

      if (!pollResponse.hasOutcome()) {
        if (Thread.currentThread().isInterrupted()) {
          throw new ActivityFailedException(
              "Interrupted while waiting for activity result for activityId='"
                  + input.getActivityId()
                  + "'",
              input.getActivityId(),
              input.getRunId(),
              new InterruptedException());
        }
        continue;
      }

      DataConverter dc = resultDataConverter(pollResponse);
      ActivityExecutionOutcome outcome = pollResponse.getOutcome();
      switch (outcome.getValueCase()) {
        case RESULT:
          Type resultType =
              input.getResultType() != null ? input.getResultType() : input.getResultClass();
          @SuppressWarnings("unchecked")
          R result =
              (R)
                  dc.fromPayloads(
                      0,
                      outcome.hasResult() ? Optional.of(outcome.getResult()) : Optional.empty(),
                      input.getResultClass(),
                      resultType);
          return new GetActivityResultOutput<>(result);
        case FAILURE:
          throw new ActivityFailedException(
              "Activity failed: activityId='" + input.getActivityId() + "'",
              input.getActivityId(),
              input.getRunId(),
              dc.failureToException(outcome.getFailure()));
        default:
          throw new ActivityFailedException(
              "Activity completed with unexpected outcome '"
                  + outcome.getValueCase()
                  + "' for activityId='"
                  + input.getActivityId()
                  + "'",
              input.getActivityId(),
              input.getRunId(),
              null);
      }
    }
  }

  @Override
  public <R> CompletableFuture<GetActivityResultOutput<R>> getActivityResultAsync(
      GetActivityResultInput<R> input) {
    Deadline deadline = Deadline.after(input.getTimeout(), input.getTimeoutUnit());
    return pollActivityUntilOutcome(input, deadline)
        .handle(
            (response, e) -> {
              if (e == null) {
                return decodeOutcome(response.getOutcome(), input, resultDataConverter(response));
              }
              throw handleAsyncException(e, deadline, input.getActivityId());
            });
  }

  private CompletableFuture<PollActivityExecutionResponse> pollActivityUntilOutcome(
      GetActivityResultInput<?> input, Deadline deadline) {
    PollActivityExecutionRequest.Builder pollRequest =
        PollActivityExecutionRequest.newBuilder()
            .setNamespace(namespace)
            .setActivityId(input.getActivityId());
    if (input.getRunId() != null) {
      pollRequest.setRunId(input.getRunId());
    }
    return genericClient
        .pollActivityAsync(pollRequest.build(), deadline)
        .thenComposeAsync(
            response -> {
              if (!response.hasOutcome()) {
                return pollActivityUntilOutcome(input, deadline);
              }
              return CompletableFuture.completedFuture(response);
            });
  }

  private static CompletionException handleAsyncException(
      Throwable e, Deadline deadline, String activityId) {
    Throwable cause = e instanceof CompletionException ? e.getCause() : e;
    if (deadline.isExpired()
        && cause instanceof StatusRuntimeException
        && Status.Code.DEADLINE_EXCEEDED.equals(
            ((StatusRuntimeException) cause).getStatus().getCode())) {
      return new CompletionException(
          new TimeoutException(
              "Activity did not complete within timeout: activityId='" + activityId + "'"));
    }
    return e instanceof CompletionException ? (CompletionException) e : new CompletionException(e);
  }

  private <R> GetActivityResultOutput<R> decodeOutcome(
      ActivityExecutionOutcome outcome, GetActivityResultInput<R> input, DataConverter dc) {
    switch (outcome.getValueCase()) {
      case RESULT:
        Type resultType =
            input.getResultType() != null ? input.getResultType() : input.getResultClass();
        @SuppressWarnings("unchecked")
        R result =
            (R)
                dc.fromPayloads(
                    0,
                    outcome.hasResult() ? Optional.of(outcome.getResult()) : Optional.empty(),
                    input.getResultClass(),
                    resultType);
        return new GetActivityResultOutput<>(result);
      case FAILURE:
        throw new java.util.concurrent.CompletionException(
            new ActivityFailedException(
                "Activity failed: activityId='" + input.getActivityId() + "'",
                input.getActivityId(),
                input.getRunId(),
                dc.failureToException(outcome.getFailure())));
      default:
        throw new java.util.concurrent.CompletionException(
            new ActivityFailedException(
                "Activity completed with unexpected outcome '"
                    + outcome.getValueCase()
                    + "' for activityId='"
                    + input.getActivityId()
                    + "'",
                input.getActivityId(),
                input.getRunId(),
                null));
    }
  }

  /**
   * The data converter for the result or failure in a poll response. An activity started from a
   * Nexus operation handler uses the handler's Nexus context, which the server returns with the
   * response; other activities use an activity context.
   */
  private DataConverter resultDataConverter(PollActivityExecutionResponse response) {
    SerializationContext context =
        response.hasPropagatedNexusSerializationContext()
            ? PropagatedNexusSerializationContext.fromProto(
                response.getPropagatedNexusSerializationContext())
            // Currently, result doesn't have access to activity type and serialization context
            // doesn't hold activity ID.
            : new ActivitySerializationContext(namespace, null, null, null, null, false);
    return dataConverter.withContext(context);
  }

  @Override
  public DescribeActivityOutput describeActivity(DescribeActivityInput input) {
    DescribeActivityExecutionRequest.Builder req =
        DescribeActivityExecutionRequest.newBuilder()
            .setNamespace(namespace)
            .setActivityId(input.getId())
            .setIncludeInput(input.getOptions().isIncludeInput())
            .setIncludeOutcome(input.getOptions().isIncludeOutcome())
            .setIncludeHeartbeatDetails(input.getOptions().isIncludeHeartbeatDetails())
            .setIncludeLastFailure(input.getOptions().isIncludeLastFailure());
    if (input.getRunId() != null) {
      req.setRunId(input.getRunId());
    }
    DescribeActivityExecutionResponse response = genericClient.describeActivity(req.build());
    return new DescribeActivityOutput(
        new ActivityExecutionDescription(response, dataConverter, namespace));
  }

  @Override
  public CancelActivityOutput cancelActivity(CancelActivityInput input) {
    RequestCancelActivityExecutionRequest.Builder req =
        RequestCancelActivityExecutionRequest.newBuilder()
            .setNamespace(namespace)
            .setIdentity(identity)
            .setRequestId(UUID.randomUUID().toString())
            .setActivityId(input.getId());
    if (input.getRunId() != null) {
      req.setRunId(input.getRunId());
    }
    if (input.getReason() != null) {
      req.setReason(input.getReason());
    }
    genericClient.cancelActivity(req.build());
    return new CancelActivityOutput();
  }

  @Override
  public TerminateActivityOutput terminateActivity(TerminateActivityInput input) {
    TerminateActivityExecutionRequest.Builder req =
        TerminateActivityExecutionRequest.newBuilder()
            .setNamespace(namespace)
            .setIdentity(identity)
            .setRequestId(UUID.randomUUID().toString())
            .setActivityId(input.getId());
    if (input.getRunId() != null) {
      req.setRunId(input.getRunId());
    }
    if (input.getReason() != null) {
      req.setReason(input.getReason());
    }
    genericClient.terminateActivity(req.build());
    return new TerminateActivityOutput();
  }

  @Override
  public PauseActivityOutput pauseActivity(PauseActivityInput input) {
    PauseActivityExecutionRequest.Builder req =
        PauseActivityExecutionRequest.newBuilder()
            .setNamespace(namespace)
            .setIdentity(identity)
            .setRequestId(UUID.randomUUID().toString())
            .setActivityId(input.getId());
    if (input.getRunId() != null) {
      req.setRunId(input.getRunId());
    }
    if (input.getOptions().getReason() != null) {
      req.setReason(input.getOptions().getReason());
    }
    genericClient.pauseActivity(req.build());
    return new PauseActivityOutput();
  }

  @Override
  public UnpauseActivityOutput unpauseActivity(UnpauseActivityInput input) {
    UnpauseActivityExecutionRequest.Builder req =
        UnpauseActivityExecutionRequest.newBuilder()
            .setNamespace(namespace)
            .setIdentity(identity)
            .setActivityId(input.getId())
            .setRequestId(UUID.randomUUID().toString());
    if (input.getRunId() != null) {
      req.setRunId(input.getRunId());
    }
    if (input.getOptions().getReason() != null) {
      req.setReason(input.getOptions().getReason());
    }
    if (input.getOptions().getJitter() != null) {
      req.setJitter(ProtobufTimeUtils.toProtoDuration(input.getOptions().getJitter()));
    }
    genericClient.unpauseActivity(req.build());
    return new UnpauseActivityOutput();
  }

  @Override
  public UpdateActivityOptionsOutput updateActivityOptions(UpdateActivityOptionsInput input) {
    UpdateActivityExecutionOptionsRequest.Builder req =
        UpdateActivityExecutionOptionsRequest.newBuilder()
            .setNamespace(namespace)
            .setIdentity(identity)
            .setActivityId(input.getId())
            .setRequestId(UUID.randomUUID().toString());
    if (input.getRunId() != null) {
      req.setRunId(input.getRunId());
    }
    if (input.isRestoreOriginal()) {
      req.setRestoreOriginal(true);
    } else {
      // The handle rejects a repeated option, but an interceptor could still add one.
      ActivityOptions.Builder activityOptions = ActivityOptions.newBuilder();
      FieldMask.Builder updateMask = FieldMask.newBuilder();
      Set<String> seen = new HashSet<>();
      for (ActivityOptionsUpdate<?> update : input.getUpdates()) {
        String path = update.getKey().getPath();
        if (!seen.add(path)) {
          throw new IllegalArgumentException(
              "updateActivityOptions received more than one update for " + path);
        }
        updateMask.addPaths(path);
        update.applyTo(activityOptions);
      }
      req.setActivityOptions(activityOptions.build()).setUpdateMask(updateMask.build());
    }
    UpdateActivityExecutionOptionsResponse response =
        genericClient.updateActivityOptions(req.build());
    return new UpdateActivityOptionsOutput(
        new ActivityExecutionOptions(response.getActivityOptions()));
  }

  @Override
  public ListActivitiesOutput listActivities(ListActivitiesInput input) {
    ListActivityExecutionIterator iterator =
        new ListActivityExecutionIterator(input.getQuery(), namespace, genericClient);
    iterator.init();
    Iterator<ActivityExecutionMetadata> wrappedIterator =
        Iterators.transform(iterator, ActivityExecutionMetadata::fromListInfo);

    final int CHARACTERISTICS = Spliterator.ORDERED | Spliterator.NONNULL | Spliterator.IMMUTABLE;
    return new ListActivitiesOutput(
        StreamSupport.stream(
            Spliterators.spliteratorUnknownSize(wrappedIterator, CHARACTERISTICS), false));
  }

  @Override
  public CountActivitiesOutput countActivities(CountActivitiesInput input) {
    CountActivityExecutionsRequest.Builder req =
        CountActivityExecutionsRequest.newBuilder().setNamespace(namespace);
    if (input.getQuery() != null) {
      req.setQuery(input.getQuery());
    }
    CountActivityExecutionsResponse resp = genericClient.countActivities(req.build());
    return new CountActivitiesOutput(new ActivityExecutionCount(resp));
  }
}
