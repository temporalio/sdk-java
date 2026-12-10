package io.temporal.payload.storage.azureblobdriver;

import io.temporal.common.Experimental;

/** Thrown when a {@link AzureBlobStorageDriver} store or retrieve operation fails. */
@Experimental
public class AzureBlobStorageException extends RuntimeException {
  public AzureBlobStorageException(String message) {
    super(message);
  }

  public AzureBlobStorageException(String message, Throwable cause) {
    super(message, cause);
  }
}
