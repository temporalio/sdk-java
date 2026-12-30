package io.temporal.testing.internal.history;

/** Shared capture switch without an optional JUnit4 or JUnit5 dependency. */
public final class HistoryCaptureOptions {
  private HistoryCaptureOptions() {}

  public static boolean enabled() {
    return directory() != null;
  }

  static String directory() {
    String property = System.getProperty("temporal.test.historyDir");
    String value = property == null ? System.getenv("TEMPORAL_TEST_HISTORY_DIR") : property;
    return value == null || value.trim().isEmpty() ? null : value;
  }
}
