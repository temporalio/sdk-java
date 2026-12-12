package io.temporal.internal.payload.visitor;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Thrown when a payload has the system Nexus marker but is not a valid system Nexus envelope. A
 * failure that a visitor reports for a payload in a valid envelope does not use this type.
 */
public final class SystemPayloadException extends RuntimeException {
  /** Identifies why a marked payload is not a valid system Nexus envelope. */
  public enum Reason {
    /** The encoding metadata is not {@code binary/protobuf}. */
    UNSUPPORTED_ENCODING,
    /** The messageType metadata is empty or not set. */
    MISSING_MESSAGE_TYPE,
    /** This SDK does not know the messageType. A newer SDK version can know the type. */
    UNKNOWN_MESSAGE_TYPE,
    /** The payload data does not parse as the messageType. */
    MALFORMED_DATA
  }

  private final Reason reason;
  private final String messageType;

  SystemPayloadException(
      @Nonnull Reason reason,
      @Nonnull String messageType,
      @Nonnull String message,
      @Nullable Throwable cause) {
    super(message, cause);
    this.reason = reason;
    this.messageType = messageType;
  }

  @Nonnull
  public Reason getReason() {
    return reason;
  }

  /**
   * Returns the messageType metadata of the payload. The value is empty when the reason is {@link
   * Reason#MISSING_MESSAGE_TYPE}.
   */
  @Nonnull
  public String getMessageType() {
    return messageType;
  }
}
