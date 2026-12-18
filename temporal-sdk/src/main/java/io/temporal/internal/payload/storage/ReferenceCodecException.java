package io.temporal.internal.payload.storage;

import io.temporal.api.common.v1.Payload;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.codec.PayloadCodecException;
import java.util.List;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Thrown in a worker when the payload codec fails while encoding or decoding an external storage
 * reference. The worker reports {@link #getCause() the codec's failure} as it reports a codec that
 * fails on any other payload, not as an external storage failure.
 */
public final class ReferenceCodecException extends RuntimeException {

  /**
   * Returns {@code codec}, throwing its failures as {@link ReferenceCodecException}. A worker codes
   * references with it, so that it can tell the codec failing from external storage failing.
   */
  public static @Nullable PayloadCodec thrownBy(@Nullable PayloadCodec codec) {
    return codec == null ? null : new FailureMarkingCodec(codec);
  }

  private ReferenceCodecException(Throwable cause) {
    super(cause.getMessage(), cause);
  }

  private static final class FailureMarkingCodec implements PayloadCodec {
    private final PayloadCodec codec;

    FailureMarkingCodec(PayloadCodec codec) {
      this.codec = codec;
    }

    @Override
    @Nonnull
    public List<Payload> encode(@Nonnull List<Payload> payloads) {
      List<Payload> encoded;
      try {
        encoded = codec.encode(payloads);
      } catch (RuntimeException e) {
        throw new ReferenceCodecException(e);
      }
      if (encoded.size() != payloads.size()) {
        throw new ReferenceCodecException(
            new PayloadCodecException(
                "Payload codec returned "
                    + encoded.size()
                    + " payloads for "
                    + payloads.size()
                    + " external storage references"));
      }
      return encoded;
    }

    @Override
    @Nonnull
    public List<Payload> decode(@Nonnull List<Payload> payloads) {
      try {
        return codec.decode(payloads);
      } catch (RuntimeException e) {
        throw new ReferenceCodecException(e);
      }
    }
  }
}
