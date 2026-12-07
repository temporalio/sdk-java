package io.temporal.internal.worker;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import com.uber.m3.tally.RootScopeBuilder;
import com.uber.m3.tally.Scope;
import com.uber.m3.util.ImmutableMap;
import io.temporal.api.common.v1.ActivityType;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.common.v1.WorkflowType;
import io.temporal.api.enums.v1.ActivityTaskFailedCause;
import io.temporal.api.failure.v1.Failure;
import io.temporal.api.workflowservice.v1.GetSystemInfoResponse;
import io.temporal.api.workflowservice.v1.PollActivityTaskQueueRequest;
import io.temporal.api.workflowservice.v1.PollActivityTaskQueueResponse;
import io.temporal.api.workflowservice.v1.RespondActivityTaskCompletedRequest;
import io.temporal.api.workflowservice.v1.RespondActivityTaskFailedRequest;
import io.temporal.api.workflowservice.v1.RespondActivityTaskFailedResponse;
import io.temporal.api.workflowservice.v1.WorkflowServiceGrpc;
import io.temporal.common.CancellationToken;
import io.temporal.common.reporter.TestStatsReporter;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.worker.MetricsType;
import io.temporal.worker.tuning.FixedSizeSlotSupplier;
import io.temporal.worker.tuning.PollerBehaviorSimpleMaximum;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;

public class ActivityWorkerExternalStorageCauseTest {

  private final TestStatsReporter reporter = new TestStatsReporter();
  private final TestStorageDriver driver = TestStorageDriver.create();
  private final ExternalStorageRunner storage =
      ExternalStorageRunner.create(
          ExternalStorage.newBuilder().setDriver(driver).setPayloadSizeThreshold(0).build(),
          "default");

  @Test
  public void aFailedResultStoreIsReportedAsAStorageFailure() throws Exception {
    driver.failStores(1);

    RespondActivityTaskFailedRequest sent = runOneActivityTask(activityTask());

    assertStorageFailure(sent);
  }

  @Test
  public void aFailedInputRetrieveIsReportedAsAStorageFailure() throws Exception {
    PollActivityTaskQueueResponse.Builder task =
        activityTask().toBuilder().setInput(Payloads.newBuilder().addPayloads(payload("input")));
    storage.store(task, null, null, CancellationToken.none());
    driver.failRetrieves(1);

    RespondActivityTaskFailedRequest sent = runOneActivityTask(task.build());

    assertStorageFailure(sent);
  }

  private void assertStorageFailure(RespondActivityTaskFailedRequest sent)
      throws InterruptedException {
    assertEquals(1, driver.injectedFailures.get());
    assertEquals(
        ActivityTaskFailedCause.ACTIVITY_TASK_FAILED_CAUSE_EXTERNAL_STORAGE_FAILURE,
        sent.getCause());
    Failure failure = sent.getFailure();
    assertTrue(
        "the driver's error must be the failure's cause, got: " + failure.getCause().getMessage(),
        failure.getCause().getMessage().contains("storage unavailable"));
    assertEquals("ExternalStorageException", failure.getApplicationFailureInfo().getType());
    awaitCounter(
        MetricsType.ACTIVITY_EXEC_FAILED_COUNTER,
        new ImmutableMap.Builder<String, String>()
            .put("worker_type", "ActivityWorker")
            .put("workflow_type", "Workflow")
            .put("activity_type", "Activity")
            .put(MetricsTag.TASK_FAILURE_TYPE, MetricsTag.TASK_FAILURE_VALUE_EXTERNAL_STORAGE_ERROR)
            .build());
  }

