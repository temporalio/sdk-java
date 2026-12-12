package io.temporal.internal.nexus.system;

import io.temporal.api.common.v1.*;
import io.temporal.api.taskqueue.v1.TaskQueue;
import io.temporal.common.CronSchedule;
import io.temporal.common.MethodRetry;
import io.temporal.common.RetryOptions;
import io.temporal.common.VersioningOverride;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.metadata.WorkflowMethodType;
import io.temporal.internal.common.*;
import io.temporal.internal.sync.ExternalWorkflowInvocationHandler;
import io.temporal.payload.context.WorkflowSerializationContext;
import io.temporal.workflow.*;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/** SDK-owned model conversion hooks used by the generated system Nexus bindings. */
public final class TemporalModelConverters {
  private TemporalModelConverters() {}

  /** Returns the user converter active during system Nexus transfer conversion. */
  public static DataConverter currentDataConverter() {
    return SystemNexusDataConverter.currentDataConverter();
  }

  public static String workflowNamespace() {
    return Workflow.getInfo().getNamespace();
  }

  /**
   * Decodes each payload of the sequence as an {@link Object}. The codec of the converter decodes
   * each payload separately, so a codec that changes the number of payloads is not supported.
   */
  public static List<Object> payloadsFromProto(DataConverter converter, Payloads value) {
    List<Object> result = new ArrayList<>(value.getPayloadsCount());
    for (Payload payload : value.getPayloadsList()) {
      result.add(converter.fromPayload(payload, Object.class, Object.class));
    }
    return result;
  }

  /** Returns a handle bound to the execution reported by signal with start. */
  public static ExternalWorkflowStub signalWithStartWorkflowHandle(
      String workflowId, String runId) {
    return Workflow.newUntypedExternalWorkflowStub(
        WorkflowExecution.newBuilder()
            .setWorkflowId(workflowId)
            .setRunId(runId == null ? "" : runId)
            .build());
  }

  /** Captures one typed workflow invocation without starting a child workflow. */
  public static ExternalWorkflowInvocationHandler.ProbeResult captureWorkflowCall(
      Object method, Functions.Proc invocation, BiConsumer<String, Object[]> result) {
    ExternalWorkflowInvocationHandler.ProbeResult call =
        ExternalWorkflowInvocationHandler.probe(invocation, WorkflowMethodType.WORKFLOW);
    result.accept(call.getMetadata().getName(), call.getArguments());
    return call;
  }

  /** Captures one typed signal invocation without sending a signal. */
  public static void captureSignalCall(
      Object method, Functions.Proc invocation, BiConsumer<String, Object[]> result) {
    ExternalWorkflowInvocationHandler.ProbeResult call =
        ExternalWorkflowInvocationHandler.probe(invocation, WorkflowMethodType.SIGNAL);
    result.accept(call.getMetadata().getName(), call.getArguments());
  }

  /** Resolves a start operation's workflow ID from its bound workflow reference. */
  public static String mergeWorkflowIdForStart(
      ExternalWorkflowInvocationHandler.ProbeResult call, String explicit) {
    WorkflowExecution execution = call.getStub().getExecution();
    if (!execution.getRunId().isEmpty()) {
      throw new IllegalArgumentException(
          "Cannot start through a workflow reference bound to a run ID");
    }
    String id = execution.getWorkflowId();
    if (id.isEmpty()) {
      throw new IllegalArgumentException("Workflow reference must have a nonempty workflow ID");
    }
    if (explicit != null && !explicit.equals(id)) {
      throw new IllegalArgumentException(
          "Explicit workflow ID does not match the workflow reference");
    }
    return id;
  }

  /** Merges the original method annotation with explicit retry settings. */
  public static RetryOptions mergeMethodRetry(
      ExternalWorkflowInvocationHandler.ProbeResult call, RetryOptions explicit) {
    return RetryOptions.merge(
        call.getMetadata().getWorkflowMethod().getAnnotation(MethodRetry.class), explicit);
  }

  /** Explicit schedules, including an empty string, override the method annotation. */
  public static String mergeCronSchedule(
      ExternalWorkflowInvocationHandler.ProbeResult call, String explicit) {
    CronSchedule annotation =
        call.getMetadata().getWorkflowMethod().getAnnotation(CronSchedule.class);
    return OptionsUtils.merge(annotation == null ? "" : annotation.value(), explicit, String.class);
  }

  public static WorkflowSerializationContext signalWithStartWorkflowSerializationContext(
      SignalWithStartWorkflowRequest request) {
    return new WorkflowSerializationContext(request.getNamespace(), request.getWorkflowId());
  }

  /** Identifies the destination without decoding embedded workflow arguments. */
  public static io.temporal.payload.storage.StorageDriverWorkflowInfo
      signalWithStartWorkflowStorageTarget(
          io.temporal.api.workflowservice.v1.SignalWithStartWorkflowExecutionRequest request) {
    return new io.temporal.payload.storage.StorageDriverWorkflowInfo(
        request.getNamespace(), request.getWorkflowId(), null, request.getWorkflowType().getName());
  }

