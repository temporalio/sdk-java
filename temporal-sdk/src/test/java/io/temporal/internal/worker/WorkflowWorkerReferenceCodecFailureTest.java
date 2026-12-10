package io.temporal.internal.worker;

import static io.temporal.payload.storage.ExternalStorageTestUtils.encodingReferences;

import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableMap;
import com.uber.m3.tally.RootScopeBuilder;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.enums.v1.WorkflowTaskFailedCause;
import io.temporal.api.failure.v1.Failure;
import io.temporal.api.history.v1.WorkflowTaskFailedEventAttributes;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowQueryException;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.common.reporter.TestStatsReporter;
import io.temporal.internal.payload.storage.ReferenceFailingCodec;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.testing.CloudTestExclusion.NeedsCloudAdaptation;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.MetricsType;
import io.temporal.worker.WorkerMetricsTag;
import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/**
 * A payload codec that fails on an external storage reference fails a workflow task as a codec that
 * fails on any other payload does, not as external storage.
 */
@CloudTestExclusionNote(
    "Cloud envconfig replaces the custom external storage option used by this test.")
@Category(NeedsCloudAdaptation.class)
public class WorkflowWorkerReferenceCodecFailureTest {

  // The worker's codec. Workflows are started by a client whose codec never fails.
  private final ReferenceFailingCodec codec = new ReferenceFailingCodec();
  private final TestStorageDriver driver = TestStorageDriver.create();
  private final TestStatsReporter reporter = new TestStatsReporter();

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(AwaitingWorkflowImpl.class)
          .setWorkflowClientOptions(
              WorkflowClientOptions.newBuilder()
                  .setDataConverter(converter(codec))
                  .setExternalStorage(
                      encodingReferences(
                              ExternalStorage.newBuilder()
                                  .setDriver(driver)
                                  .setPayloadSizeThreshold(0))
                          .build())
                  .build())
          .setMetricsScope(
              new RootScopeBuilder()
                  .reporter(reporter)
                  .reportEvery(com.uber.m3.util.Duration.ofMillis(10)))
          .build();

  @Test
  public void aCodecFailingOnACompletionReferenceFailsTheTaskAsACodecFailure() throws Exception {
    String workflowId = "reference-codec-completion-" + UUID.randomUUID();
    codec.failEncodes(1);

    start(workflowId, "proceed");

    awaitEvent(workflowId, EventType.EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED);
    assertReportedAsCodecFailure(workflowId);
  }

  @Test
  public void aCodecFailingOnATaskReferenceFailsTheTaskAsACodecFailure() throws Exception {
    String workflowId = "reference-codec-task-" + UUID.randomUUID();
    codec.failDecodes(1);

    start(workflowId, "proceed");

    awaitEvent(workflowId, EventType.EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED);
    assertReportedAsCodecFailure(workflowId);
  }

  @Test
  public void aCodecFailingOnAQueryResultReferenceFailsTheQuery() throws Exception {
    String workflowId = "reference-codec-query-" + UUID.randomUUID();
    AwaitingWorkflow workflow = start(workflowId, "wait");
    awaitEvent(workflowId, EventType.EVENT_TYPE_WORKFLOW_TASK_COMPLETED);
    codec.failEncodes(1);

    WorkflowQueryException e = Assert.assertThrows(WorkflowQueryException.class, workflow::status);

    Assert.assertTrue(
        "the query must fail with the codec's error, got: " + Throwables.getStackTraceAsString(e),
        Throwables.getStackTraceAsString(e).contains(ReferenceFailingCodec.MESSAGE));
    Assert.assertEquals("waiting", workflow.status());
  }

