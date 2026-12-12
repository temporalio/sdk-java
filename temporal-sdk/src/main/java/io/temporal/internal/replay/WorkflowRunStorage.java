package io.temporal.internal.replay;

import com.google.common.base.Throwables;
import com.google.protobuf.Message;
import com.google.protobuf.MessageOrBuilder;
import io.temporal.api.command.v1.Command;
import io.temporal.api.command.v1.RecordMarkerCommandAttributes;
import io.temporal.api.command.v1.ScheduleActivityTaskCommandAttributes;
import io.temporal.api.command.v1.ScheduleNexusOperationCommandAttributes;
import io.temporal.api.command.v1.StartChildWorkflowExecutionCommandAttributes;
import io.temporal.api.common.v1.HeaderOrBuilder;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.history.v1.MarkerRecordedEventAttributes;
import io.temporal.api.history.v1.StartChildWorkflowExecutionInitiatedEventAttributes;
import io.temporal.api.sdk.v1.EventGroupMarkerOrBuilder;
import io.temporal.api.sdk.v1.UserMetadataOrBuilder;
import io.temporal.api.update.v1.RejectionOrBuilder;
import io.temporal.api.update.v1.RequestOrBuilder;
import io.temporal.api.update.v1.ResponseOrBuilder;
import io.temporal.api.workflowservice.v1.PollWorkflowTaskQueueResponse;
import io.temporal.api.workflowservice.v1.PollWorkflowTaskQueueResponseOrBuilder;
import io.temporal.api.workflowservice.v1.RespondWorkflowTaskCompletedRequest;
import io.temporal.common.CancellationToken;
import io.temporal.internal.common.HeaderUtils;
import io.temporal.internal.history.LocalActivityMarkerUtils;
import io.temporal.internal.payload.storage.ExternalStorageException;
import io.temporal.internal.payload.storage.ExternalStorageOperations;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.payload.storage.ReferenceCodecException;
import io.temporal.internal.payload.storage.StorageOperationMetrics;
import io.temporal.internal.payload.visitor.MessageVisitor;
import io.temporal.internal.worker.SingleWorkerOptions;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.context.NexusSerializationContext;
import io.temporal.payload.context.SerializationContext;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Retrieves the stored payloads of one workflow run's tasks and history pages, which are passed to
 * it in history order, and encodes the references in the run's task completions. A reference is
 * encoded and decoded with the payload codec under the serialization context its payload is written
 * with, which the run's {@link WorkflowReferenceContexts} remembers across tasks and history pages.
 */
public final class WorkflowRunStorage {
  // The SDK writes these local activity marker details without the payload codec and reads them
  // before the activity type is known, so their references are in the workflow context.
  private static final List<String> LOCAL_ACTIVITY_SDK_DETAILS =
      Arrays.asList(
          LocalActivityMarkerUtils.MARKER_ACTIVITY_ID_KEY,
          LocalActivityMarkerUtils.MARKER_ACTIVITY_TYPE_KEY,
          LocalActivityMarkerUtils.MARKER_TIME_KEY,
          LocalActivityMarkerUtils.MARKER_METADATA_KEY);

  private final WorkflowReferenceContexts contexts;
  private final @Nullable ExternalStorageRunner runner;
  private final @Nullable PayloadCodec codec;
  private final CancellationToken<CancellationException> cancellationToken;

  WorkflowRunStorage(
      String namespace, PollWorkflowTaskQueueResponseOrBuilder task, SingleWorkerOptions options) {
    this.contexts =
        new WorkflowReferenceContexts(
            namespace,
            task.getWorkflowExecution().getWorkflowId(),
            task.getWorkflowType().getName());
    this.runner = options.getExternalStorageRunner();
    this.codec = HeaderUtils.resolveHeaderCodec(options.getDataConverter());
    this.cancellationToken = options.getStorageCancellation();
  }

  /**
   * Retrieves the payloads of {@code task} in place. Called once for each task of the run, in
   * order, before its later history pages.
   */
  void retrieveTask(
      PollWorkflowTaskQueueResponse.Builder task, @Nullable StorageOperationMetrics metrics) {
    contexts.deleteFinished(task.getPreviousStartedEventId());
    PollWorkflowTaskQueueResponse original = task.build();
    PollWorkflowTaskQueueResponse retrieved = retrieve(original, metrics);
    if (retrieved != original) {
      task.clear().mergeFrom(retrieved);
    }
  }

