package io.temporal.internal.payload.visitor;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import io.temporal.api.common.v1.Payload;

/** Fixed binary protobuf envelopes used by Temporal system Nexus operations. */
public final class SystemNexusPayloads {
  private static final String MARKER = "__temporal_system_payload";
  private static final ByteString TRUE = ByteString.copyFromUtf8("true");
  private static final ByteString ENCODING = ByteString.copyFromUtf8("binary/protobuf");

  private SystemNexusPayloads() {}

  public static boolean isSystemPayload(Payload payload) {
    return TRUE.equals(payload.getMetadataMap().get(MARKER));
  }

  public static Payload pack(Message message) {
    return Payload.newBuilder()
        .putMetadata(MARKER, TRUE)
        .putMetadata("encoding", ENCODING)
        .putMetadata(
            "messageType", ByteString.copyFromUtf8(message.getDescriptorForType().getFullName()))
        .setData(message.toByteString())
        .build();
  }

  /**
   * Parses a system Nexus envelope.
   *
   * @throws SystemPayloadException if the payload is not a valid system Nexus envelope
   */
  public static Message.Builder unpack(Payload payload) {
    // The marker controls generic visitation. Server responses use the same binary envelope
    // without the marker and are decoded in the system operation's known converter scope.
    ByteString type = payload.getMetadataMap().get("messageType");
    String name = type == null ? "" : type.toStringUtf8();
    ByteString encoding = payload.getMetadataMap().get("encoding");
    if (!ENCODING.equals(encoding)) {
      throw new SystemPayloadException(
          SystemPayloadException.Reason.UNSUPPORTED_ENCODING,
          name,
          "System Nexus payload must be encoded as binary/protobuf but got \""
              + (encoding == null ? "" : encoding.toStringUtf8())
              + "\"",
          null);
    }
    if (name.isEmpty()) {
      throw new SystemPayloadException(
          SystemPayloadException.Reason.MISSING_MESSAGE_TYPE,
          name,
          "System Nexus payload is missing the messageType metadata",
          null);
    }
    MessageRegistryEntry entry = GeneratedPayloadVisitor.SYSTEM_ROOTS.get(name);
    if (entry == null) {
      throw new SystemPayloadException(
          SystemPayloadException.Reason.UNKNOWN_MESSAGE_TYPE,
          name,
          "System Nexus payload references unknown message type \"" + name + "\"",
          null);
    }
    Message.Builder builder = entry.newBuilder.get();
    try {
      return builder.mergeFrom(payload.getData());
    } catch (InvalidProtocolBufferException e) {
      throw new SystemPayloadException(
          SystemPayloadException.Reason.MALFORMED_DATA,
          name,
          "Failed to parse system Nexus payload \"" + name + "\"",
          e);
    }
  }
}
