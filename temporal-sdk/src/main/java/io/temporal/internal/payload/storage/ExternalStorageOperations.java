package io.temporal.internal.payload.storage;

import com.google.protobuf.Message;
import io.temporal.common.CancellationToken;
import io.temporal.internal.payload.visitor.MessageVisitor;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import java.util.concurrent.CancellationException;
import javax.annotation.Nullable;

/**
 * The external storage passes over the payloads exchanged with the server: the runner's store and
 * retrieve, combined with the payload codec passes over the references that replace stored
 * payloads.
 */
public final class ExternalStorageOperations {

  /**
   * Stores the payloads of {@code builder}, then encodes and marks the references that replace them
   * with {@code codec} if reference encoding is on.
   *
   * @param codec the codec that encoded the payloads of {@code builder}, or null if there is none
   */
  public static void store(
      ExternalStorageRunner runner,
      Message.Builder builder,
      @Nullable StorageDriverTargetInfo target,
      @Nullable MessageVisitor<StorageDriverTargetInfo> targetVisitor,
      @Nullable PayloadCodec codec,
      CancellationToken<CancellationException> cancellationToken) {
    runner.store(builder, target, targetVisitor, cancellationToken);
    encodeReferences(runner, builder, codec);
  }

  /**
   * Encodes and marks the plain references in {@code builder} with {@code codec}, if reference
   * encoding is on. Call it once the store has completed. The codec runs on the calling thread, so
   * that a slow codec never holds a driver's thread, and like any codec call it is not bounded by
   * the store's cancellation.
   *
   * @param codec the codec that encoded the payloads of {@code builder}, or null if there is none
   */
  public static void encodeReferences(
      ExternalStorageRunner runner, Message.Builder builder, @Nullable PayloadCodec codec) {
    encodeReferences(runner, builder, codec, null);
  }

  /**
   * Like {@link #encodeReferences(ExternalStorageRunner, Message.Builder, PayloadCodec)}, with
   * {@code codecVisitor} choosing the codec for each message from the codec of the message that
   * encloses it.
   *
   * @param codec the codec to encode the references of {@code builder} with, or null if there is
   *     none
   */
  public static void encodeReferences(
      ExternalStorageRunner runner,
      Message.Builder builder,
      @Nullable PayloadCodec codec,
      @Nullable MessageVisitor<PayloadCodec> codecVisitor) {
    if (runner.isEncodeReferences()) {
      ExternalStorageRunner.join(
          ExternalStorageReferenceCodec.encode(builder, codec, codecVisitor));
    }
  }

  /**
   * Decodes the references in {@code message} that were encoded with the payload codec, then
   * retrieves every reference.
   *
   * @param codec the codec to decode the payloads of {@code message} with, or null if there is none
   */
  public static <T extends Message> T retrieve(
      ExternalStorageRunner runner,
      T message,
      @Nullable PayloadCodec codec,
      CancellationToken<CancellationException> cancellationToken) {
    return retrieve(runner, message, codec, null, cancellationToken, null);
  }

  /**
   * Decodes the references in {@code message} that were encoded with the payload codec, then
   * retrieves every reference.
   *
   * @param codec the codec to decode the payloads of {@code message} with, or null if there is none
   * @param codecVisitor chooses the codec for each message from the codec of the message that
   *     encloses it, or null to decode every payload with {@code codec}
   */
  public static <T extends Message> T retrieve(
      ExternalStorageRunner runner,
      T message,
      @Nullable PayloadCodec codec,
      @Nullable MessageVisitor<PayloadCodec> codecVisitor,
      CancellationToken<CancellationException> cancellationToken,
      @Nullable StorageOperationMetrics metrics) {
    Message.Builder builder = message.toBuilder();
    if (!ExternalStorageRunner.getOrThrowIfCancelled(
        ExternalStorageReferenceCodec.decode(builder, codec, codecVisitor), cancellationToken)) {
      return message;
    }
    @SuppressWarnings("unchecked")
    T decoded = (T) builder.build();
    return runner.retrieve(decoded, cancellationToken, metrics);
  }

  /**
   * Decodes the references in {@code builder} that were encoded with the payload codec, leaving
   * them plain for a later retrieve.
   *
   * @param codec the codec to decode the payloads of {@code builder} with, or null if there is none
   * @return whether {@code builder} holds any reference
   */
  public static boolean decodeReferences(
      Message.Builder builder,
      @Nullable PayloadCodec codec,
      CancellationToken<CancellationException> cancellationToken) {
    return ExternalStorageRunner.getOrThrowIfCancelled(
        ExternalStorageReferenceCodec.decode(builder, codec), cancellationToken);
  }

  private ExternalStorageOperations() {}
}
