package io.temporal.internal.client;

import static io.temporal.api.workflowservice.v1.ExecuteMultiOperationResponse.Response.ResponseCase.START_WORKFLOW;
import static io.temporal.api.workflowservice.v1.ExecuteMultiOperationResponse.Response.ResponseCase.UPDATE_WORKFLOW;
import static io.temporal.internal.common.HeaderUtils.intoPayloadMap;
import static io.temporal.internal.common.WorkflowExecutionUtils.makeUserMetaData;

import com.google.common.base.Strings;
import com.google.common.collect.Iterators;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.api.common.v1.*;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.enums.v1.QueryRejectCondition;
import io.temporal.api.enums.v1.UpdateWorkflowExecutionLifecycleStage;
import io.temporal.api.enums.v1.WorkflowExecutionStatus;
import io.temporal.api.errordetails.v1.MultiOperationExecutionFailure;
import io.temporal.api.failure.v1.MultiOperationExecutionAborted;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.nexus.v1.PropagatedSerializationContext;
import io.temporal.api.query.v1.WorkflowQuery;
import io.temporal.api.sdk.v1.UserMetadata;
import io.temporal.api.update.v1.*;
import io.temporal.api.workflowservice.v1.*;
import io.temporal.client.*;
import io.temporal.common.CancellationToken;
import io.temporal.common.context.ContextPropagator;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.interceptors.WorkflowClientCallsInterceptor;
import io.temporal.internal.client.external.GenericWorkflowClient;
import io.temporal.internal.common.HeaderUtils;
import io.temporal.internal.common.InternalUtils;
import io.temporal.internal.common.WorkflowExecutionUtils;
import io.temporal.internal.nexus.CurrentNexusOperationContext;
import io.temporal.internal.nexus.InternalNexusOperationContext;
import io.temporal.internal.nexus.NexusOperationMetadata;
import io.temporal.internal.nexus.OperationTokenUtil;
import io.temporal.internal.nexus.PropagatedNexusSerializationContext;
import io.temporal.internal.payload.storage.ExternalStorageOperations;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.worker.WorkerVersioningProtoUtils;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.context.WorkflowSerializationContext;
import io.temporal.payload.storage.StorageDriverWorkflowInfo;
import io.temporal.serviceclient.StatusUtils;
import io.temporal.worker.WorkflowTaskDispatchHandle;
import java.lang.reflect.Type;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.StreamSupport;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class RootWorkflowClientInvoker implements WorkflowClientCallsInterceptor {
  private static final Logger log = LoggerFactory.getLogger(RootWorkflowClientInvoker.class);
  private static final long POLL_UPDATE_TIMEOUT_S = 60L;

  private final GenericWorkflowClient genericClient;
  private final String namespace;
  private final String identity;
  private final QueryRejectCondition queryRejectCondition;
  private final EagerWorkflowTaskDispatcher eagerWorkflowTaskDispatcher;
  private final WorkflowClientRequestFactory requestsHelper;
  private final ClientDataConverterFactory converterFactory;
  private final @Nullable ExternalStorageRunner externalStorage;
  private final @Nullable PayloadCodec headerCodec;

  public RootWorkflowClientInvoker(
      GenericWorkflowClient genericClient,
      String namespace,
      String identity,
      QueryRejectCondition queryRejectCondition,
      List<ContextPropagator> contextPropagators,
      DataConverter dataConverter,
      WorkerFactoryRegistry workerFactoryRegistry) {
    this(
        genericClient,
        namespace,
        identity,
        queryRejectCondition,
        contextPropagators,
        dataConverter,
        workerFactoryRegistry,
        null);
  }

  public RootWorkflowClientInvoker(
      GenericWorkflowClient genericClient,
      String namespace,
      String identity,
      QueryRejectCondition queryRejectCondition,
      List<ContextPropagator> contextPropagators,
      DataConverter dataConverter,
      WorkerFactoryRegistry workerFactoryRegistry,
      @Nullable ExternalStorageRunner externalStorage) {
    this.converterFactory =
        new ClientDataConverterFactory(namespace, dataConverter, externalStorage);
    this.externalStorage = externalStorage;
    this.headerCodec = HeaderUtils.resolveHeaderCodec(dataConverter);
    this.genericClient = genericClient;
    this.namespace = namespace;
    this.identity = identity;
    this.queryRejectCondition = queryRejectCondition;
    this.eagerWorkflowTaskDispatcher = new EagerWorkflowTaskDispatcher(workerFactoryRegistry);
    this.requestsHelper =
        new WorkflowClientRequestFactory(namespace, identity, contextPropagators, headerCodec);
  }

  private DataConverter workflowConverter(WorkflowExecution execution) {
    return workflowConverter(execution, null);
  }

  private Header workflowHeader(
      io.temporal.common.interceptors.Header header, WorkflowExecution execution) {
    return HeaderUtils.toHeaderGrpc(header, null, workflowHeaderCodec(execution.getWorkflowId()));
  }

  private @Nullable PayloadCodec workflowHeaderCodec(String workflowId) {
    return HeaderUtils.withContext(
        headerCodec, new WorkflowSerializationContext(namespace, workflowId));
  }

  private DataConverter workflowConverter(
      WorkflowExecution execution, @Nullable String workflowType) {
    return workflowConverter(execution.getWorkflowId(), execution.getRunId(), workflowType);
  }

  private DataConverter workflowConverter(
      String workflowId, @Nullable String runId, @Nullable String workflowType) {
    return converterFactory.forWorkflow(workflowId, runId, workflowType);
  }

  /**
   * The data converter for a workflow's or an update's result and failure. A workflow or an update
   * started by a Nexus operation handler encodes them with the handler's Nexus serialization
   * context, which the server returns with them. Otherwise they use the workflow context.
   *
   * @param propagated the context returned by the server, or null if it returned none
   * @param workflowConverter the converter to use when the server returned no context
   */
  private DataConverter outcomeConverter(
      @Nullable PropagatedSerializationContext propagated,
      WorkflowExecution execution,
      DataConverter workflowConverter) {
    return propagated != null
        ? converterFactory.forWorkflow(
            PropagatedNexusSerializationContext.fromProto(propagated),
            execution.getWorkflowId(),
            execution.getRunId(),
            null)
        : workflowConverter;
  }

  private void storeHeader(
      Header.Builder header,
      String workflowId,
      @Nullable String runId,
      @Nullable String workflowType) {
    if (externalStorage == null || header.getFieldsCount() == 0) {
      return;
    }
    ExternalStorageOperations.store(
        externalStorage,
        header,
        new StorageDriverWorkflowInfo(
            namespace,
            Strings.emptyToNull(workflowId),
            Strings.emptyToNull(runId),
            Strings.emptyToNull(workflowType)),
        null,
        workflowHeaderCodec(workflowId),
        CancellationToken.none());
  }

  @Override
  public WorkflowStartOutput start(WorkflowStartInput input) {
    DataConverter dataConverterWithWorkflowContext =
        workflowConverter(input.getWorkflowId(), null, input.getWorkflowType());

    StartWorkflowExecutionRequest.Builder startRequest =
        toStartRequest(
            dataConverterWithWorkflowContext, input, PropagatedNexusSerializationContext.current());

    try (@Nullable WorkflowTaskDispatchHandle eagerDispatchHandle = obtainDispatchHandle(input)) {
      boolean requestEagerExecution = eagerDispatchHandle != null;
      startRequest.setRequestEagerExecution(requestEagerExecution);
      if (requestEagerExecution && eagerDispatchHandle.getDeploymentOptions() != null) {
        startRequest.setEagerWorkerDeploymentOptions(
            WorkerVersioningProtoUtils.deploymentOptionsToProto(
                eagerDispatchHandle.getDeploymentOptions()));
      }
      StartWorkflowExecutionResponse response = genericClient.start(startRequest.build());
      WorkflowExecution execution =
          WorkflowExecution.newBuilder()
              .setRunId(response.getRunId())
              .setWorkflowId(startRequest.getWorkflowId())
              .build();
      @Nullable
      PollWorkflowTaskQueueResponse eagerWorkflowTask =
          requestEagerExecution && response.hasEagerWorkflowTask()
              ? response.getEagerWorkflowTask()
              : null;
      if (eagerWorkflowTask != null) {
        try {
          eagerDispatchHandle.dispatch(eagerWorkflowTask);
        } catch (Exception e) {
          // Any exception here is not expected, and it's a bug.
          // But we don't allow any exception from the dispatching to disrupt the control flow here,
          // the Client needs to get the execution back to matter what.
          // Inability to dispatch a WFT creates a latency issue, but it's not a failure of the
          // start itself
          log.error(
              "[BUG] Eager Workflow Task was received from the Server, but failed to be dispatched on the local worker",
              e);
        }
      }
      // If this start is being issued from inside a Nexus operation handler, stash only the
      // forward operation->workflow link from the start response so NexusStartWorkflowHelper can
      // attach it to the WorkflowExecutionStarted event. Unlike signal/signalWithStart, start
      // deliberately does NOT add a response link here: the operation->workflow relationship is
      // already captured by the forward link, so re-adding response.getLink() as a response link
      // would duplicate it on the caller's history event. Do not "restore symmetry" by calling
      // addResponseLink here.
      if (CurrentNexusOperationContext.isNexusContext()) {
        CurrentNexusOperationContext.get().setStartWorkflowResponseLink(response.getLink());
      }
      return new WorkflowStartOutput(execution);
    }
  }

  @Override
  public WorkflowSignalOutput signal(WorkflowSignalInput input) {
    SignalWorkflowExecutionRequest.Builder request =
        SignalWorkflowExecutionRequest.newBuilder()
            .setSignalName(input.getSignalName())
            .setWorkflowExecution(input.getWorkflowExecution())
            .setIdentity(identity)
            .setNamespace(namespace)
            .setRequestId(UUID.randomUUID().toString())
            .setHeader(workflowHeader(input.getHeader(), input.getWorkflowExecution()));

    // If this signal is being issued from inside a Nexus operation handler, forward the inbound
    // Nexus task links so the SignalWorkflowExecution history event links back to the caller.
    InternalNexusOperationContext nexusContext = CurrentNexusOperationContext.getOrNull();
    if (nexusContext != null) {
      request.addAllLinks(nexusContext.getRequestLinks());
      // From a Temporal operation handler, reuse the operation's request ID so a retried Nexus task
      // dedupes against the first attempt. WorkflowStubImpl limits such signals to one per
      // invocation, since the server would drop a second one as a duplicate.
      String requestId = nexusContext.getSignalRequestId();
      if (requestId != null) {
        request.setRequestId(requestId);
      }
    }

    DataConverter dataConverterWitSignalContext = workflowConverter(input.getWorkflowExecution());

    Optional<Payloads> inputArgs = dataConverterWitSignalContext.toPayloads(input.getArguments());
    inputArgs.ifPresent(request::setInput);
    storeHeader(
        request.getHeaderBuilder(),
        input.getWorkflowExecution().getWorkflowId(),
        input.getWorkflowExecution().getRunId(),
        null);
    SignalWorkflowExecutionResponse response = genericClient.signal(request.build());
    // Server >=1.31 with EnableCHASMSignalBacklinks returns a response link pointing at the signal
    // event; older servers leave it unset. Propagate when present.
    if (nexusContext != null && response.hasLink()) {
      nexusContext.addResponseLink(response.getLink());
    }
    return new WorkflowSignalOutput();
  }

  @Override
  public WorkflowSignalWithStartOutput signalWithStart(WorkflowSignalWithStartInput input) {
    WorkflowStartInput workflowStartInput = input.getWorkflowStartInput();

    DataConverter dataConverterWithWorkflowContext =
        workflowConverter(
            workflowStartInput.getWorkflowId(), null, workflowStartInput.getWorkflowType());
    StartWorkflowExecutionRequestOrBuilder startRequest =
        toStartRequest(dataConverterWithWorkflowContext, workflowStartInput, null);

    Optional<Payloads> signalInput =
        dataConverterWithWorkflowContext.toPayloads(input.getSignalArguments());
    SignalWithStartWorkflowExecutionRequest.Builder requestBuilder =
        requestsHelper.newSignalWithStartWorkflowExecutionRequest(
            startRequest, input.getSignalName(), signalInput.orElse(null));
    // If this signalWithStart is being issued from inside a Nexus operation handler, forward
    // the inbound Nexus task links so both the WorkflowExecutionStarted and
    // WorkflowExecutionSignaled events on the callee link back to the caller.
    InternalNexusOperationContext nexusContext = CurrentNexusOperationContext.getOrNull();
    if (nexusContext != null) {
      requestBuilder.addAllLinks(nexusContext.getRequestLinks());
      // Reuse the operation's request ID, as in signal().
      String requestId = nexusContext.getSignalRequestId();
      if (requestId != null) {
        requestBuilder.setRequestId(requestId);
      }
    }
    SignalWithStartWorkflowExecutionRequest request = requestBuilder.build();
    SignalWithStartWorkflowExecutionResponse response = genericClient.signalWithStart(request);
    WorkflowExecution execution =
        WorkflowExecution.newBuilder()
            .setRunId(response.getRunId())
            .setWorkflowId(request.getWorkflowId())
            .build();
    // Server >=1.31 with EnableCHASMSignalBacklinks returns a response link pointing at the signal
    // event; older servers leave it unset. Propagate when present.
    if (nexusContext != null && response.hasSignalLink()) {
      nexusContext.addResponseLink(response.getSignalLink());
    }
    // TODO currently SignalWithStartWorkflowExecutionResponse doesn't have eagerWorkflowTask.
    //  We should wire it when it's implemented server-side.
    return new WorkflowSignalWithStartOutput(new WorkflowStartOutput(execution));
  }

  @Override
  public <R> WorkflowUpdateWithStartOutput<R> updateWithStart(
      WorkflowUpdateWithStartInput<R> input) {

    WorkflowStartInput startInput = input.getWorkflowStartInput();
    DataConverter dataConverterWithWorkflowContext =
        workflowConverter(startInput.getWorkflowId(), null, startInput.getWorkflowType());
    @Nullable
    PropagatedSerializationContext propagatedNexusSerializationContext =
        PropagatedNexusSerializationContext.current();

    StartWorkflowExecutionRequest.Builder startRequest =
        toStartRequest(
            dataConverterWithWorkflowContext, startInput, propagatedNexusSerializationContext);
    // If issued by a Nexus update-with-start operation, link the start to the caller. Callbacks go
    // only on the update, since the operation completes when the update does.
    InternalNexusOperationContext nexusContext = CurrentNexusOperationContext.getOrNull();
    NexusOperationMetadata nexusOperationMetadata =
        nexusContext == null ? null : nexusContext.getNexusOperationMetadata();
    if (nexusOperationMetadata != null) {
      if (!startRequest.hasTaskQueue()) {
        startRequest.setTaskQueue(InternalUtils.createNormalTaskQueue(nexusContext.getTaskQueue()));
      }
      // A stable ID dedupes the start on a retried Nexus task. It must differ from the update's
      // because the server records one event per request ID.
      startRequest
          .addAllLinks(nexusContext.getRequestLinks())
          .setRequestId(InternalUtils.nameUuidV5(nexusOperationMetadata.requestId + ":start"));
    }

    ExecuteMultiOperationRequest request =
        ExecuteMultiOperationRequest.newBuilder()
            .setNamespace(namespace)
            .addOperations(
                0,
                ExecuteMultiOperationRequest.Operation.newBuilder().setStartWorkflow(startRequest))
            .addOperations(
                1,
                ExecuteMultiOperationRequest.Operation.newBuilder()
                    .setUpdateWorkflow(
                        toUpdateWorkflowExecutionRequest(
                            input.getStartUpdateInput(), dataConverterWithWorkflowContext)))
            .build();

    ExecuteMultiOperationResponse response;
    StartWorkflowExecutionResponse startResponse;
    UpdateWorkflowExecutionResponse updateResponse;

    do {
      try {
        Deadline pollTimeoutDeadline = Deadline.after(POLL_UPDATE_TIMEOUT_S, TimeUnit.SECONDS);
        response = genericClient.executeMultiOperation(request, pollTimeoutDeadline);

        if (response.getResponsesCount() != request.getOperationsCount()) {
          throw new RuntimeException(
              "Server sent back an invalid response: received "
                  + response.getResponsesCount()
                  + " instead of "
                  + request.getOperationsCount()
                  + " operation responses");
        }

        ExecuteMultiOperationResponse.Response firstResponse = response.getResponses(0);
        if (firstResponse.getResponseCase() != START_WORKFLOW) {
          throw new RuntimeException(
              "Server sent back an invalid response type for StartWorkflow response");
        }
        startResponse = firstResponse.getStartWorkflow();

        ExecuteMultiOperationResponse.Response secondResponse = response.getResponses(1);
        if (secondResponse.getResponseCase() != UPDATE_WORKFLOW) {
          throw new RuntimeException(
              "Server sent back an invalid response type for UpdateWorkflow response");
        }
        updateResponse = secondResponse.getUpdateWorkflow();
      } catch (StatusRuntimeException e) {
        if (e.getStatus().getCode() == Status.Code.DEADLINE_EXCEEDED
            || e.getStatus().getCode() == Status.Code.CANCELLED) {
          throw new WorkflowUpdateTimeoutOrCancelledException(
              input.getStartUpdateInput().getWorkflowExecution(),
              input.getStartUpdateInput().getUpdateName(),
              input.getStartUpdateInput().getUpdateId(),
              e);
        }

        MultiOperationExecutionFailure failure =
            StatusUtils.getFailure(e, MultiOperationExecutionFailure.class);
        if (failure == null) {
          throw e;
        }

        if (failure.getStatusesCount() != request.getOperationsCount()) {
          throw new RuntimeException(
              "Server sent back an invalid error response: received "
                  + failure.getStatusesCount()
                  + " instead of "
                  + request.getOperationsCount()
                  + " operation errors");
        }

        MultiOperationExecutionFailure.OperationStatus startStatus = failure.getStatuses(0);
        if (startStatus.getCode() != Status.Code.OK.value()
            && (startStatus.getDetailsCount() == 0
                || !startStatus.getDetails(0).is(MultiOperationExecutionAborted.class))) {
          throw Status.fromCodeValue(startStatus.getCode())
              .withDescription(startStatus.getMessage())
              .asRuntimeException();
        }

        MultiOperationExecutionFailure.OperationStatus updateStatus = failure.getStatuses(1);
        if (updateStatus.getCode() != Status.Code.OK.value()
            && (updateStatus.getDetailsCount() == 0
                || !updateStatus.getDetails(0).is(MultiOperationExecutionAborted.class))) {
          throw Status.fromCodeValue(updateStatus.getCode())
              .withDescription(updateStatus.getMessage())
              .asRuntimeException();
        }

        throw e; // no detailed failure was found
      }
    } while (updateNotYetDurable(input.getStartUpdateInput(), updateResponse));

    recordNexusUpdateResponse(updateResponse);

    WorkflowUpdateHandle updateHandle =
        toUpdateHandle(
            input.getStartUpdateInput(), updateResponse, dataConverterWithWorkflowContext);

    WorkflowExecution execution =
        WorkflowExecution.newBuilder()
            .setRunId(startResponse.getRunId())
            .setWorkflowId(startInput.getWorkflowId())
            .build();
    return new WorkflowUpdateWithStartOutput<>(new WorkflowStartOutput(execution), updateHandle);
  }

  private StartWorkflowExecutionRequest.Builder toStartRequest(
      DataConverter dataConverterWithWorkflowContext,
      WorkflowStartInput workflowStartInput,
      @Nullable PropagatedSerializationContext propagatedNexusSerializationContext) {
    Optional<Payloads> workflowInput =
        dataConverterWithWorkflowContext.toPayloads(workflowStartInput.getArguments());

    @Nullable
    Memo memo =
        (workflowStartInput.getOptions().getMemo() != null)
            ? Memo.newBuilder()
                .putAllFields(
                    intoPayloadMap(
                        dataConverterWithWorkflowContext,
                        workflowStartInput.getOptions().getMemo()))
                .build()
            : null;

    @Nullable
    UserMetadata userMetadata =
        makeUserMetaData(
            workflowStartInput.getOptions().getStaticSummary(),
            workflowStartInput.getOptions().getStaticDetails(),
            dataConverterWithWorkflowContext);

    StartWorkflowExecutionRequest.Builder startRequest =
        requestsHelper.newStartWorkflowExecutionRequest(
            workflowStartInput.getWorkflowId(),
            workflowStartInput.getWorkflowType(),
            workflowStartInput.getHeader(),
            workflowStartInput.getOptions(),
            workflowInput.orElse(null),
            memo,
            userMetadata);
    if (propagatedNexusSerializationContext != null) {
      startRequest.setPropagatedNexusSerializationContext(propagatedNexusSerializationContext);
    }
    storeHeader(
        startRequest.getHeaderBuilder(),
        workflowStartInput.getWorkflowId(),
        null,
        workflowStartInput.getWorkflowType());
    return startRequest;
  }

  @Override
  public <R> GetResultOutput<R> getResult(GetResultInput<R> input) throws TimeoutException {
    GetWorkflowExecutionHistoryResponse closed =
        WorkflowClientLongPollHelper.getInstanceCloseEvent(
            genericClient,
            requestsHelper,
            input.getWorkflowExecution(),
            input.getTimeout(),
            input.getTimeoutUnit());
    return new GetResultOutput<>(convertClosedWorkflowResult(input, closed));
  }

  @Override
  public <R> GetResultAsyncOutput<R> getResultAsync(GetResultInput<R> input) {
    CompletableFuture<GetWorkflowExecutionHistoryResponse> closed =
        WorkflowClientLongPollAsyncHelper.getInstanceCloseEventAsync(
            genericClient,
            requestsHelper,
            input.getWorkflowExecution(),
            input.getTimeout(),
            input.getTimeoutUnit());
    return new GetResultAsyncOutput<>(closed.thenApply(c -> convertClosedWorkflowResult(input, c)));
  }

  /**
   * Decodes the result of a closed workflow, or throws the failure it closed with.
   *
   * <p>A workflow started by a Nexus operation handler encodes its result and failure with the
   * handler's Nexus serialization context, which the server returns with the history. Other
   * workflows use their own workflow context.
   */
  private <R> R convertClosedWorkflowResult(
      GetResultInput<R> input, GetWorkflowExecutionHistoryResponse closed) {
    WorkflowExecution execution = input.getWorkflowExecution();
    DataConverter dataConverter =
        outcomeConverter(
            closed.hasPropagatedNexusSerializationContext()
                ? closed.getPropagatedNexusSerializationContext()
                : null,
            execution,
            workflowConverter(execution));
    // The long poll helpers return a response whose single event is the close event.
    HistoryEvent closeEvent = closed.getHistory().getEvents(0);
    Optional<Payloads> resultValue =
        WorkflowExecutionUtils.getResultFromCloseEvent(
            execution, input.getWorkflowType(), closeEvent, dataConverter);
    return convertResultPayloads(
        resultValue, input.getResultClass(), input.getResultType(), dataConverter);
  }

  @Override
  public <R> QueryOutput<R> query(QueryInput<R> input) {
    WorkflowQuery.Builder query =
        WorkflowQuery.newBuilder()
            .setQueryType(input.getQueryType())
            .setHeader(workflowHeader(input.getHeader(), input.getWorkflowExecution()));
    DataConverter dataConverterWithWorkflowContext =
        workflowConverter(input.getWorkflowExecution());

    Optional<Payloads> inputArgs =
        dataConverterWithWorkflowContext.toPayloads(input.getArguments());
    inputArgs.ifPresent(query::setQueryArgs);
    storeHeader(
        query.getHeaderBuilder(),
        input.getWorkflowExecution().getWorkflowId(),
        input.getWorkflowExecution().getRunId(),
        null);
    QueryWorkflowRequest request =
        QueryWorkflowRequest.newBuilder()
            .setNamespace(namespace)
            .setExecution(
                WorkflowExecution.newBuilder()
                    .setWorkflowId(input.getWorkflowExecution().getWorkflowId())
                    .setRunId(input.getWorkflowExecution().getRunId()))
            .setQuery(query)
            .setQueryRejectCondition(queryRejectCondition)
            .build();

    QueryWorkflowResponse result;
    result = genericClient.query(request);

    // A query writes nothing to history, so the server returns a link to the workflow execution
    // that processed it rather than to an event. When the query is issued from inside a Nexus
    // operation handler, propagate that link so the caller's Nexus operation event points at the
    // queried workflow. Older servers leave it unset.
    if (CurrentNexusOperationContext.isNexusContext() && result.hasLink()) {
      CurrentNexusOperationContext.get().addResponseLink(result.getLink());
    }

    boolean queryRejected = result.hasQueryRejected();
    WorkflowExecutionStatus rejectStatus =
        queryRejected ? result.getQueryRejected().getStatus() : null;
    Optional<Payloads> queryResult =
        result.hasQueryResult() ? Optional.of(result.getQueryResult()) : Optional.empty();
    R resultValue =
        convertResultPayloads(
            queryResult,
            input.getResultClass(),
            input.getResultType(),
            dataConverterWithWorkflowContext);
    return new QueryOutput<>(rejectStatus, resultValue);
  }

  @Override
  public <R> WorkflowUpdateHandle<R> startUpdate(StartUpdateInput<R> input) {
    DataConverter dataConverterWithWorkflowContext =
        workflowConverter(input.getWorkflowExecution());

    UpdateWorkflowExecutionRequest updateRequest =
        toUpdateWorkflowExecutionRequest(input, dataConverterWithWorkflowContext);

    // Re-attempt the update until it is at least accepted, or passes the lifecycle stage specified
    // by the user.
    UpdateWorkflowExecutionResponse result;
    do {
      Deadline pollTimeoutDeadline = Deadline.after(POLL_UPDATE_TIMEOUT_S, TimeUnit.SECONDS);
      try {
        result = genericClient.update(updateRequest, pollTimeoutDeadline);
      } catch (StatusRuntimeException e) {
        if (e.getStatus().getCode() == Status.Code.DEADLINE_EXCEEDED
            || e.getStatus().getCode() == Status.Code.CANCELLED) {
          throw new WorkflowUpdateTimeoutOrCancelledException(
              input.getWorkflowExecution(), input.getUpdateName(), input.getUpdateId(), e);
        }
        throw e;
      }
    } while (updateNotYetDurable(input, result));

    recordNexusUpdateResponse(result);
    return toUpdateHandle(input, result, dataConverterWithWorkflowContext);
  }

  /** If triggered by a Nexus Operation, set necessary fields- link, result. */
  private static void recordNexusUpdateResponse(UpdateWorkflowExecutionResponse result) {
    if (CurrentNexusOperationContext.isNexusContext()) {
      NexusOperationMetadata nexusOperationMetadata =
          CurrentNexusOperationContext.get().getNexusOperationMetadata();
      if (nexusOperationMetadata != null) {
        if (result.hasLink()) {
          // add forward links for caller->handler
          CurrentNexusOperationContext.get().addResponseLink(result.getLink());
        }
        nexusOperationMetadata.operationCompleted = result.hasOutcome();
      }
    }
  }

  private <R> boolean updateNotYetDurable(
      StartUpdateInput<R> input, UpdateWorkflowExecutionResponse result) {
    return result.getStage().getNumber() < input.getWaitPolicy().getLifecycleStage().getNumber()
        && result.getStage().getNumber()
            < UpdateWorkflowExecutionLifecycleStage
                .UPDATE_WORKFLOW_EXECUTION_LIFECYCLE_STAGE_ACCEPTED
                .getNumber();
  }

  private <R> UpdateWorkflowExecutionRequest toUpdateWorkflowExecutionRequest(
      StartUpdateInput<R> input, DataConverter dataConverterWithWorkflowContext) {
    Optional<Payloads> inputArgs =
        dataConverterWithWorkflowContext.toPayloads(input.getArguments());
    Input.Builder updateInput =
        Input.newBuilder()
            .setHeader(workflowHeader(input.getHeader(), input.getWorkflowExecution()))
            .setName(input.getUpdateName());
    inputArgs.ifPresent(updateInput::setArgs);
    storeHeader(
        updateInput.getHeaderBuilder(),
        input.getWorkflowExecution().getWorkflowId(),
        input.getWorkflowExecution().getRunId(),
        null);

    Request.Builder requestBuilder =
        Request.newBuilder()
            .setMeta(Meta.newBuilder().setUpdateId(input.getUpdateId()).setIdentity(identity))
            .setInput(updateInput);

    // An update sent by a Nexus operation handler returns its result and failure to the Nexus
    // caller, so they are serialized with the handler's Nexus context. It is sent with the request
    // so the server can propagate it to the worker and to clients reading the outcome. The update's
    // arguments keep the workflow context.
    @Nullable
    PropagatedSerializationContext propagatedNexusSerializationContext =
        PropagatedNexusSerializationContext.current();
    if (propagatedNexusSerializationContext != null) {
      requestBuilder.setPropagatedNexusSerializationContext(propagatedNexusSerializationContext);
    }

    // If this update is being issued via TemporalNexusClientImpl.startWorkflowUpdate,
    // set the fields the server needs to deliver the Nexus completion callback
    if (CurrentNexusOperationContext.isNexusContext()) {
      InternalNexusOperationContext nexusContext = CurrentNexusOperationContext.get();
      // already in a Nexus operation context, dont need to check nexusContext again
      NexusOperationMetadata nexusOperationMetadata = nexusContext.getNexusOperationMetadata();
      if (nexusOperationMetadata != null) {
        try {
          nexusOperationMetadata.operationToken =
              OperationTokenUtil.generateWorkflowUpdateOperationToken(
                  namespace,
                  input.getWorkflowExecution().getWorkflowId(),
                  input.getWorkflowExecution().getRunId(),
                  input.getUpdateId());
        } catch (Exception e) {
          throw new IllegalStateException("failed to generate update operation token", e);
        }
        List<Link> requestLinks = nexusContext.getRequestLinks();
        requestBuilder
            .setRequestId(nexusOperationMetadata.requestId)
            .addCompletionCallbacks(
                InternalUtils.buildNexusCallback(
                    nexusOperationMetadata.callbackUrl,
                    nexusOperationMetadata.callbackHeaders,
                    nexusOperationMetadata.operationToken,
                    requestLinks))
            .addAllLinks(requestLinks);
      }
      // If no NexusOperationMetadata was found, but there is a NexusContext, then the
      // update was likely trigger via Operation handler directly
    }

    Request request = requestBuilder.build();

    return UpdateWorkflowExecutionRequest.newBuilder()
        .setNamespace(namespace)
        .setWaitPolicy(input.getWaitPolicy())
        .setWorkflowExecution(
            WorkflowExecution.newBuilder()
                .setWorkflowId(input.getWorkflowExecution().getWorkflowId())
                .setRunId(input.getWorkflowExecution().getRunId()))
        .setFirstExecutionRunId(input.getFirstExecutionRunId())
        .setRequest(request)
        .build();
  }

  private <R> WorkflowUpdateHandle<R> toUpdateHandle(
      StartUpdateInput<R> input,
      UpdateWorkflowExecutionResponse result,
      DataConverter dataConverterWithWorkflowContext) {
    if (result.hasOutcome()) {
      DataConverter dataConverter =
          outcomeConverter(
              result.hasPropagatedNexusSerializationContext()
                  ? result.getPropagatedNexusSerializationContext()
                  : null,
              result.getUpdateRef().getWorkflowExecution(),
              dataConverterWithWorkflowContext);
      switch (result.getOutcome().getValueCase()) {
        case SUCCESS:
          Optional<Payloads> updateResult = Optional.of(result.getOutcome().getSuccess());
          R resultValue =
              convertResultPayloads(
                  updateResult, input.getResultClass(), input.getResultType(), dataConverter);
          return new CompletedWorkflowUpdateHandleImpl<>(
              result.getUpdateRef().getUpdateId(),
              result.getUpdateRef().getWorkflowExecution(),
              resultValue);
        case FAILURE:
          return new CompletedWorkflowUpdateHandleImpl<>(
              result.getUpdateRef().getUpdateId(),
              result.getUpdateRef().getWorkflowExecution(),
              new WorkflowUpdateException(
                  result.getUpdateRef().getWorkflowExecution(),
                  result.getUpdateRef().getUpdateId(),
                  input.getUpdateName(),
                  dataConverter.failureToException(result.getOutcome().getFailure())));
        default:
          throw new RuntimeException(
              "Received unexpected outcome from update request: "
                  + result.getOutcome().getValueCase());
      }
    } else {
      LazyWorkflowUpdateHandleImpl<R> handle =
          new LazyWorkflowUpdateHandleImpl<>(
              this,
              input.getWorkflowType().orElse(null),
              input.getUpdateName(),
              result.getUpdateRef().getUpdateId(),
              result.getUpdateRef().getWorkflowExecution(),
              input.getResultClass(),
              input.getResultType());
      UpdateWorkflowExecutionLifecycleStage waitForStage =
          input.getWaitPolicy().getLifecycleStage();
      if (waitForStage == WorkflowUpdateStage.COMPLETED.getProto()) {
        // Don't return the handle until completed, since that's what's been asked for
        handle.waitCompleted();
      }
      return handle;
    }
  }

  @Override
  public <R> PollWorkflowUpdateOutput<R> pollWorkflowUpdate(PollWorkflowUpdateInput<R> input) {
    DataConverter dataConverterWithWorkflowContext =
        workflowConverter(input.getWorkflowExecution());

    UpdateRef update =
        UpdateRef.newBuilder()
            .setWorkflowExecution(input.getWorkflowExecution())
            .setUpdateId(input.getUpdateId())
            .build();

    WaitPolicy waitPolicy =
        WaitPolicy.newBuilder()
            .setLifecycleStage(
                UpdateWorkflowExecutionLifecycleStage
                    .UPDATE_WORKFLOW_EXECUTION_LIFECYCLE_STAGE_COMPLETED)
            .build();

    PollWorkflowExecutionUpdateRequest pollUpdateRequest =
        PollWorkflowExecutionUpdateRequest.newBuilder()
            .setNamespace(namespace)
            .setIdentity(identity)
            .setUpdateRef(update)
            .setWaitPolicy(waitPolicy)
            .build();

    CompletableFuture<PollWorkflowExecutionUpdateResponse> future = new CompletableFuture<>();

    Deadline pollTimeoutDeadline = Deadline.after(input.getTimeout(), input.getTimeoutUnit());
    pollWorkflowUpdateHelper(future, pollUpdateRequest, pollTimeoutDeadline);
    return new PollWorkflowUpdateOutput<>(
        future.thenApply(
            (result) -> {
              if (result.hasOutcome()) {
                DataConverter dataConverter =
                    outcomeConverter(
                        result.hasPropagatedNexusSerializationContext()
                            ? result.getPropagatedNexusSerializationContext()
                            : null,
                        input.getWorkflowExecution(),
                        dataConverterWithWorkflowContext);
                switch (result.getOutcome().getValueCase()) {
                  case SUCCESS:
                    Optional<Payloads> updateResult = Optional.of(result.getOutcome().getSuccess());
                    return convertResultPayloads(
                        updateResult, input.getResultClass(), input.getResultType(), dataConverter);
                  case FAILURE:
                    throw new WorkflowUpdateException(
                        input.getWorkflowExecution(),
                        input.getUpdateId(),
                        input.getUpdateName(),
                        dataConverter.failureToException(result.getOutcome().getFailure()));
                  default:
                    throw new RuntimeException(
                        "Received unexpected outcome from poll update request: "
                            + result.getOutcome().getValueCase());
                }
              }
              throw new RuntimeException("Received no outcome from server");
            }));
  }

  private void pollWorkflowUpdateHelper(
      CompletableFuture<PollWorkflowExecutionUpdateResponse> resultCF,
      PollWorkflowExecutionUpdateRequest request,
      Deadline deadline) {
    genericClient
        .pollUpdateAsync(request, deadline)
        .whenComplete(
            (r, e) -> {
              if (e == null && !r.hasOutcome()) {
                pollWorkflowUpdateHelper(resultCF, request, deadline);
                return;
              }
              if ((e instanceof StatusRuntimeException
                      && (((StatusRuntimeException) e).getStatus().getCode()
                              == Status.Code.DEADLINE_EXCEEDED
                          || ((StatusRuntimeException) e).getStatus().getCode()
                              == Status.Code.CANCELLED))
                  || deadline.isExpired()) {
                resultCF.completeExceptionally(
                    new WorkflowUpdateTimeoutOrCancelledException(
                        request.getUpdateRef().getWorkflowExecution(),
                        request.getUpdateRef().getUpdateId(),
                        "",
                        e));
              } else if (e != null) {
                resultCF.completeExceptionally(e);
              } else {
                resultCF.complete(r);
              }
            });
  }

  @Override
  public CancelOutput cancel(CancelInput input) {
    RequestCancelWorkflowExecutionRequest.Builder request =
        RequestCancelWorkflowExecutionRequest.newBuilder()
            .setRequestId(UUID.randomUUID().toString())
            .setWorkflowExecution(input.getWorkflowExecution())
            .setNamespace(namespace)
            .setIdentity(identity);
    if (input.getReason() != null) {
      request.setReason(input.getReason());
    }
    if (input.getFirstExecutionRunId() != null) {
      request.setFirstExecutionRunId(input.getFirstExecutionRunId());
    }
    genericClient.requestCancel(request.build());
    return new CancelOutput();
  }

  @Override
  public TerminateOutput terminate(TerminateInput input) {
    TerminateWorkflowExecutionRequest.Builder request =
        TerminateWorkflowExecutionRequest.newBuilder()
            .setNamespace(namespace)
            .setIdentity(identity)
            .setWorkflowExecution(input.getWorkflowExecution());
    if (input.getReason() != null) {
      request.setReason(input.getReason());
    }
    if (input.getFirstExecutionRunId() != null) {
      request.setFirstExecutionRunId(input.getFirstExecutionRunId());
    }
    DataConverter dataConverterWithWorkflowContext =
        workflowConverter(input.getWorkflowExecution());
    Optional<Payloads> payloads = dataConverterWithWorkflowContext.toPayloads(input.getDetails());
    payloads.ifPresent(request::setDetails);
    genericClient.terminate(request.build());
    return new TerminateOutput();
  }

  @Override
  public DescribeWorkflowOutput describe(DescribeWorkflowInput input) {
    DescribeWorkflowExecutionResponse response =
        genericClient.describeWorkflowExecution(
            DescribeWorkflowExecutionRequest.newBuilder()
                .setNamespace(namespace)
                .setExecution(input.getWorkflowExecution())
                .build());

    DataConverter dataConverterWithWorkflowContext =
        workflowConverter(
            response.getWorkflowExecutionInfo().getExecution(),
            response.getWorkflowExecutionInfo().getType().getName());

    return new DescribeWorkflowOutput(
        new WorkflowExecutionDescription(response, dataConverterWithWorkflowContext));
  }

  @Override
  public CountWorkflowOutput countWorkflows(CountWorkflowsInput input) {
    CountWorkflowExecutionsRequest.Builder req =
        CountWorkflowExecutionsRequest.newBuilder().setNamespace(namespace);
    if (input.getQuery() != null) {
      req.setQuery(input.getQuery());
    }
    CountWorkflowExecutionsResponse resp = genericClient.countWorkflowExecutions(req.build());
    return new CountWorkflowOutput(new WorkflowExecutionCount(resp));
  }

  @Override
  public ListWorkflowExecutionsOutput listWorkflowExecutions(ListWorkflowExecutionsInput input) {
    ListWorkflowExecutionIterator iterator =
        new ListWorkflowExecutionIterator(
            input.getQuery(), namespace, input.getPageSize(), genericClient);
    iterator.init();
    Iterator<WorkflowExecutionMetadata> wrappedIterator =
        Iterators.transform(
            iterator,
            info ->
                new WorkflowExecutionMetadata(
                    info, workflowConverter(info.getExecution(), info.getType().getName())));

    // IMMUTABLE here means that "interference" (in Java Streams terms) to this spliterator is
    // impossible
    //  TODO We don't add DISTINCT to be safe. It's not explicitly stated if Temporal Server list
    // API
    // guarantees absence of duplicates
    final int CHARACTERISTICS = Spliterator.ORDERED | Spliterator.NONNULL | Spliterator.IMMUTABLE;

    return new ListWorkflowExecutionsOutput(
        StreamSupport.stream(
            Spliterators.spliteratorUnknownSize(wrappedIterator, CHARACTERISTICS), false));
  }

  private static <R> R convertResultPayloads(
      Optional<Payloads> resultValue,
      Class<R> resultClass,
      Type resultType,
      DataConverter dataConverter) {
    return dataConverter.fromPayloads(0, resultValue, resultClass, resultType);
  }

  /**
   * @return a handle to dispatch the eager workflow task. {@code null} if an eager execution is
   *     disabled through {@link io.temporal.client.WorkflowOptions} or the worker
   *     <ul>
   *       <li>is activity only worker
   *       <li>not started, shutdown or paused
   *       <li>doesn't have an executor slot available
   *     </ul>
   */
  @Nullable
  private WorkflowTaskDispatchHandle obtainDispatchHandle(WorkflowStartInput input) {
    if (input.getOptions().isDisableEagerExecution()) {
      return null;
    }
    return eagerWorkflowTaskDispatcher.tryGetLocalDispatchHandler(input);
  }
}
