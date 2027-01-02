package io.temporal.payload.storage;

import io.temporal.api.common.v1.Payload;
import io.temporal.common.CancellationToken;
import io.temporal.common.Experimental;
import java.util.concurrent.CancellationException;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Context passed to {@link StorageDriver#store} and {@link StorageDriverSelector}.
 *
 * <p>The SDK supplies the instance a driver receives. Members added here in later releases will
 * carry a default, so an existing driver-side implementation keeps compiling and behaves as though
 * the new member were absent.
 */
@Experimental
public interface StorageDriverStoreContext {
  /**
   * Identity of the workflow, activity or Nexus operation the payload is being stored for, or
   * {@code null} when it is not available.
   */
  @Nullable
  StorageDriverTargetInfo getTarget();

  /**
   * Namespace of the client or worker performing the store, or {@code null} when it is not
   * available. Defaults to {@code null}.
   */
  @Nullable
  default String getNamespace() {
    return null;
  }

  /**
   * Token cancelled when the SDK abandons this store operation. Defaults to a token that is never
   * cancelled.
   */
  @Nonnull
  default CancellationToken<CancellationException> getCancellationToken() {
    return CancellationToken.none();
  }

  /**
   * Limits the concurrent operations this driver performs. Wrap each operation in {@link
   * StorageDriverLimiter#permit}.
   */
  @Nonnull
  default StorageDriverLimiter<Payload> getLimiter() {
    return StorageDriverLimiter.noop();
  }
}
