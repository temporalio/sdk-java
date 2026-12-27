package io.temporal.internal.payload.storage;

import io.temporal.api.common.v1.Payload;
import io.temporal.payload.codec.PayloadCodec;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nonnull;

/**
 * Test codec that leaves payloads unchanged, and fails on as many external storage references as it
 * is told to.
 */
public final class ReferenceFailingCodec implements PayloadCodec {
  public static final String MESSAGE = "payload codec unavailable";

  private final AtomicInteger encodeFailures = new AtomicInteger();
  private final AtomicInteger decodeFailures = new AtomicInteger();

  /** Fails encoding the next {@code count} references. */
  public void failEncodes(int count) {
    encodeFailures.set(count);
  }

  /** Fails decoding the next {@code count} encoded references. */
  public void failDecodes(int count) {
    decodeFailures.set(count);
  }

  @Override
  @Nonnull
  public List<Payload> encode(@Nonnull List<Payload> payloads) {
    for (Payload payload : payloads) {
      if (ExternalStorageReferences.isReference(payload)
          && !ExternalStorageReferences.isMarked(payload)) {
        failIfArmed(encodeFailures);
      }
    }
    return payloads;
  }

  @Override
  @Nonnull
  public List<Payload> decode(@Nonnull List<Payload> payloads) {
    for (Payload payload : payloads) {
      if (ExternalStorageReferences.isMarked(payload)) {
        failIfArmed(decodeFailures);
      }
    }
    return payloads;
  }

  private static void failIfArmed(AtomicInteger failures) {
    if (failures.getAndUpdate(remaining -> Math.max(0, remaining - 1)) > 0) {
      throw new IllegalStateException(MESSAGE);
    }
  }
}
