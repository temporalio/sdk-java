package io.temporal.client.nexus;

import static io.temporal.testUtils.Eventually.assertEventually;
import static org.junit.Assume.assumeTrue;

import com.uber.m3.tally.RootScopeBuilder;
import io.temporal.client.NexusClient;
import io.temporal.client.NexusClientOptions;
import io.temporal.client.StartNexusOperationOptions;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.common.reporter.TestStatsReporter;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.payload.storage.InMemoryPayloadCache;
import io.temporal.payload.storage.PayloadCache;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.testing.CloudTestExclusion.RequiresCloudProvisioning;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.MetricsType;
import io.temporal.workflow.shared.EchoNexusServiceImpl;
import io.temporal.workflow.shared.TestNexusServices;
import io.temporal.workflow.shared.TestWorkflows;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/** A Nexus client records payload cache metrics tagged with its namespace. */
@CloudTestExclusionNote("Cloud CI does not provision the Nexus permissions required by this test.")
@Category(RequiresCloudProvisioning.class)
public class NexusPayloadCacheMetricsTest {

  private final TestStorageDriver driver = TestStorageDriver.named("nexus-client-metrics");
  private final ExternalStorage storage =
      ExternalStorage.newBuilder().setDriver(driver).setPayloadSizeThreshold(0).build();
  private final PayloadCache cache = new InMemoryPayloadCache();
  private final TestStatsReporter reporter = new TestStatsReporter();

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(PlaceholderWorkflowImpl.class)
          .setNexusServiceImplementation(new EchoNexusServiceImpl())
          .setWorkflowClientOptions(
              WorkflowClientOptions.newBuilder()
                  .setExternalStorage(storage)
                  .setPayloadCache(cache)
                  .build())
          .setMetricsScope(
              new RootScopeBuilder()
                  .reporter(reporter)
                  .reportEvery(com.uber.m3.util.Duration.ofMillis(10)))
          .build();

  @Before
  public void requireStandaloneNexusSupport() {
    assumeTrue(
        "server does not support standalone Nexus operations",
        testWorkflowRule.isUseExternalService());
  }

  @Test
  public void nexusClientRecordsHitsWithNamespaceTags() {
    String namespace = testWorkflowRule.getWorkflowClient().getOptions().getNamespace();
    NexusClient nexusClient =
        NexusClient.newInstance(
            testWorkflowRule.getWorkflowServiceStubs(),
            NexusClientOptions.newBuilder()
                .setNamespace(namespace)
                .setExternalStorage(storage)
                .setPayloadCache(cache)
                .build());

    String result =
        nexusClient
            .newNexusServiceClient(
                TestNexusServices.TestNexusService1.class,
                testWorkflowRule.getNexusEndpoint().getSpec().getName())
            .execute(
                TestNexusServices.TestNexusService1::operation,
                StartNexusOperationOptions.newBuilder().setId(UUID.randomUUID().toString()).build(),
                "hello");

    Assert.assertEquals("echo:hello", result);
    Map<String, String> clientTags = MetricsTag.defaultTags(namespace);
    assertEventually(
        Duration.ofSeconds(2),
        () ->
            reporter.assertCounter(
                MetricsType.PAYLOAD_CACHE_LOOKUP_HIT_COUNTER, clientTags, hits -> hits >= 1));
  }

  public static class PlaceholderWorkflowImpl implements TestWorkflows.TestWorkflow1 {
    @Override
    public String execute(String input) {
      return input;
    }
  }
}
