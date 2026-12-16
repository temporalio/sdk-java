package io.temporal.internal.payload.storage;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import io.temporal.api.common.v1.Payload;
import io.temporal.common.converter.EncodingKeys;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.codec.PayloadCodecException;
import io.temporal.payload.context.ActivitySerializationContext;
import io.temporal.payload.context.NexusSerializationContext;
import io.temporal.payload.context.SerializationContext;
import io.temporal.payload.context.WorkflowSerializationContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Test codec that only decodes a payload under the serialization context it was encoded with, as a
 * codec keyed by context does. A payload encoded under another context is returned unchanged, so a
 * reference decoded with the wrong context is not a reference.
 */
public final class ContextKeyedCodec implements PayloadCodec {
  private static final ByteString ENCODING = ByteString.copyFromUtf8("binary/test-context-keyed");
  private static final String CONTEXT_KEY = "test-context";

  private final @Nullable String context;

  public ContextKeyedCodec() {
    this(null);
  }

  private ContextKeyedCodec(@Nullable String context) {
    this.context = context;
  }

  /** Identifies {@code context} by every field a codec could key on. */
  public static String describe(@Nullable SerializationContext context) {
    if (context instanceof WorkflowSerializationContext) {
      WorkflowSerializationContext workflow = (WorkflowSerializationContext) context;
      return "workflow:" + workflow.getNamespace() + "/" + workflow.getWorkflowId();
    }
    if (context instanceof ActivitySerializationContext) {
      ActivitySerializationContext activity = (ActivitySerializationContext) context;
      return "activity:"
          + activity.getNamespace()
          + "/"
          + activity.getWorkflowId()
          + "/"
          + activity.getWorkflowType()
          + "/"
          + activity.getActivityType()
          + "/"
          + activity.getActivityTaskQueue()
          + "/"
          + activity.isLocal();
    }
    if (context instanceof NexusSerializationContext) {
      NexusSerializationContext nexus = (NexusSerializationContext) context;
      return "nexus:" + nexus.getEndpoint() + "/" + nexus.getService() + "/" + nexus.getOperation();
    }
    return String.valueOf(context);
  }

  /** The context a payload was encoded under, or null if this codec didn't encode it. */
  public static @Nullable String encodedContext(Payload payload) {
    if (!ENCODING.equals(payload.getMetadataMap().get(EncodingKeys.METADATA_ENCODING_KEY))) {
      return null;
    }
    ByteString context = payload.getMetadataMap().get(CONTEXT_KEY);
    return context != null ? context.toStringUtf8() : "";
  }

  @Override
  @Nonnull
  public PayloadCodec withContext(@Nonnull SerializationContext context) {
    return new ContextKeyedCodec(describe(context));
  }

  @Override
  @Nonnull
  public List<Payload> encode(@Nonnull List<Payload> payloads) {
    List<Payload> result = new ArrayList<>(payloads.size());
    for (Payload payload : payloads) {
      result.add(
          Payload.newBuilder()
              .putMetadata(EncodingKeys.METADATA_ENCODING_KEY, ENCODING)
              .putMetadata(CONTEXT_KEY, ByteString.copyFromUtf8(Objects.toString(context, "")))
              .setData(payload.toByteString())
              .build());
    }
    return result;
  }

  @Override
  @Nonnull
  public List<Payload> decode(@Nonnull List<Payload> payloads) {
    List<Payload> result = new ArrayList<>(payloads.size());
    for (Payload payload : payloads) {
      String encodedContext = encodedContext(payload);
      if (encodedContext == null || !encodedContext.equals(Objects.toString(context, ""))) {
        result.add(payload);
        continue;
      }
      try {
        result.add(Payload.parseFrom(payload.getData()));
      } catch (InvalidProtocolBufferException e) {
        throw new PayloadCodecException(e);
      }
    }
    return result;
  }
}