  /**
   * Retrieves the payloads of {@code message}, a task or a history page of the run.
   *
   * @throws ExternalStorageException if retrieval fails for any reason other than cancellation or a
   *     payload codec that fails on a reference, which throws its own exception
   */
  <T extends Message> T retrieve(T message, @Nullable StorageOperationMetrics metrics) {
    try {
      return retrieveOrThrow(message, metrics);
    } catch (CancellationException | ExternalStorageException e) {
      throw e;
    } catch (ReferenceCodecException e) {
      // The task fails as it does when the codec fails on any other payload.
      Throwables.throwIfUnchecked(e.getCause());
      throw e;
    } catch (RuntimeException e) {
      throw new ExternalStorageException("External storage retrieve failed", e);
    }
  }

  private <T extends Message> T retrieveOrThrow(
      T message, @Nullable StorageOperationMetrics metrics) {
    if (runner == null) {
      ExternalStorageRunner.throwIfContainsReference(message);
      return message;
    }
    if (codec == null) {
      // There is no codec to choose a context for, but the targets of the run's completions still
      // need the Nexus contexts.
      return ExternalStorageOperations.retrieve(
          runner, message, null, new ContextRecordingVisitor(), cancellationToken, metrics);
    }
    // Payloads outside history events, such as queries and update requests, are in the workflow
    // context.
    return ExternalStorageOperations.retrieve(
        runner,
        message,
        codec(contexts.workflowContext()),
        new CodecVisitor(runner),
        cancellationToken,
        metrics);
  }

  /**
   * Encodes the references in {@code completion}, a completion of the run's latest task whose
   * payloads have been stored, if reference encoding is on.
   *
   * @throws ExternalStorageException if retrieving a local activity's stored type fails
   * @throws ReferenceCodecException if the payload codec fails on a reference
   */
  public void encodeReferences(RespondWorkflowTaskCompletedRequest.Builder completion) {
    if (runner == null) {
      return;
    }
    if (codec == null) {
      // There is no codec to choose a context for.
      ExternalStorageOperations.encodeReferences(runner, completion, null);
      return;
    }
    // Payloads outside commands, such as query results, are in the workflow context.
    ExternalStorageOperations.encodeReferences(
        runner, completion, codec(contexts.workflowContext()), new CompletionCodecVisitor(runner));
  }

  public @Nullable NexusSerializationContext returnedNexusContext(MessageOrBuilder message) {
    return contexts.returnedNexusContext(message);
  }

  WorkflowReferenceContexts getContexts() {
    return contexts;
  }

  private PayloadCodec codec(SerializationContext context) {
    return ReferenceCodecException.thrownBy(HeaderUtils.withContext(codec, context));
  }

  private final class ContextRecordingVisitor implements MessageVisitor<PayloadCodec> {
    @Override
    public PayloadCodec onEnter(PayloadCodec current, MessageOrBuilder message) {
      if (message instanceof HistoryEvent.Builder) {
        contexts.eventContext((HistoryEvent.Builder) message);
      } else if (message instanceof RequestOrBuilder) {
        contexts.recordUpdateRequest((RequestOrBuilder) message);
      }
      return current;
    }
  }

  /** Chooses the codec for each message of a task as the decode walk enters it. */
  private final class CodecVisitor implements MessageVisitor<PayloadCodec> {
    private final ExternalStorageRunner runner;

    CodecVisitor(ExternalStorageRunner runner) {
      this.runner = runner;
    }

    @Override
    public PayloadCodec onEnter(PayloadCodec current, MessageOrBuilder message) {
      if (message instanceof HistoryEvent.Builder) {
        return eventCodec((HistoryEvent.Builder) message);
      }
      if (message instanceof RequestOrBuilder) {
        // Seen in a task's messages or in its accepted event before the update's outcome is
        // written.
        contexts.recordUpdateRequest((RequestOrBuilder) message);
      }
      return nestedCodec(current, message);
    }

    private PayloadCodec eventCodec(HistoryEvent.Builder event) {
      SerializationContext context = contexts.eventContext(event);
      if (event.getEventType() == EventType.EVENT_TYPE_MARKER_RECORDED
          && LocalActivityMarkerUtils.MARKER_NAME.equals(
              event.getMarkerRecordedEventAttributes().getMarkerName())) {
        return codec(
            contexts.localActivityContext(
                localActivityType(event.getMarkerRecordedEventAttributesBuilder())));
      }
      // A child workflow's and a Nexus operation's summaries are written in the same context as
      // their input, unlike other events' user metadata.
      if (event.hasStartChildWorkflowExecutionInitiatedEventAttributes()) {
        StartChildWorkflowExecutionInitiatedEventAttributes child =
            event.getStartChildWorkflowExecutionInitiatedEventAttributes();
        PayloadCodec childCodec = codec(context);
        return new EventCodec(
            childCodec,
            codec(contexts.childHeaderContext(child.getNamespace(), child.getWorkflowId())),
            childCodec);
      }
      if (event.hasNexusOperationScheduledEventAttributes()) {
        PayloadCodec nexusCodec = codec(context);
        return new EventCodec(nexusCodec, nexusCodec, nexusCodec);
      }
      return codec(context);
    }

