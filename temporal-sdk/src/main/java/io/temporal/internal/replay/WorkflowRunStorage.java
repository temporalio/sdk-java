package io.temporal.internal.replay;

import com.google.protobuf.Message;
import com.google.protobuf.MessageOrBuilder;
import io.temporal.api.common.v1.HeaderOrBuilder;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.history.v1.MarkerRecordedEventAttributes;
import io.temporal.api.history.v1.StartChildWorkflowExecutionInitiatedEventAttributes;
import io.temporal.api.sdk.v1.EventGroupMarkerOrBuilder;
import io.temporal.api.sdk.v1.UserMetadataOrBuilder;
import io.temporal.api.workflowservice.v1.PollWorkflowTaskQueueResponse;
import io.temporal.api.workflowservice.v1.PollWorkflowTaskQueueResponseOrBuilder;
import io.temporal.common.CancellationToken;
import io.temporal.internal.common.HeaderUtils;
import io.temporal.internal.history.LocalActivityMarkerUtils;
import io.temporal.internal.payload.storage.ExternalStorageException;
import io.temporal.internal.payload.storage.ExternalStorageOperations;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.payload.storage.StorageOperationMetrics;
import io.temporal.internal.payload.visitor.MessageVisitor;
import io.temporal.internal.worker.SingleWorkerOptions;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.context.SerializationContext;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Retrieves the stored payloads of one workflow run's tasks and history pages, which are passed to
 * it in history order. A reference encoded with the payload codec is decoded with the serialization
 * context its event was written with, which the run's {@link WorkflowReferenceContexts} remembers
 * across tasks and history pages.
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
   * @throws ExternalStorageException if retrieval fails for any reason other than cancellation
   */
  <T extends Message> T retrieve(T message, @Nullable StorageOperationMetrics metrics) {
    try {
      return retrieveOrThrow(message, metrics);
    } catch (CancellationException | ExternalStorageException e) {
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
      // There is no codec to choose a context for.
      return ExternalStorageOperations.retrieve(
          runner, message, null, null, cancellationToken, metrics);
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

  WorkflowReferenceContexts getContexts() {
    return contexts;
  }

  private PayloadCodec codec(SerializationContext context) {
    return HeaderUtils.withContext(codec, context);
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
      if (message instanceof UserMetadataOrBuilder && current instanceof EventCodec) {
        return ((EventCodec) current).userMetadataCodec;
      }
      if (message instanceof UserMetadataOrBuilder
          || message instanceof EventGroupMarkerOrBuilder
          || message instanceof io.temporal.api.update.v1.RequestOrBuilder) {
        // Written in the workflow context, whatever other event or message carries them.
        return codec(contexts.workflowContext());
      }
      if (message instanceof HeaderOrBuilder && current instanceof EventCodec) {
        return ((EventCodec) current).headerCodec;
      }
      return current;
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
      Payloads type = marker.getDetailsMap().get(LocalActivityMarkerUtils.MARKER_ACTIVITY_TYPE_KEY);
      if (type == null) {
        return null;
      }
      // The walk retrieves the marker in place later, once every context has been chosen, so this
      // reads a retrieved copy.
      return LocalActivityMarkerUtils.getActivityTypeName(
          MarkerRecordedEventAttributes.newBuilder()
              .putDetails(
                  LocalActivityMarkerUtils.MARKER_ACTIVITY_TYPE_KEY,
                  runner.retrieve(type, cancellationToken))
              .build());
    }
  }

  /**
   * Decodes an event's payloads with {@code payloadCodec}, and marks the event so that {@link
   * CodecVisitor} switches to {@code headerCodec} for its header and to {@code userMetadataCodec}
   * for its user metadata.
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
