package io.temporal.worker;

import static org.junit.Assert.assertEquals;

import io.temporal.api.worker.v1.PluginInfo;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.common.SimplePlugin;
import io.temporal.testing.CloudTestExclusion.RequiresLocalServer;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.TestWorkflowEnvironment;
import java.util.Arrays;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@CloudTestExclusionNote("This test directly creates and controls a local test service.")
@Category(RequiresLocalServer.class)
public class WorkerHeartbeatPluginsTest {

  @Test
  public void reportsFirstVersionPerPluginName() {
    SimplePlugin plugin = SimplePlugin.newBuilder("test-plugin").setVersion("1.2.3").build();
    SimplePlugin sameName = SimplePlugin.newBuilder("test-plugin").setVersion("2.0.0").build();
    SimplePlugin unversioned = SimplePlugin.newBuilder("unversioned-plugin").build();

    try (TestWorkflowEnvironment env = TestWorkflowEnvironment.newInstance()) {
      WorkflowClient client =
          WorkflowClient.newInstance(
              env.getWorkflowServiceStubs(),
              WorkflowClientOptions.newBuilder()
                  .setNamespace(env.getNamespace())
                  .setPlugins(plugin)
                  .build());
      WorkerFactory factory =
          WorkerFactory.newInstance(
              client,
              WorkerFactoryOptions.newBuilder().setPlugins(plugin, sameName, unversioned).build());
      try {
        Worker worker = factory.newWorker("test-queue");
        factory.start();

        assertEquals(
            Arrays.asList(
                PluginInfo.newBuilder().setName("test-plugin").setVersion("1.2.3").build(),
                PluginInfo.newBuilder().setName("unversioned-plugin").build()),
            worker.buildHeartbeatCallback("test-worker-group", null).get().getPluginsList());
      } finally {
        factory.shutdownNow();
      }
    }
  }
}
