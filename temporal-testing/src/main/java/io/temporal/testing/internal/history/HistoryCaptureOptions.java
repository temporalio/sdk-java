package io.temporal.testing.internal.history;

/** Shared capture switch without an optional JUnit4 or JUnit5 dependency. */
public final class HistoryCaptureOptions {
  private HistoryCaptureOptions() {}

  public static boolean enabled() {
    return directory() != null;
  }

  static String directory() {
    String quarantine = quarantineDirectory();
    if (quarantine != null) {
      return quarantine;
    }
    String property = System.getProperty("temporal.test.historyDir");
    String value = property == null ? System.getenv("TEMPORAL_TEST_HISTORY_DIR") : property;
    return value == null || value.trim().isEmpty() ? null : value;
  }

  static String quarantineDirectory() {
    String property = System.getProperty("temporal.test.historyQuarantineDir");
    String value =
        property == null ? System.getenv("TEMPORAL_TEST_HISTORY_QUARANTINE_DIR") : property;
    if (value == null || value.trim().isEmpty()) {
      return null;
    }
    captureSession();
    return value;
  }

  static boolean requiresHostFinalization() {
    return quarantineDirectory() != null;
  }

  static String captureSession() {
    String property = System.getProperty("temporal.test.historyCaptureSession");
    String value =
        property == null ? System.getenv("TEMPORAL_TEST_HISTORY_CAPTURE_SESSION") : property;
    if (value == null || !value.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
      throw new IllegalArgumentException("Host quarantine requires a fresh capture-session UUID.");
    }
    return value;
  }
}