    /**
     * Decodes the references in the marker's SDK details in place, which the walk would otherwise
     * decode with the local activity's codec, and returns the activity type they name.
     */
    private @Nullable String localActivityType(MarkerRecordedEventAttributes.Builder marker) {
      PayloadCodec workflowCodec = codec(contexts.workflowContext());
      for (String key : LOCAL_ACTIVITY_SDK_DETAILS) {
        Payloads details = marker.getDetailsMap().get(key);
        if (details == null) {
          continue;
        }
        Payloads.Builder decoded = details.toBuilder();
        if (ExternalStorageOperations.decodeReferences(decoded, workflowCodec, cancellationToken)) {
          marker.putDetails(key, decoded.build());
        }
      }
      // The walk retrieves the marker in place later, once every context has been chosen.
      return localActivityTypeName(runner, marker.getDetailsMap());
    }
  }

  /** Chooses the codec for each message of a task completion as the encode walk enters it. */
  private final class CompletionCodecVisitor implements MessageVisitor<PayloadCodec> {
    private final ExternalStorageRunner runner;

    CompletionCodecVisitor(ExternalStorageRunner runner) {
      this.runner = runner;
    }

    @Override
    public PayloadCodec onEnter(PayloadCodec current, MessageOrBuilder message) {
      if (message instanceof Command.Builder) {
        return commandCodec((Command.Builder) message);
      }
      if (message instanceof RejectionOrBuilder) {
        // Its request is in the workflow context, like every update request.
        return codec(
            contexts.updateRejectionContext(((RejectionOrBuilder) message).getRejectedRequest()));
      }
      if (message instanceof ResponseOrBuilder) {
        return codec(
            contexts.updateOutcomeContext(((ResponseOrBuilder) message).getMeta().getUpdateId()));
      }
      return nestedCodec(current, message);
    }

    @SuppressWarnings("deprecation") // The child workflow's namespace scopes its header.
    private PayloadCodec commandCodec(Command.Builder command) {
      // Keep this exhaustive so new command attributes require an explicit context decision.
      switch (command.getAttributesCase()) {
        case SCHEDULE_ACTIVITY_TASK_COMMAND_ATTRIBUTES:
          ScheduleActivityTaskCommandAttributes activity =
              command.getScheduleActivityTaskCommandAttributes();
          return codec(
              contexts.activityContext(
                  activity.getActivityType().getName(), activity.getTaskQueue().getName()));
        case START_CHILD_WORKFLOW_EXECUTION_COMMAND_ATTRIBUTES:
          StartChildWorkflowExecutionCommandAttributes child =
              command.getStartChildWorkflowExecutionCommandAttributes();
          PayloadCodec childCodec = codec(contexts.otherWorkflowContext(child.getWorkflowId()));
          return new EventCodec(
              childCodec,
              codec(contexts.childHeaderContext(child.getNamespace(), child.getWorkflowId())),
              childCodec);
        case SIGNAL_EXTERNAL_WORKFLOW_EXECUTION_COMMAND_ATTRIBUTES:
          return codec(
              contexts.otherWorkflowContext(
                  command
                      .getSignalExternalWorkflowExecutionCommandAttributes()
                      .getExecution()
                      .getWorkflowId()));
        case COMPLETE_WORKFLOW_EXECUTION_COMMAND_ATTRIBUTES:
        case FAIL_WORKFLOW_EXECUTION_COMMAND_ATTRIBUTES:
          return codec(contexts.resultContext());
        case SCHEDULE_NEXUS_OPERATION_COMMAND_ATTRIBUTES:
          ScheduleNexusOperationCommandAttributes nexus =
              command.getScheduleNexusOperationCommandAttributes();
          PayloadCodec nexusCodec =
              codec(
                  new NexusSerializationContext(
                      nexus.getEndpoint(), nexus.getService(), nexus.getOperation()));
          return new EventCodec(nexusCodec, nexusCodec, nexusCodec);
        case RECORD_MARKER_COMMAND_ATTRIBUTES:
          if (LocalActivityMarkerUtils.MARKER_NAME.equals(
              command.getRecordMarkerCommandAttributes().getMarkerName())) {
            return localActivityCodec(command.getRecordMarkerCommandAttributesBuilder());
          }
          return codec(contexts.workflowContext());
        case CONTINUE_AS_NEW_WORKFLOW_EXECUTION_COMMAND_ATTRIBUTES:
        case MODIFY_WORKFLOW_PROPERTIES_COMMAND_ATTRIBUTES:
        case CANCEL_WORKFLOW_EXECUTION_COMMAND_ATTRIBUTES:
        case UPSERT_WORKFLOW_SEARCH_ATTRIBUTES_COMMAND_ATTRIBUTES:
        case START_TIMER_COMMAND_ATTRIBUTES:
        case CANCEL_TIMER_COMMAND_ATTRIBUTES:
        case REQUEST_CANCEL_ACTIVITY_TASK_COMMAND_ATTRIBUTES:
        case REQUEST_CANCEL_EXTERNAL_WORKFLOW_EXECUTION_COMMAND_ATTRIBUTES:
        case REQUEST_CANCEL_NEXUS_OPERATION_COMMAND_ATTRIBUTES:
        case PROTOCOL_MESSAGE_COMMAND_ATTRIBUTES:
        case ATTRIBUTES_NOT_SET:
          return codec(contexts.workflowContext());
      }
      throw new IllegalStateException(
          "Unhandled command attributes: " + command.getAttributesCase());
    }

