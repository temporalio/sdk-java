package io.temporal.internal.common;

import io.temporal.api.failure.v1.Failure;
import io.temporal.common.converter.Values;
import io.temporal.failure.ApplicationErrorCategory;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.CanceledFailure;
import io.temporal.internal.payload.limits.PayloadLimitViolation;
import io.temporal.internal.payload.limits.PayloadLimitViolationException;
import io.temporal.internal.payload.storage.ExternalStorageException;
import javax.annotation.Nullable;

public class FailureUtils {
  private FailureUtils() {}

  /**
   * Builds the failure a worker reports instead of a completion that exceeds the namespace's
   * payload error limits. The failure is retryable, so that a corrected workflow or activity can be
   * redeployed and continue.
   */
  public static ApplicationFailure newPayloadsTooLargeFailure(PayloadLimitViolation violation) {
    ApplicationFailure failure =
        ApplicationFailure.newBuilder()
            .setMessage(violation.getMessage())
            .setType(PayloadLimitViolationException.FAILURE_TYPE)
            .build();
    // The worker's stack trace says nothing about the oversized payload, so it is not sent.
    failure.setStackTrace(new StackTraceElement[0]);
    return failure;
  }

  /**
   * Builds the failure a worker reports for a task that failed because of external storage, with
   * the driver's error as its cause.
   *
   * @param messagePrefix says what the worker was doing, or null if {@code e}'s message says enough
   */
  public static ApplicationFailure newExternalStorageFailure(
      @Nullable String messagePrefix, ExternalStorageException e) {
    ApplicationFailure failure =
        ApplicationFailure.newBuilder()
            .setMessage(
                messagePrefix == null ? e.getMessage() : messagePrefix + ": " + e.getMessage())
            .setType(ExternalStorageException.class.getSimpleName())
            .setCause(e.getCause())
            .build();
    // The worker's stack trace says nothing about the storage failure, so it is not sent.
    failure.setStackTrace(new StackTraceElement[0]);
    return failure;
  }

  /**
   * @return whether the cancellation has any details that aren't null. The SDK's own {@link
   *     CanceledFailure}, such as the one a canceled scope throws, has a single null detail.
   */
  public static boolean hasCancellationDetails(CanceledFailure failure) {
    try {
      Values details = failure.getDetails();
      for (int i = 0; i < details.getSize(); i++) {
        if (details.get(i, Object.class) != null) {
          return true;
        }
      }
      return false;
    } catch (RuntimeException unreadable) {
      // Details that can't be read without a data converter are left to the full conversion.
      return true;
    }
  }

  public static boolean isBenignApplicationFailure(@Nullable Throwable t) {
    if (t instanceof ApplicationFailure
        && ((ApplicationFailure) t).getCategory() == ApplicationErrorCategory.BENIGN) {
      return true;
    }
    return false;
  }

  public static boolean isBenignApplicationFailure(@Nullable Failure failure) {
    if (failure != null
        && failure.getApplicationFailureInfo() != null
        && FailureUtils.categoryFromProto(failure.getApplicationFailureInfo().getCategory())
            == ApplicationErrorCategory.BENIGN) {
      return true;
    }
    return false;
  }

  public static ApplicationErrorCategory categoryFromProto(
      io.temporal.api.enums.v1.ApplicationErrorCategory protoCategory) {
    if (protoCategory == null) {
      return ApplicationErrorCategory.UNSPECIFIED;
    }
    switch (protoCategory) {
      case APPLICATION_ERROR_CATEGORY_BENIGN:
        return ApplicationErrorCategory.BENIGN;
      case APPLICATION_ERROR_CATEGORY_UNSPECIFIED:
      case UNRECOGNIZED:
      default:
        // Fallback unrecognized or unspecified proto values as UNSPECIFIED
        return ApplicationErrorCategory.UNSPECIFIED;
    }
  }

  public static io.temporal.api.enums.v1.ApplicationErrorCategory categoryToProto(
      io.temporal.failure.ApplicationErrorCategory category) {
    switch (category) {
      case BENIGN:
        return io.temporal.api.enums.v1.ApplicationErrorCategory.APPLICATION_ERROR_CATEGORY_BENIGN;
      case UNSPECIFIED:
      default:
        // Fallback to UNSPECIFIED for unknown values
        return io.temporal.api.enums.v1.ApplicationErrorCategory
            .APPLICATION_ERROR_CATEGORY_UNSPECIFIED;
    }
  }
}
