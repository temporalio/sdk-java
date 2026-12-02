package io.temporal.client;

import static io.temporal.testUtils.Eventually.assertEventually;
import static org.junit.Assume.assumeTrue;

import com.uber.m3.tally.RootScopeBuilder;
import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import io.temporal.client.schedules.Schedule;
import io.temporal.client.schedules.ScheduleActionStartWorkflow;
import io.temporal.client.schedules.ScheduleClient;
import io.temporal.client.schedules.ScheduleClientOptions;
import io.temporal.client.schedules.ScheduleHandle;
import io.temporal.client.schedules.ScheduleIntervalSpec;
import io.temporal.client.schedules.ScheduleOptions;
import io.temporal.client.schedules.ScheduleSpec;
import io.temporal.client.schedules.ScheduleState;
import io.temporal.common.reporter.TestStatsReporter;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.payload.storage.InMemoryPayloadCache;
import io.temporal.payload.storage.PayloadCache;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.MetricsType;
import io.temporal.workflow.shared.TestWorkflows;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

/** Activity and Schedule clients record payload cache metrics tagged with their namespace. */
public class PayloadCacheClientMetricsTest {

  private final TestStorageDriver driver = TestStorageDriver.named("client-metrics");
  private final ExternalStorage storage =
      ExternalStorage.newBuilder().setDriver(driver).setPayloadSizeThreshold(0).build();
  private final PayloadCache cache = new InMemoryPayloadCache();
  private final TestStatsReporter reporter = new TestStatsReporter();

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(PlaceholderWorkflowImpl.class)
          .setActivityImplementations(new EchoActivityImpl())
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
  public void requireRealServer() {
    assumeTrue(
        "test server does not support standalone activities or schedules",
        SDKTestWorkflowRule.useExternalService);
  }

  @Test
  public void activityClientRecordsHitsWithNamespaceTags() {
    ActivityClient activityClient =
        ActivityClient.newInstance(
            testWorkflowRule.getWorkflowServiceStubs(),
            ActivityClientOptions.newBuilder()
                .setNamespace(namespace())
                .setExternalStorage(storage)
                .setPayloadCache(cache)
                .build());

    String result =
        activityClient.execute(
            EchoActivity.class,
            EchoActivity::echo,
            StartActivityOptions.newBuilder()
                .setId("payload-cache-metrics-" + UUID.randomUUID())
                .setTaskQueue(testWorkflowRule.getTaskQueue())
                .setScheduleToCloseTimeout(Duration.ofSeconds(10))
                .build(),
            "hello");

    Assert.assertEquals("echo: hello", result);
    assertClientHitRecorded();
  }

  @Test
  public void scheduleClientRecordsHitsWithNamespaceTags() {
    ScheduleClient scheduleClient =
        ScheduleClient.newInstance(
            testWorkflowRule.getWorkflowServiceStubs(),
            ScheduleClientOptions.newBuilder()
                .setNamespace(namespace())
                .setExternalStorage(storage)
                .setPayloadCache(cache)
                .build());
    String scheduleId = UUID.randomUUID().toString();
    Schedule schedule =
        Schedule.newBuilder()
            .setAction(
                ScheduleActionStartWorkflow.newBuilder()
                    .setWorkflowType("TestWorkflow1")
                    .setArguments("scheduled")
                    .setOptions(
                        WorkflowOptions.newBuilder()
                            .setWorkflowId("workflow-" + scheduleId)
                            .setTaskQueue(testWorkflowRule.getTaskQueue())
                            .build())
                    .build())
            .setSpec(
                ScheduleSpec.newBuilder()
                    .setIntervals(
                        Collections.singletonList(new ScheduleIntervalSpec(Duration.ofMinutes(1))))
                    .build())
            .setState(ScheduleState.newBuilder().setPaused(true).build())
            .build();

    ScheduleHandle handle =
        scheduleClient.createSchedule(scheduleId, schedule, ScheduleOptions.newBuilder().build());
    try {
      ScheduleActionStartWorkflow action =
          (ScheduleActionStartWorkflow) handle.describe().getSchedule().getAction();
      Assert.assertEquals("scheduled", action.getArguments().get(0, String.class));
    } finally {
      handle.delete();
    }
    assertClientHitRecorded();
  }

  private void assertClientHitRecorded() {
    Map<String, String> clientTags = MetricsTag.defaultTags(namespace());
    assertEventually(
        Duration.ofSeconds(2),
        () ->
            reporter.assertCounter(
                MetricsType.PAYLOAD_CACHE_LOOKUP_HIT_COUNTER, clientTags, hits -> hits >= 1));
  }

  private String namespace() {
    return testWorkflowRule.getWorkflowClient().getOptions().getNamespace();
  }

  @ActivityInterface
  public interface EchoActivity {
    @ActivityMethod(name = "PayloadCacheMetricsEcho")
    String echo(String input);
  }

  public static class EchoActivityImpl implements EchoActivity {
    @Override
    public String echo(String input) {
      return "echo: " + input;
    }
  }

  public static class PlaceholderWorkflowImpl implements TestWorkflows.TestWorkflow1 {
    @Override
    public String execute(String input) {
      return input;
    }
  }
}
