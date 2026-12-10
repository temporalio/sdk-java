package io.temporal.payload.storage.azureblobdriver;

import io.temporal.common.Experimental;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import javax.annotation.Nonnull;

/**
 * Provider operations used by {@link AzureBlobStorageDriver}: upload, existence check, and
 * download. Implementations must support concurrent calls and make a best-effort attempt to cancel
 * underlying work when a returned future is cancelled.
 */
@Experimental
public interface AzureBlobStorageDriverClient {
  /**
   * Creates a block blob only if absent. Success means the blob was created or already exists;
   * existing contents must never be replaced.
   */
  @Nonnull
  CompletableFuture<Void> putBlobIfAbsent(
      @Nonnull String container, @Nonnull String blobName, @Nonnull byte[] data);

  /**
   * Reports whether a blob exists. Completes with {@code false} when the blob is absent, and
   * completes exceptionally when existence cannot be determined, such as on a network or permission
   * failure.
   */
  @Nonnull
  CompletableFuture<Boolean> blobExists(@Nonnull String container, @Nonnull String blobName);

  /** Downloads a blob's bytes. A missing blob must complete exceptionally. */
  @Nonnull
  CompletableFuture<byte[]> getBlob(@Nonnull String container, @Nonnull String blobName);

  /**
   * Diagnostic metadata about the client configuration, such as {@code {"account_name":
   * "myaccount"}}, that the driver appends to request failure messages. Returns an empty map by
   * default.
   */
  @Nonnull
  default Map<String, String> describe() {
    return Collections.emptyMap();
  }
}
