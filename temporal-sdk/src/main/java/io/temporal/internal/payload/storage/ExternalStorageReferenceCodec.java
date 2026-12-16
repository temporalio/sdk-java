package io.temporal.internal.payload.storage;

import com.google.protobuf.Message;
import io.temporal.api.common.v1.Payload;
import io.temporal.internal.payload.visitor.MessageVisitor;
import io.temporal.internal.payload.visitor.PayloadVisitorOptions;
import io.temporal.internal.payload.visitor.PayloadVisitors;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.codec.PayloadCodecException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.annotation.Nullable;

/**
 * Applies the payload codec to the references that replace stored payloads, so that a reference's
 * claim data is protected the same way an inline payload is.
 *
 * <p>The codec is called with one reference at a time, and must return exactly one payload. Each
 * reference has to stay its own payload in place of the payload it replaced, while a codec given a
 * list may combine its payloads, so references are never encoded or decoded as a batch. A null
 * codec means none is configured, so a marked reference must already be plain.
 */
final class ExternalStorageReferenceCodec {

  /**
   * Replaces every marked reference in {@code builder}, headers included, with the plain reference
   * it encodes.
   *
   * @return whether the message holds any reference to retrieve
   */
  static CompletableFuture<Boolean> decode(Message.Builder builder, @Nullable PayloadCodec codec) {
    return decode(builder, codec, null);
  }

  /**
   * Like {@link #decode(Message.Builder, PayloadCodec)}, with {@code codecVisitor} choosing the
   * codec for each message from the codec of the message that encloses it.
   */
  static CompletableFuture<Boolean> decode(
      Message.Builder builder,
      @Nullable PayloadCodec codec,
      @Nullable MessageVisitor<PayloadCodec> codecVisitor) {
    AtomicBoolean found = new AtomicBoolean();
    PayloadVisitorOptions<PayloadCodec> options =
        PayloadVisitorOptions.<PayloadCodec>newBuilder(
                (visitedCodec, payloads) ->
                    CompletableFuture.completedFuture(decode(payloads, visitedCodec, found)))
            .setInitialContext(codec)
            .setMessageVisitor(codecVisitor)
            .setSkipSearchAttributes(true)
            .build();
    return PayloadVisitors.visit(builder, options).thenApply(v -> found.get());
  }

  /**
   * Encodes and marks every plain reference in {@code builder}, headers included. A header
   * producer's opt-in decides whether the codec encodes its value, but once stored, what reaches
   * history is a reference rather than the header, so the reference is encoded regardless.
   */
  static CompletableFuture<Void> encode(Message.Builder builder, @Nullable PayloadCodec codec) {
    return encode(builder, codec, null);
  }

  /**
   * Like {@link #encode(Message.Builder, PayloadCodec)}, with {@code codecVisitor} choosing the
   * codec for each message from the codec of the message that encloses it.
   */
  static CompletableFuture<Void> encode(
      Message.Builder builder,
      @Nullable PayloadCodec codec,
      @Nullable MessageVisitor<PayloadCodec> codecVisitor) {
    PayloadVisitorOptions<PayloadCodec> options =
        PayloadVisitorOptions.<PayloadCodec>newBuilder(
                (visitedCodec, payloads) ->
                    CompletableFuture.completedFuture(encode(payloads, visitedCodec)))
            .setInitialContext(codec)
            .setMessageVisitor(codecVisitor)
            .setSkipSearchAttributes(true)
            .build();
    return PayloadVisitors.visit(builder, options);
  }

  private static List<Payload> decode(
      List<Payload> payloads, @Nullable PayloadCodec codec, AtomicBoolean found) {
    if (payloads.stream().noneMatch(ExternalStorageReferences::isAnyReference)) {
      return payloads;
    }
    found.set(true);
    List<Payload> result = new ArrayList<>(payloads.size());
    for (Payload payload : payloads) {
      result.add(ExternalStorageReferences.isMarked(payload) ? decode(payload, codec) : payload);
    }
    return result;
  }

  private static Payload decode(Payload payload, @Nullable PayloadCodec codec) {
    // Decoded as it appears in history, marker included, since that is also what a codec server
    // receives.
    List<Payload> decoded =
        codec == null
            ? Collections.singletonList(payload)
            : codec.decode(Collections.singletonList(payload));
    if (decoded.size() != 1 || !ExternalStorageReferences.isReference(decoded.get(0))) {
      throw new UndecodableExternalStorageReferenceException();
    }
    return copyExternalPayloadDetails(payload, decoded.get(0));
  }

  private static List<Payload> encode(List<Payload> payloads, @Nullable PayloadCodec codec) {
    if (payloads.stream().noneMatch(ExternalStorageReferenceCodec::needsEncoding)) {
      return payloads;
    }
    List<Payload> result = new ArrayList<>(payloads.size());
    for (Payload payload : payloads) {
      result.add(needsEncoding(payload) ? encode(payload, codec) : payload);
    }
    return result;
  }

  private static Payload encode(Payload payload, @Nullable PayloadCodec codec) {
    List<Payload> encoded =
        codec == null
            ? Collections.singletonList(payload)
            : codec.encode(Collections.singletonList(payload));
    if (encoded.size() != 1) {
      throw new PayloadCodecException(
          "Payload codec returned "
              + encoded.size()
              + " payloads for one external storage reference");
    }
    return copyExternalPayloadDetails(payload, ExternalStorageReferences.mark(encoded.get(0)));
  }

  private static boolean needsEncoding(Payload payload) {
    return ExternalStorageReferences.isReference(payload)
        && !ExternalStorageReferences.isMarked(payload);
  }

  // The server reads offloaded sizes from the outermost payload, and a codec that builds a new
  // payload drops them.
  private static Payload copyExternalPayloadDetails(Payload from, Payload to) {
    if (to.getExternalPayloadsCount() > 0) {
      return to;
    }
    return to.toBuilder().addAllExternalPayloads(from.getExternalPayloadsList()).build();
  }

  private ExternalStorageReferenceCodec() {}
}
