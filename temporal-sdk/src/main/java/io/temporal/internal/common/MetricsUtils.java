package io.temporal.internal.common;

import com.uber.m3.tally.Scope;
import io.temporal.serviceclient.MetricsTag;

public final class MetricsUtils {
  private MetricsUtils() {}

  /** Counts one task failed for exceeding the payload error limits on {@code counter}. */
  public static void countPayloadsTooLargeFailure(Scope metricsScope, String counter) {
    countTaskFailure(metricsScope, counter, MetricsTag.TASK_FAILURE_VALUE_PAYLOADS_TOO_LARGE);
  }

  /** Counts one task failed because of external storage on {@code counter}. */
  public static void countExternalStorageFailure(Scope metricsScope, String counter) {
    countTaskFailure(metricsScope, counter, MetricsTag.TASK_FAILURE_VALUE_EXTERNAL_STORAGE_ERROR);
  }

  /** Counts one activity task failure that has no more specific reason on {@code counter}. */
  public static void countActivityError(Scope metricsScope, String counter) {
    countTaskFailure(metricsScope, counter, MetricsTag.TASK_FAILURE_VALUE_ACTIVITY_ERROR);
  }

  private static void countTaskFailure(Scope metricsScope, String counter, String failureType) {
    MetricsTag.tagged(metricsScope, MetricsTag.TASK_FAILURE_TYPE, failureType)
        .counter(counter)
        .inc(1);
  }
}