  /** Waits for the reporter to receive a count of one, as it reports on an interval. */
  private void awaitCounter(String name, Map<String, String> tags) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (true) {
      try {
        reporter.assertCounter(name, tags, 1);
        return;
      } catch (AssertionError e) {
        if (System.nanoTime() > deadline) {
          throw e;
        }
        Thread.sleep(20);
      }
    }
  }

  private static PollActivityTaskQueueResponse activityTask() {
    return PollActivityTaskQueueResponse.newBuilder()
        .setTaskToken(ByteString.copyFrom("token", StandardCharsets.UTF_8))
        .setActivityId("activity-id")
        .setActivityType(ActivityType.newBuilder().setName("Activity"))
        .setWorkflowType(WorkflowType.newBuilder().setName("Workflow"))
        .setWorkflowExecution(
            WorkflowExecution.newBuilder().setWorkflowId("workflow-id").setRunId("run-id"))
        .build();
  }

  private static Payload payload(String data) {
    return Payload.newBuilder().setData(ByteString.copyFromUtf8(data)).build();
  }

  /**
   * Polls {@code task}, whose handler completes it with a result, and returns the failure the
   * worker reports for it.
   */
  private RespondActivityTaskFailedRequest runOneActivityTask(PollActivityTaskQueueResponse task)
      throws Exception {
    WorkflowServiceStubs service = mock(WorkflowServiceStubs.class);
    when(service.getServerCapabilities())
        .thenReturn(() -> GetSystemInfoResponse.Capabilities.getDefaultInstance());
    WorkflowServiceGrpc.WorkflowServiceBlockingStub blockingStub =
        mock(WorkflowServiceGrpc.WorkflowServiceBlockingStub.class);
    when(service.blockingStub()).thenReturn(blockingStub);
    when(blockingStub.withOption(any(), any())).thenReturn(blockingStub);

    CountDownLatch blockPolls = new CountDownLatch(1);
    when(blockingStub.pollActivityTaskQueue(any(PollActivityTaskQueueRequest.class)))
        .thenReturn(task)
        .thenAnswer(
            (Answer<PollActivityTaskQueueResponse>)
                invocation -> {
                  blockPolls.await();
                  return null;
                });
    CountDownLatch failed = new CountDownLatch(1);
    when(blockingStub.respondActivityTaskFailed(any(RespondActivityTaskFailedRequest.class)))
        .thenAnswer(
            (Answer<RespondActivityTaskFailedResponse>)
                invocation -> {
                  failed.countDown();
                  return RespondActivityTaskFailedResponse.getDefaultInstance();
                });

    ActivityTaskHandler handler = mock(ActivityTaskHandler.class);
    when(handler.isAnyTypeSupported()).thenReturn(true);
    when(handler.handle(any(ActivityTask.class), any(Scope.class), anyBoolean()))
        .thenReturn(
            new ActivityTaskHandler.Result(
                "activity-id",
                RespondActivityTaskCompletedRequest.newBuilder()
                    .setResult(Payloads.newBuilder().addPayloads(payload("result")))
                    .build(),
                null,
                null,
                false));

    Scope metricsScope =
        new RootScopeBuilder()
            .reporter(reporter)
            .reportEvery(com.uber.m3.util.Duration.ofMillis(1));
    ActivityWorker worker =
        new ActivityWorker(
            service,
            "default",
            "task_queue",
            1.0,
            SingleWorkerOptions.newBuilder()
                .setIdentity("test_identity")
                .setBuildId(UUID.randomUUID().toString())
                .setWorkerInstanceKey(UUID.randomUUID().toString())
                .setPollerOptions(
                    PollerOptions.newBuilder()
                        .setPollerBehavior(new PollerBehaviorSimpleMaximum(1))
                        .build())
                .setMetricsScope(metricsScope)
                .setExternalStorageRunner(storage)
                .build(),
            handler,
            new FixedSizeSlotSupplier<>(10),
            new NamespaceCapabilities());

    assertTrue(worker.start());
    assertTrue(failed.await(10, TimeUnit.SECONDS));
    worker.shutdown(new ShutdownManager(), false).get();
    blockPolls.countDown();
    ArgumentCaptor<RespondActivityTaskFailedRequest> sent =
        ArgumentCaptor.forClass(RespondActivityTaskFailedRequest.class);
    verify(blockingStub).respondActivityTaskFailed(sent.capture());
    return sent.getValue();
  }
}
