package io.temporal.testing.internal.history;

import com.google.gson.Gson;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.history.v1.History;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.serviceclient.Version;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Replays historical factories using the SDK on the supplied classpath. */
public final class ReplayMain {
  private ReplayMain() {}

  public static void main(String[] arguments) throws Exception {
    if (arguments.length == 1 && "--identity".equals(arguments[0])) {
      printIdentity();
      return;
    }
    if (arguments.length < 2) {
      throw new IllegalArgumentException("Usage: ReplayMain FACTORY CASE_DIRECTORY...");
    }
    verifyRuntime();
    List<Path> paths = new ArrayList<>();
    for (int i = 1; i < arguments.length; i++) {
      paths.add(Paths.get(arguments[i]));
    }
    try {
      List<Map<String, String>> results =
          replayGroup(arguments[0], paths, ReplayMain.class.getClassLoader());
      int failures = 0;
      for (Map<String, String> result : results) {
        if ("pass".equals(result.get("status"))) {
          System.out.println("PASS " + result.get("case"));
        } else if ("skip_no_completed_task".equals(result.get("status"))) {
          System.out.println("SKIP no completed workflow task: " + result.get("case"));
        } else {
          failures++;
          System.err.println("FAIL replay " + result.get("case") + ": " + result.get("error"));
        }
      }
      if (failures != 0) {
        System.exit(1);
      }
    } catch (Throwable error) {
      System.err.println("FAIL factory " + arguments[0] + ": " + error);
      error.printStackTrace();
      System.exit(1);
    }
  }

  static void verifyRuntime() throws Exception {
    String expected = System.getProperty("temporal.history.expectedSdkVersion");
    if (expected != null && !expected.equals(Version.LIBRARY_VERSION)) {
      throw new IllegalArgumentException(
          "Expected SDK " + expected + ", loaded " + Version.LIBRARY_VERSION);
    }
    for (Class<?> type :
        new Class<?>[] {
          io.temporal.client.WorkflowClient.class,
          io.temporal.worker.Worker.class,
          io.temporal.worker.WorkerFactory.class,
          io.temporal.workflow.Workflow.class
        }) {
      checkOrigin(type, "temporal.history.expectedSdkCodeSource");
    }
    checkOrigin(Version.class, "temporal.history.expectedServiceCodeSource");
    checkOrigin(
        io.temporal.serviceclient.WorkflowServiceStubs.class,
        "temporal.history.expectedServiceCodeSource");
    printIdentity();
  }

  static List<Map<String, String>> replayGroup(
      String factoryName, List<Path> paths, ClassLoader loader) throws Exception {
    ReplayFactory factory =
        (ReplayFactory) Class.forName(factoryName, true, loader).getConstructor().newInstance();
    String endpoint = nexusEndpoint(factory, readManifest(paths.get(0)));
    List<Map<String, String>> results = new ArrayList<>();
    // Results are not committed until cleanup succeeds; a hanging close is a group failure.
    try (ReplayFactory.Session session = createSession(factory, endpoint)) {
      for (Path directory : paths) {
        Map<String, String> result = new LinkedHashMap<>();
        result.put("case", directory.toString());
        try {
          Map<?, ?> manifest = readManifest(directory);
          if (!Objects.equals(endpoint, nexusEndpoint(factory, manifest))) {
            throw new IllegalArgumentException(
                "Nexus cases with different endpoints require separate sessions.");
          }
          checkNamespace(session, (String) manifest.get("namespace"));
          byte[] bytes = Files.readAllBytes(directory.resolve("history.json"));
          if (!digest(bytes).equals(manifest.get("history_sha256"))) {
            throw new IllegalArgumentException("History checksum mismatch");
          }
          byte[] protobuf = Files.readAllBytes(directory.resolve("history.pb"));
          if (!digest(protobuf).equals(manifest.get("history_protobuf_sha256"))) {
            throw new IllegalArgumentException("Protobuf history checksum mismatch");
          }
          WorkflowExecutionHistory history =
              new WorkflowExecutionHistory(
                  History.parseFrom(protobuf), (String) manifest.get("workflow_id"));
          if (history.getEvents().stream()
              .noneMatch(
                  event -> event.getEventType() == EventType.EVENT_TYPE_WORKFLOW_TASK_COMPLETED)) {
            result.put("status", "skip_no_completed_task");
          } else {
            session.replay(history);
            result.put("status", "pass");
          }
        } catch (Throwable error) {
          result.put("status", "fail");
          result.put("error", error.toString());
          error.printStackTrace();
        }
        results.add(result);
      }
    }
    return results;
  }

  static String digest(byte[] bytes) throws Exception {
    StringBuilder result = new StringBuilder();
    for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) {
      result.append(String.format("%02x", value & 0xff));
    }
    return result.toString();
  }

  private static void checkOrigin(Class<?> type, String property) throws Exception {
    String expected = System.getProperty(property);
    if (expected != null
        && !Paths.get(URI.create(expected))
            .toRealPath()
            .equals(
                Paths.get(type.getProtectionDomain().getCodeSource().getLocation().toURI())
                    .toRealPath())) {
      throw new IllegalStateException("Wrong SDK code source for " + type.getName());
    }
  }

  static void checkNamespace(ReplayFactory.Session session, String expected) {
    String actual = session.namespace();
    if (expected == null || !expected.equals(actual)) {
      throw new IllegalArgumentException(
          "Replay client namespace " + actual + " does not match recorded namespace " + expected);
    }
  }

  static String nexusEndpoint(ReplayFactory factory, Map<?, ?> manifest) {
    Object value = manifest.get("nexus_endpoint");
    if (factory instanceof ReplayFactory.WithNexusEndpoint) {
      if (!(value instanceof String) || ((String) value).trim().isEmpty()) {
        throw new IllegalArgumentException(
            "Nexus case is missing its required recorded nexus_endpoint.");
      }
      return (String) value;
    }
    if (value != null) {
      throw new IllegalArgumentException(
          "Recorded Nexus configuration requires an endpoint-aware factory.");
    }
    return null;
  }

  static ReplayFactory.Session createSession(ReplayFactory factory, String endpoint)
      throws Exception {
    if (factory instanceof ReplayFactory.WithNexusEndpoint) {
      if (endpoint == null || endpoint.trim().isEmpty()) {
        throw new IllegalArgumentException("Nexus replay requires an explicit recorded endpoint.");
      }
      return ((ReplayFactory.WithNexusEndpoint) factory).create(endpoint);
    }
    if (endpoint != null) {
      throw new IllegalArgumentException(
          "Recorded Nexus configuration requires an endpoint-aware factory.");
    }
    return factory.create();
  }

  static Map<?, ?> readManifest(Path directory) throws Exception {
    return new Gson()
        .fromJson(
            new String(
                Files.readAllBytes(directory.resolve("manifest.json")), StandardCharsets.UTF_8),
            Map.class);
  }

  private static void printIdentity() {
    System.out.println("Replay SDK: " + Version.LIBRARY_VERSION);
    System.out.println(
        "Replay SDK code: "
            + io.temporal.client.WorkflowClient.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation());
    System.out.println(
        "Replay service code: "
            + Version.class.getProtectionDomain().getCodeSource().getLocation());
  }
}