  /** Starts a workflow, which waits for a signal if {@code input} is {@code "wait"}. */
  private AwaitingWorkflow start(String workflowId, String input) {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    WorkflowClient starter =
        WorkflowClient.newInstance(
            client.getWorkflowServiceStubs(),
            client.getOptions().toBuilder()
                .setDataConverter(converter(new ReferenceFailingCodec()))
                .build());
    AwaitingWorkflow workflow =
        starter.newWorkflowStub(
            AwaitingWorkflow.class,
            WorkflowOptions.newBuilder()
                .setTaskQueue(testWorkflowRule.getTaskQueue())
                .setWorkflowId(workflowId)
                .build());
    WorkflowClient.start(workflow::execute, input);
    return workflow;
  }

  private static DataConverter converter(ReferenceFailingCodec codec) {
    return new CodecDataConverter(
        DefaultDataConverter.STANDARD_INSTANCE, Collections.singletonList(codec));
  }

  private void assertReportedAsCodecFailure(String workflowId) throws InterruptedException {
    WorkflowTaskFailedEventAttributes failed =
        testWorkflowRule
            .getHistoryEvent(workflowId, EventType.EVENT_TYPE_WORKFLOW_TASK_FAILED)
            .getWorkflowTaskFailedEventAttributes();
    Assert.assertEquals(
        WorkflowTaskFailedCause.WORKFLOW_TASK_FAILED_CAUSE_WORKFLOW_WORKER_UNHANDLED_FAILURE,
        failed.getCause());
    Failure failure = failed.getFailure();
    Assert.assertEquals(ReferenceFailingCodec.MESSAGE, failure.getMessage());
    Assert.assertEquals(
        IllegalStateException.class.getName(), failure.getApplicationFailureInfo().getType());
    Assert.assertEquals("no storage operation may fail", 0, driver.injectedFailures.get());
    Assert.assertTrue(
        "a reported failure must not leave a workflow task timeout in history",
        testWorkflowRule
            .getHistoryEvents(workflowId, EventType.EVENT_TYPE_WORKFLOW_TASK_TIMED_OUT)
            .isEmpty());
    awaitCounter(failureTags(MetricsTag.TASK_FAILURE_VALUE_WORKFLOW_ERROR));
    reporter.assertNoMetric(
        MetricsType.WORKFLOW_TASK_EXECUTION_FAILURE_COUNTER,
        failureTags(MetricsTag.TASK_FAILURE_VALUE_EXTERNAL_STORAGE_ERROR));
  }

  private Map<String, String> failureTags(String failureType) {
    return ImmutableMap.<String, String>builder()
        .putAll(
            MetricsTag.defaultTags(
                testWorkflowRule.getWorkflowClient().getOptions().getNamespace()))
        .put(MetricsTag.WORKER_TYPE, WorkerMetricsTag.WorkerType.WORKFLOW_WORKER.getValue())
        .put(MetricsTag.TASK_QUEUE, testWorkflowRule.getTaskQueue())
        .put(MetricsTag.WORKFLOW_TYPE, "AwaitingWorkflow")
        .put(MetricsTag.TASK_FAILURE_TYPE, failureType)
        .buildKeepingLast();
  }

  /** Waits for the reporter to count one failure, as it reports on an interval. */
  private void awaitCounter(Map<String, String> tags) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
    while (true) {
      try {
        reporter.assertCounter(MetricsType.WORKFLOW_TASK_EXECUTION_FAILURE_COUNTER, tags, 1);
        return;
      } catch (AssertionError e) {
        if (System.nanoTime() > deadline) {
          throw e;
        }
        Thread.sleep(20);
      }
    }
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

  @WorkflowInterface
  public interface AwaitingWorkflow {
    @WorkflowMethod
    String execute(String input);

    @SignalMethod
    void proceed();

    @QueryMethod
    String status();
  }

  public static class AwaitingWorkflowImpl implements AwaitingWorkflow {
    private boolean proceeded;

    @Override
    public String execute(String input) {
      Workflow.await(() -> proceeded || !input.equals("wait"));
      return "done: " + input;
    }

    @Override
    public void proceed() {
      proceeded = true;
    }

    @Override
    public String status() {
      return "waiting";
    }
  }
}
