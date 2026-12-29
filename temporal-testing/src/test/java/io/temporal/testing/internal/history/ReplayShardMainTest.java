package io.temporal.testing.internal.history;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.history.v1.History;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.history.v1.WorkflowExecutionStartedEventAttributes;
import io.temporal.common.WorkflowExecutionHistory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReplayShardMainTest {
  private static final String CLOSED = "temporal.history.shard.fixture.closed";

  public static class FreshFactory implements ReplayFactory {
    private static int sessions;

    @Override
    public Session create() {
      HistoryCollector.checkServer(
          true,
          io.temporal.serviceclient.WorkflowServiceStubsOptions.newBuilder()
              .setTarget("127.0.0.1:7333")
              .build());
      if (++sessions != 1) {
        throw new IllegalStateException("Application statics leaked between groups");
      }
      return new Session() {
        @Override
        public String namespace() {
          return "UnitTest";
        }

        @Override
        public void replay(WorkflowExecutionHistory history) {}

        @Override
        public void close() {
          System.setProperty(CLOSED, "" + (Integer.parseInt(System.getProperty(CLOSED, "0")) + 1));
        }
      };
    }
  }

  @Test
  void groupsHaveFreshApplicationStaticsAndCloseTheirSessions(@TempDir Path temporary)
      throws Exception {
    String previous = System.getProperty(CLOSED);
    ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
    System.setProperty(CLOSED, "0");
    try {
      ReplayShardMain.Group group = fixture(temporary);
      assertEquals("pass", ReplayShardMain.replay(group).get(0).get("status"));
      assertEquals("pass", ReplayShardMain.replay(group).get(0).get("status"));
      assertEquals("2", System.getProperty(CLOSED));
      assertSame(previousLoader, Thread.currentThread().getContextClassLoader());
    } finally {
      if (previous == null) {
        System.clearProperty(CLOSED);
      } else {
        System.setProperty(CLOSED, previous);
      }
    }
  }

  @Test
  void applicationLoaderReusesParentSdkAndSessionAbi(@TempDir Path temporary) throws Exception {
    try (ReplayShardMain.ApplicationLoader loader =
        new ReplayShardMain.ApplicationLoader(
            new java.net.URL[] {
              ReplayShardMainTest.class.getProtectionDomain().getCodeSource().getLocation()
            })) {
      assertSame(ReplayFactory.class, loader.loadClass(ReplayFactory.class.getName()));
      assertSame(
          io.temporal.client.WorkflowClient.class,
          loader.loadClass(io.temporal.client.WorkflowClient.class.getName()));
      assertNotSame(FreshFactory.class, loader.loadClass(FreshFactory.class.getName()));
    }
  }

  private static ReplayShardMain.Group fixture(Path directory) throws Exception {
    History history =
        History.newBuilder()
            .addEvents(
                HistoryEvent.newBuilder()
                    .setEventId(1)
                    .setEventType(EventType.EVENT_TYPE_WORKFLOW_EXECUTION_STARTED)
                    .setWorkflowExecutionStartedEventAttributes(
                        WorkflowExecutionStartedEventAttributes.getDefaultInstance()))
            .addEvents(
                HistoryEvent.newBuilder()
                    .setEventId(2)
                    .setEventType(EventType.EVENT_TYPE_WORKFLOW_TASK_COMPLETED))
            .build();
    byte[] json =
        new WorkflowExecutionHistory(history, "fixture")
            .toJson(true)
            .getBytes(StandardCharsets.UTF_8);
    byte[] protobuf = history.toByteArray();
    Files.write(directory.resolve("history.json"), json);
    Files.write(directory.resolve("history.pb"), protobuf);
    Map<String, Object> manifest = new HashMap<>();
    manifest.put("namespace", "UnitTest");
    manifest.put("workflow_id", "fixture");
    manifest.put("replay_factory", FreshFactory.class.getName());
    manifest.put("replay_environment", Collections.emptyMap());
    manifest.put("history_sha256", HistoryCollector.digest(json));
    manifest.put("history_protobuf_sha256", HistoryCollector.digest(protobuf));
    Files.write(
        directory.resolve("manifest.json"),
        new Gson().toJson(manifest).getBytes(StandardCharsets.UTF_8));
    ReplayShardMain.Group group = new ReplayShardMain.Group();
    group.factory = FreshFactory.class.getName();
    group.cases = Collections.singletonList(directory.toString());
    group.environment = Collections.emptyMap();
    group.applicationPaths =
        java.util.Arrays.asList(
            Paths.get(
                    ReplayShardMainTest.class
                        .getProtectionDomain()
                        .getCodeSource()
                        .getLocation()
                        .toURI())
                .toString(),
            Paths.get(
                    HistoryCollector.class
                        .getProtectionDomain()
                        .getCodeSource()
                        .getLocation()
                        .toURI())
                .toString());
    return group;
  }
}
