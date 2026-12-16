package io.temporal.internal.payload.storage;

import io.temporal.failure.TemporalException;

/**
 * Thrown when an external storage operation fails. A worker reports a task that fails with it as
 * failed because of external storage.
 */
public class ExternalStorageException extends TemporalException {
  public ExternalStorageException(String message) {
    super(message, null);
  }

  public ExternalStorageException(String message, Throwable cause) {
    super(message, cause);
  }
}