  public static RuntimeException failureFromProto(
      DataConverter converter, io.temporal.api.failure.v1.Failure value) {
    return converter.failureToException(value);
  }

  public static io.temporal.api.failure.v1.Failure failureToProto(
      DataConverter converter, RuntimeException value) {
    return converter.exceptionToFailure(value);
  }

  public static WorkflowType workflowTypeToProto(DataConverter converter, String value) {
    return WorkflowType.newBuilder().setName(value).build();
  }

  public static String workflowTypeFromProto(DataConverter converter, WorkflowType value) {
    return value.getName();
  }

  public static TaskQueue taskQueueToProto(DataConverter converter, String value) {
    return TaskQueue.newBuilder().setName(value).build();
  }

  public static String taskQueueFromProto(DataConverter converter, TaskQueue value) {
    return value.getName();
  }

  public static com.google.protobuf.Duration durationToProto(
      DataConverter converter, Duration value) {
    return ProtobufTimeUtils.toProtoDuration(value);
  }

  public static Duration durationFromProto(
      DataConverter converter, com.google.protobuf.Duration value) {
    return ProtobufTimeUtils.toJavaDuration(value);
  }

  public static RetryPolicy retryPolicyToProto(DataConverter converter, RetryOptions value) {
    return RetryOptionsUtils.toRetryPolicy(value).build();
  }

  public static RetryOptions retryPolicyFromProto(DataConverter converter, RetryPolicy value) {
    return RetryOptionsUtils.toRetryOptions(value);
  }

  public static Memo memoToProto(DataConverter converter, Map<String, Object> value) {
    return Memo.newBuilder().putAllFields(HeaderUtils.intoPayloadMap(converter, value)).build();
  }

  public static Map<String, Object> memoFromProto(DataConverter converter, Memo value) {
    Map<String, Object> result = new LinkedHashMap<>();
    value
        .getFieldsMap()
        .forEach(
            (key, payload) ->
                result.put(key, converter.fromPayload(payload, Object.class, Object.class)));
    return result;
  }

  /** Copies wire-ready payloads; producer-specific encoding happens before model conversion. */
  public static Header headerToProto(DataConverter converter, Map<String, Payload> value) {
    return Header.newBuilder().putAllFields(value).build();
  }

  public static Map<String, Payload> headerFromProto(DataConverter converter, Header value) {
    return new LinkedHashMap<>(value.getFieldsMap());
  }

  public static io.temporal.api.common.v1.SearchAttributes searchAttributesToProto(
      DataConverter converter, io.temporal.common.SearchAttributes value) {
    return SearchAttributesUtil.encodeTyped(value);
  }

  public static io.temporal.common.SearchAttributes searchAttributesFromProto(
      DataConverter converter, io.temporal.api.common.v1.SearchAttributes value) {
    return SearchAttributesUtil.decodeTyped(value);
  }

  public static Priority priorityToProto(
      DataConverter converter, io.temporal.common.Priority value) {
    return ProtoConverters.toProto(value);
  }

  public static io.temporal.common.Priority priorityFromProto(
      DataConverter converter, Priority value) {
    return ProtoConverters.fromProto(value);
  }

  public static io.temporal.api.workflow.v1.VersioningOverride versioningOverrideToProto(
      DataConverter converter, VersioningOverride value) {
    return ProtoConverters.toProto(value);
  }

  @SuppressWarnings("deprecation")
  public static VersioningOverride versioningOverrideFromProto(
      DataConverter converter, io.temporal.api.workflow.v1.VersioningOverride value) {
    if (value.hasOneTime() && value.getOneTime().hasTargetDeploymentVersion())
      return new VersioningOverride.OneTimeVersioningOverride(
          deployment(value.getOneTime().getTargetDeploymentVersion()));
    if (value.hasPinned() && value.getPinned().hasVersion())
      return new VersioningOverride.PinnedVersioningOverride(
          deployment(value.getPinned().getVersion()));
    if (!value.getPinnedVersion().isEmpty())
      return new VersioningOverride.PinnedVersioningOverride(
          io.temporal.common.WorkerDeploymentVersion.fromCanonicalString(value.getPinnedVersion()));
    if (value.getAutoUpgrade()) return new VersioningOverride.AutoUpgradeVersioningOverride();
    throw new IllegalArgumentException("Unknown versioning override proto shape");
  }

  private static io.temporal.common.WorkerDeploymentVersion deployment(
      io.temporal.api.deployment.v1.WorkerDeploymentVersion value) {
    return new io.temporal.common.WorkerDeploymentVersion(
        value.getDeploymentName(), value.getBuildId());
  }
}