    /**
     * Encodes the references in the marker's SDK details in place with the workflow codec, which
     * the walk then leaves alone, and returns the local activity's codec for the rest of the
     * marker.
     */
    private PayloadCodec localActivityCodec(RecordMarkerCommandAttributes.Builder marker) {
      // Read before the SDK details are encoded.
      String activityType = localActivityTypeName(runner, marker.getDetailsMap());
      PayloadCodec workflowCodec = codec(contexts.workflowContext());
      for (String key : LOCAL_ACTIVITY_SDK_DETAILS) {
        Payloads details = marker.getDetailsMap().get(key);
        if (details == null) {
          continue;
        }
        Payloads.Builder encoded = details.toBuilder();
        ExternalStorageOperations.encodeReferences(runner, encoded, workflowCodec);
        marker.putDetails(key, encoded.build());
      }
      return codec(contexts.localActivityContext(activityType));
    }
  }

  /**
   * The codec for a message nested in a history event or a command, which is the codec of the event
   * or command except for the messages written in a context of their own.
   */
  private PayloadCodec nestedCodec(PayloadCodec current, MessageOrBuilder message) {
    if (message instanceof UserMetadataOrBuilder && current instanceof EventCodec) {
      return ((EventCodec) current).userMetadataCodec;
    }
    if (message instanceof UserMetadataOrBuilder
        || message instanceof EventGroupMarkerOrBuilder
        || message instanceof RequestOrBuilder) {
      // Written in the workflow context, whatever other event or message carries them.
      return codec(contexts.workflowContext());
    }
    if (message instanceof HeaderOrBuilder && current instanceof EventCodec) {
      return ((EventCodec) current).headerCodec;
    }
    return current;
  }

  /** The activity type that a local activity marker's details name, read from plain payloads. */
  private @Nullable String localActivityTypeName(
      ExternalStorageRunner runner, Map<String, Payloads> details) {
    Payloads type = details.get(LocalActivityMarkerUtils.MARKER_ACTIVITY_TYPE_KEY);
    if (type == null) {
      return null;
    }
    // The type may itself be stored, so this reads a retrieved copy.
    Payloads retrieved;
    try {
      retrieved = runner.retrieve(type, cancellationToken);
    } catch (CancellationException | ExternalStorageException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new ExternalStorageException("External storage retrieve failed", e);
    }
    return LocalActivityMarkerUtils.getActivityTypeName(
        MarkerRecordedEventAttributes.newBuilder()
            .putDetails(LocalActivityMarkerUtils.MARKER_ACTIVITY_TYPE_KEY, retrieved)
            .build());
  }

  /**
   * Codes an event's or a command's payloads with {@code payloadCodec}, and marks it so that the
   * walk switches to {@code headerCodec} for its header and to {@code userMetadataCodec} for its
   * user metadata.
   */
  private static final class EventCodec implements PayloadCodec {
    private final PayloadCodec payloadCodec;
    private final PayloadCodec headerCodec;
    private final PayloadCodec userMetadataCodec;

    EventCodec(
        PayloadCodec payloadCodec, PayloadCodec headerCodec, PayloadCodec userMetadataCodec) {
      this.payloadCodec = payloadCodec;
      this.headerCodec = headerCodec;
      this.userMetadataCodec = userMetadataCodec;
    }

    @Override
    @Nonnull
    public List<Payload> encode(@Nonnull List<Payload> payloads) {
      return payloadCodec.encode(payloads);
    }

    @Override
    @Nonnull
    public List<Payload> decode(@Nonnull List<Payload> payloads) {
      return payloadCodec.decode(payloads);
    }
  }
}
