package io.temporal.internal.worker;

import com.google.common.collect.ImmutableMap;
import com.uber.m3.tally.RootScopeBuilder;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.enums.v1.WorkflowTaskFailedCause;
import io.temporal.api.failure.v1.Failure;
import io.temporal.api.history.v1.WorkflowTaskFailedEventAttributes;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowOptions;
import io.temporal.common.reporter.TestStatsReporter;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.testing.CloudTestExclusion.NeedsCloudAdaptation;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.MetricsType;
import io.temporal.worker.WorkerMetricsTag;
import io.temporal.workflow.shared.TestWorkflows;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@CloudTestExclusionNote(
    "Cloud envconfig replaces the custom external storage option used by this test.")
@Category(NeedsCloudAdaptation.class)
public class WorkflowWorkerExternalStorageFailureTest {

  private static final TestStorageDriver driver = TestStorageDriver.named("wf-flaky");

  private static final ExternalStorage storage =
      ExternalStorage.newBuilder().setDriver(driver).setPayloadSizeThreshold(0).build();

  private final TestStatsReporter reporter = new TestStatsReporter();

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(EchoWorkflowImpl.class)
          .setWorkflowClientOptions(
              WorkflowClientOptions.newBuilder().setExternalStorage(storage).build())
          .setMetricsScope(
              new RootScopeBuilder()
                  .reporter(reporter)
                  .reportEvery(com.uber.m3.util.Duration.ofMillis(10)))
          .build();

  @Before
  public void resetDriver() {
    driver.reset();
  }

  @Test
  public void aFailedOutboundStoreFailsTheWorkflowTaskInsteadOfTimingOut() throws Exception {
    String workflowId = "extstore-wft-" + UUID.randomUUID();
    String input = "wft-store-" + UUID.randomUUID();
    driver.failStoresContaining("echo: " + input, 1);

    TestWorkflows.TestWorkflow1 workflow =
        testWorkflowRule
            .getWorkflowClient()
            .newWorkflowStub(
                TestWorkflows.TestWorkflow1.class,
                WorkflowOptions.newBuilder()
                    .setTaskQueue(testWorkflowRule.getTaskQueue())
                    .setWorkflowId(workflowId)
                    .build());
    WorkflowClient.start(workflow::execute, input);

    awaitEvent(workflowId, EventType.EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED);

    Assert.assertEquals(
        "expected exactly one injected store failure", 1, driver.injectedFailures.get());
    assertReportedAsStorageFailure(workflowId);
  }

  @Test
  public void aFailedInboundRetrieveFailsTheWorkflowTaskAsAStorageFailure() throws Exception {
    String workflowId = "extstore-wft-retrieve-" + UUID.randomUUID();
    driver.failRetrieves(1);

    TestWorkflows.TestWorkflow1 workflow =
        testWorkflowRule
            .getWorkflowClient()
            .newWorkflowStub(
                TestWorkflows.TestWorkflow1.class,
                WorkflowOptions.newBuilder()
                    .setTaskQueue(testWorkflowRule.getTaskQueue())
                    .setWorkflowId(workflowId)
                    .build());
    WorkflowClient.start(workflow::execute, "wft-retrieve-" + UUID.randomUUID());

    awaitEvent(workflowId, EventType.EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED);

    Assert.assertEquals(
        "expected exactly one injected retrieve failure", 1, driver.injectedFailures.get());
    assertReportedAsStorageFailure(workflowId);
  }

  @Test
  public void aRetrieveFailingOnALaterAttemptIsCountedAsAStorageFailure() throws Exception {
    String workflowId = "extstore-wft-retrieve-retry-" + UUID.randomUUID();
    driver.failRetrieves(2);

    TestWorkflows.TestWorkflow1 workflow =
        testWorkflowRule
            .getWorkflowClient()
            .newWorkflowStub(
                TestWorkflows.TestWorkflow1.class,
                WorkflowOptions.newBuilder()
                    .setTaskQueue(testWorkflowRule.getTaskQueue())
                    .setWorkflowId(workflowId)
                    // A failure on a later attempt isn't reported, so the task has to time out.
                    .setWorkflowTaskTimeout(Duration.ofSeconds(1))
                    .build());
    WorkflowClient.start(workflow::execute, "wft-retrieve-retry-" + UUID.randomUUID());

    awaitEvent(workflowId, EventType.EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED);

    Assert.assertEquals(
        "expected two injected retrieve failures", 2, driver.injectedFailures.get());
    awaitCounter(MetricsType.WORKFLOW_TASK_EXECUTION_FAILURE_COUNTER, storageFailureTags(), 2);
  }

