package io.temporal.testing.internal.history;

import com.google.gson.Gson;
import io.temporal.api.history.v1.History;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.serviceclient.Version;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Map;

/** Runs one historical committed factory per JVM, using the SDK on the supplied classpath. */
public final class ReplayMain {
  private ReplayMain() {}

  public static void main(String[] arguments) throws Exception {
    if (arguments.length < 2) {
      throw new IllegalArgumentException("Usage: ReplayMain FACTORY CASE_DIRECTORY...");
    }
    String expected = System.getProperty("temporal.history.expectedSdkVersion");
    if (expected != null && !expected.equals(Version.LIBRARY_VERSION)) {
      throw new IllegalArgumentException(
          "Expected SDK " + expected + ", loaded " + Version.LIBRARY_VERSION);
    }
    System.out.println("Replay SDK: " + Version.LIBRARY_VERSION);
    System.out.println(
        "Replay SDK code: "
            + io.temporal.client.WorkflowClient.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation());
    int failures = 0;
    try (ReplayFactory.Session session =
        ((ReplayFactory) Class.forName(arguments[0]).getConstructor().newInstance()).create()) {
      for (int i = 1; i < arguments.length; i++) {
        Path directory = Paths.get(arguments[i]);
        try {
          Map<?, ?> manifest =
              new Gson()
                  .fromJson(
                      new String(
                          Files.readAllBytes(directory.resolve("manifest.json")),
                          StandardCharsets.UTF_8),
                      Map.class);
          byte[] bytes = Files.readAllBytes(directory.resolve("history.json"));
          if (!HistoryCollector.digest(bytes).equals(manifest.get("history_sha256"))) {
            throw new IllegalArgumentException("History checksum mismatch");
          }
          byte[] protobuf = Files.readAllBytes(directory.resolve("history.pb"));
          if (!HistoryCollector.digest(protobuf).equals(manifest.get("history_protobuf_sha256"))) {
            throw new IllegalArgumentException("Protobuf history checksum mismatch");
          }
          WorkflowExecutionHistory history =
              new WorkflowExecutionHistory(
                  History.parseFrom(protobuf), (String) manifest.get("workflow_id"));
          if (!HistoryCollector.hasCompletedTask(history)) {
            System.out.println("SKIP no completed workflow task: " + directory);
            continue;
          }
          session.replay(history);
          System.out.println("PASS " + directory);
        } catch (Throwable error) {
          failures++;
          System.err.println("FAIL replay " + directory + ": " + error);
          error.printStackTrace();
        }
      }
    } catch (Throwable error) {
      System.err.println("FAIL factory " + arguments[0] + ": " + error);
      error.printStackTrace();
      System.exit(1);
    }
    if (failures != 0) {
      System.exit(1);
    }
  }
}
