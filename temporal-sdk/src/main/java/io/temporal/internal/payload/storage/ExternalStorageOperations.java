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
    if (runner.isEncodeReferences()) {
      ExternalStorageRunner.join(ExternalStorageReferenceCodec.encode(builder, codec));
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
    Message.Builder builder = message.toBuilder();
    if (!ExternalStorageRunner.getOrThrowIfCancelled(
        ExternalStorageReferenceCodec.decode(builder, codec), cancellationToken)) {
      return message;
    }
    @SuppressWarnings("unchecked")
    T decoded = (T) builder.build();
    return runner.retrieve(decoded, cancellationToken);
  }

  private ExternalStorageOperations() {}
}