  private void assertReportedAsStorageFailure(String workflowId) throws InterruptedException {
    WorkflowTaskFailedEventAttributes failed =
        testWorkflowRule
            .getHistoryEvent(workflowId, EventType.EVENT_TYPE_WORKFLOW_TASK_FAILED)
            .getWorkflowTaskFailedEventAttributes();
    Failure failure = failed.getFailure();
    Assert.assertTrue(
        "the driver's error must be the failure's cause, got: " + failure.getCause().getMessage(),
        failure.getCause().getMessage().contains("storage unavailable"));
    Assert.assertEquals(
        WorkflowTaskFailedCause.WORKFLOW_TASK_FAILED_CAUSE_EXTERNAL_STORAGE_FAILURE,
        failed.getCause());
    Assert.assertEquals(
        "ExternalStorageException", failed.getFailure().getApplicationFailureInfo().getType());
    Assert.assertTrue(
        "a reported failure must not leave a workflow task timeout in history",
        testWorkflowRule
            .getHistoryEvents(workflowId, EventType.EVENT_TYPE_WORKFLOW_TASK_TIMED_OUT)
            .isEmpty());
    awaitCounter(MetricsType.WORKFLOW_TASK_EXECUTION_FAILURE_COUNTER, storageFailureTags(), 1);
  }

  private Map<String, String> storageFailureTags() {
    return ImmutableMap.<String, String>builder()
        .putAll(
            MetricsTag.defaultTags(
                testWorkflowRule.getWorkflowClient().getOptions().getNamespace()))
        .put(MetricsTag.WORKER_TYPE, WorkerMetricsTag.WorkerType.WORKFLOW_WORKER.getValue())
        .put(MetricsTag.TASK_QUEUE, testWorkflowRule.getTaskQueue())
        .put(MetricsTag.WORKFLOW_TYPE, "TestWorkflow1")
        .put(MetricsTag.TASK_FAILURE_TYPE, MetricsTag.TASK_FAILURE_VALUE_EXTERNAL_STORAGE_ERROR)
        .buildKeepingLast();
  }

  /** Waits for the reporter to receive {@code expected}, as it reports on an interval. */
  private void awaitCounter(String name, Map<String, String> tags, long expected)
      throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
    while (true) {
      try {
        reporter.assertCounter(name, tags, expected);
        return;
      } catch (AssertionError e) {
        if (System.nanoTime() > deadline) {
          throw e;
        }
        Thread.sleep(20);
      }
    }
  }

  @Test
  public void aStoreFailingOnALaterAttemptIsCountedAndRetriedAfterATimeout() throws Exception {
    String workflowId = "extstore-wft-retry-" + UUID.randomUUID();
    String input = "wft-retry-" + UUID.randomUUID();
    driver.failStoresContaining("echo: " + input, 2);

    TestWorkflows.TestWorkflow1 workflow =
        testWorkflowRule
            .getWorkflowClient()
            .newWorkflowStub(
                TestWorkflows.TestWorkflow1.class,
                WorkflowOptions.newBuilder()
                    .setTaskQueue(testWorkflowRule.getTaskQueue())
                    .setWorkflowId(workflowId)
                    // A failure on a later attempt isn't reported, so the task has to time out.
                    .setWorkflowTaskTimeout(Duration.ofSeconds(1))
                    .build());
    WorkflowClient.start(workflow::execute, input);

    awaitEvent(workflowId, EventType.EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED);

    Assert.assertEquals("expected two injected store failures", 2, driver.injectedFailures.get());
    awaitCounter(MetricsType.WORKFLOW_TASK_EXECUTION_FAILURE_COUNTER, storageFailureTags(), 2);
  }

  private void awaitEvent(String workflowId, EventType eventType) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
    while (System.nanoTime() < deadline) {
      if (!testWorkflowRule.getHistoryEvents(workflowId, eventType).isEmpty()) {
        return;
      }
      Thread.sleep(100);
    }
    Assert.fail("timed out waiting for " + eventType + " on " + workflowId);
  }

  public static class EchoWorkflowImpl implements TestWorkflows.TestWorkflow1 {
    @Override
    public String execute(String input) {
      return "echo: " + input;
    }
  }
}
