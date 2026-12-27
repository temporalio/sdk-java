package io.temporal.internal.worker;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.ByteString;
import com.uber.m3.tally.NoopScope;
import com.uber.m3.tally.RootScopeBuilder;
import com.uber.m3.tally.Scope;
import com.uber.m3.util.ImmutableMap;
import io.grpc.Status;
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
import io.temporal.client.ActivityWorkerShutdownException;
import io.temporal.common.CancellationToken;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.common.reporter.TestStatsReporter;
import io.temporal.internal.payload.storage.ExternalStorageOperations;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.payload.storage.ReferenceFailingCodec;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.payload.storage.PayloadCache;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.worker.MetricsType;
import io.temporal.worker.tuning.FixedSizeSlotSupplier;
import io.temporal.worker.tuning.PollerBehaviorSimpleMaximum;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.annotation.Nullable;
import org.junit.Test;
import org.mockito.stubbing.Answer;

public class ActivityWorkerExternalStorageCauseTest {

  private final TestStatsReporter reporter = new TestStatsReporter();
  private final TestStorageDriver driver = TestStorageDriver.create();
  private final ExternalStorageRunner storage =
      ExternalStorageRunner.create(
          ExternalStorage.newBuilder().setDriver(driver).setPayloadSizeThreshold(0).build(),
          "default",
          PayloadCache.disabled(),
          new NoopScope());
  private final ReferenceFailingCodec codec = new ReferenceFailingCodec();
  private final ExternalStorageRunner encodingStorage =
      ExternalStorageRunner.create(
          ExternalStorage.newBuilder().setDriver(driver).setPayloadSizeThreshold(0).build(),
          "default",
          PayloadCache.disabled(),
          new NoopScope());
  private final DataConverter codecConverter =
      new CodecDataConverter(
          DefaultDataConverter.STANDARD_INSTANCE, Collections.singletonList(codec));

  @Test
  public void aFailedResultStoreIsReportedAsAStorageFailure() throws Exception {
    driver.failStores(1);

    RespondActivityTaskFailedRequest sent = runOneActivityTask(activityTask());

    assertStorageFailure(sent);
  }

  @Test
  public void aFailedInputRetrieveIsReportedAsAStorageFailure() throws Exception {
    PollActivityTaskQueueResponse task = activityTaskWithStoredInput();
    driver.failRetrieves(1);

    RespondActivityTaskFailedRequest sent = runOneActivityTask(task);

    assertStorageFailure(sent);
  }

  /**
   * A forced shutdown cancels in-flight external storage. The task is failed as a worker shutdown,
   * not as a storage failure, so that it is retried without waiting for its timeout.
   */
  @Test
  public void aRetrieveCancelledByAForcedShutdownIsReportedAsAWorkerShutdown() throws Exception {
    PollActivityTaskQueueResponse task = activityTaskWithStoredInput();
    driver.neverAnswers();
    RunningWorker running = new RunningWorker(task).start();

    awaitTrue("the retrieve must be reached", () -> driver.retrieves.get() > 0);
    running.shutdown(true);

    verify(running.handler, never()).handle(any(), any(), anyBoolean());
    assertWorkerShutdownFailure(running);
  }

  @Test
  public void aStoreCancelledByAForcedShutdownIsReportedAsAWorkerShutdown() throws Exception {
    driver.neverAnswers();
    RunningWorker running = new RunningWorker(activityTask()).start();

    awaitTrue("the store must be reached", () -> driver.stores.get() > 0);
    running.shutdown(true);

    assertWorkerShutdownFailure(running);
  }

  /**
   * The shutdown's interrupt also cancels a reply that does not involve storage, which must not
   * turn the activity's result into a worker shutdown.
   */
  @Test
  public void aReplyCancelledByAForcedShutdownIsNotReportedAsAWorkerShutdown() throws Exception {
    RunningWorker running = new RunningWorker(activityTask(), null);
    CountDownLatch replied = new CountDownLatch(1);
    when(running.blockingStub.respondActivityTaskCompleted(
            any(RespondActivityTaskCompletedRequest.class)))
        .thenAnswer(
            invocation -> {
              replied.countDown();
              throw Status.CANCELLED.withDescription("Thread interrupted").asRuntimeException();
            });
    running.worker.storageCancellation.cancel();

    running.start();
    assertTrue("the result must be replied", replied.await(10, TimeUnit.SECONDS));
    running.shutdown(false);

    verify(running.futureStub, never()).respondActivityTaskFailed(any());
    verify(running.blockingStub, never()).respondActivityTaskFailed(any());
  }

  /** Storage breaking while the worker shuts down is still a storage failure. */
  @Test
  public void aRetrieveFailingDuringAForcedShutdownIsStillReported() throws Exception {
    PollActivityTaskQueueResponse task = activityTaskWithStoredInput();
    driver.failRetrieves(1);
    RunningWorker running = new RunningWorker(task);
    running.worker.storageCancellation.cancel();

    RespondActivityTaskFailedRequest sent = running.start().awaitFailure();

    assertStorageFailure(sent);
  }

  @Test
  public void aCodecFailingOnTheResultReferenceIsReportedAsACodecFailure() throws Exception {
    codec.failEncodes(1);

    RespondActivityTaskFailedRequest sent =
        new RunningWorker(activityTask(), encodingStorage, codecConverter).start().awaitFailure();

    assertCodecFailure(sent);
  }

  @Test
  public void aCodecFailingOnAnInputReferenceIsReportedAsACodecFailure() throws Exception {
    PollActivityTaskQueueResponse.Builder task = activityTaskWithStoredInput().toBuilder();
    ExternalStorageOperations.encodeReferences(encodingStorage, task, codec);
    codec.failDecodes(1);
    RunningWorker running = new RunningWorker(task.build(), encodingStorage, codecConverter);

    RespondActivityTaskFailedRequest sent = running.start().awaitFailure();

    verify(running.handler, never()).handle(any(), any(), anyBoolean());
    assertCodecFailure(sent);
  }

  /** The task fails as it does when the codec fails on the activity's own result. */
  private void assertCodecFailure(RespondActivityTaskFailedRequest sent)
      throws InterruptedException {
    assertEquals(ActivityTaskFailedCause.ACTIVITY_TASK_FAILED_CAUSE_UNSPECIFIED, sent.getCause());
    Failure failure = sent.getFailure();
    assertEquals(ReferenceFailingCodec.MESSAGE, failure.getMessage());
    assertEquals(
        IllegalStateException.class.getName(), failure.getApplicationFailureInfo().getType());
    awaitCounter(
        MetricsType.ACTIVITY_EXEC_FAILED_COUNTER,
        new ImmutableMap.Builder<String, String>()
            .putAll(failureTags(MetricsTag.TASK_FAILURE_VALUE_ACTIVITY_ERROR))
            .put(MetricsTag.EXCEPTION, IllegalStateException.class.getSimpleName())
            .build());
    reporter.assertNoMetric(
        MetricsType.ACTIVITY_EXEC_FAILED_COUNTER,
        failureTags(MetricsTag.TASK_FAILURE_VALUE_EXTERNAL_STORAGE_ERROR));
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
        failureTags(MetricsTag.TASK_FAILURE_VALUE_EXTERNAL_STORAGE_ERROR));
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

  private void assertWorkerShutdownFailure(RunningWorker running) throws InterruptedException {
    RespondActivityTaskFailedRequest sent = running.reportedFailure();
    assertEquals(ActivityTaskFailedCause.ACTIVITY_TASK_FAILED_CAUSE_UNSPECIFIED, sent.getCause());
    Failure failure = sent.getFailure();
    assertEquals(
        ActivityWorkerShutdownException.class.getName(),
        failure.getApplicationFailureInfo().getType());
    assertFalse(failure.getApplicationFailureInfo().getNonRetryable());
    verify(running.blockingStub, never()).respondActivityTaskCompleted(any());
    awaitCounter(
        MetricsType.ACTIVITY_EXEC_FAILED_COUNTER,
        new ImmutableMap.Builder<String, String>()
            .putAll(failureTags(MetricsTag.TASK_FAILURE_VALUE_ACTIVITY_ERROR))
            .put(MetricsTag.EXCEPTION, "ActivityWorkerShutdownException")
            .build());
    reporter.assertNoMetric(
        MetricsType.ACTIVITY_EXEC_FAILED_COUNTER,
        failureTags(MetricsTag.TASK_FAILURE_VALUE_EXTERNAL_STORAGE_ERROR));
  }

  private static Map<String, String> failureTags(String failureReason) {
    return new ImmutableMap.Builder<String, String>()
        .put("worker_type", "ActivityWorker")
        .put("workflow_type", "Workflow")
        .put("activity_type", "Activity")
        .put(MetricsTag.TASK_FAILURE_TYPE, failureReason)
        .build();
  }

  private static void awaitTrue(String message, BooleanSupplier condition)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean()) {
      assertTrue(message, System.nanoTime() < deadline);
      Thread.sleep(10);
    }
  }

  private PollActivityTaskQueueResponse activityTaskWithStoredInput() {
    PollActivityTaskQueueResponse.Builder task =
        activityTask().toBuilder().setInput(Payloads.newBuilder().addPayloads(payload("input")));
    storage.store(task, null, null, CancellationToken.none());
    return task.build();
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
    return new RunningWorker(task).start().awaitFailure();
  }

  /** A worker that polls {@code task} once, and whose handler completes it with a result. */
  private final class RunningWorker {
    final WorkflowServiceGrpc.WorkflowServiceBlockingStub blockingStub =
        mock(WorkflowServiceGrpc.WorkflowServiceBlockingStub.class);
    final WorkflowServiceGrpc.WorkflowServiceFutureStub futureStub =
        mock(WorkflowServiceGrpc.WorkflowServiceFutureStub.class);
    final ActivityTaskHandler handler = mock(ActivityTaskHandler.class);
    final ActivityWorker worker;
    private final CountDownLatch blockPolls = new CountDownLatch(1);
    private final CountDownLatch failed = new CountDownLatch(1);
    private final List<RespondActivityTaskFailedRequest> reported = new CopyOnWriteArrayList<>();

    RunningWorker(PollActivityTaskQueueResponse task) {
      this(task, storage);
    }

    RunningWorker(PollActivityTaskQueueResponse task, ExternalStorageRunner storageRunner) {
      this(task, storageRunner, null);
    }

    RunningWorker(
        PollActivityTaskQueueResponse task,
        ExternalStorageRunner storageRunner,
        @Nullable DataConverter dataConverter) {
      WorkflowServiceStubs service = mock(WorkflowServiceStubs.class);
      when(service.getServerCapabilities())
          .thenReturn(() -> GetSystemInfoResponse.Capabilities.getDefaultInstance());
      when(service.blockingStub()).thenReturn(blockingStub);
      when(blockingStub.withOption(any(), any())).thenReturn(blockingStub);
      when(blockingStub.pollActivityTaskQueue(any(PollActivityTaskQueueRequest.class)))
          .thenReturn(task)
          .thenAnswer(
              (Answer<PollActivityTaskQueueResponse>)
                  invocation -> {
                    blockPolls.await();
                    return null;
                  });
      when(blockingStub.respondActivityTaskFailed(any(RespondActivityTaskFailedRequest.class)))
          .thenAnswer(
              (Answer<RespondActivityTaskFailedResponse>)
                  invocation -> {
                    // Like a real blocking call, which an interrupt cancels.
                    if (Thread.currentThread().isInterrupted()) {
                      throw Status.CANCELLED
                          .withDescription("Thread interrupted")
                          .asRuntimeException();
                    }
                    record(invocation.getArgument(0));
                    return RespondActivityTaskFailedResponse.getDefaultInstance();
                  });
      when(service.futureStub()).thenReturn(futureStub);
      when(futureStub.withOption(any(), any())).thenReturn(futureStub);
      when(futureStub.respondActivityTaskFailed(any(RespondActivityTaskFailedRequest.class)))
          .thenAnswer(
              (Answer<ListenableFuture<RespondActivityTaskFailedResponse>>)
                  invocation -> {
                    record(invocation.getArgument(0));
                    return Futures.immediateFuture(
                        RespondActivityTaskFailedResponse.getDefaultInstance());
                  });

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
      worker =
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
                  .setDataConverter(dataConverter)
                  .setExternalStorageRunner(storageRunner)
                  .build(),
              handler,
              new FixedSizeSlotSupplier<>(10),
              new NamespaceCapabilities());
    }

    RunningWorker start() {
      assertTrue(worker.start());
      return this;
    }

    void shutdown(boolean interruptTasks) throws Exception {
      worker.shutdown(new ShutdownManager(), interruptTasks).get();
      blockPolls.countDown();
    }

    /** Waits for the worker to report the task failed, then shuts it down. */
    RespondActivityTaskFailedRequest awaitFailure() throws Exception {
      RespondActivityTaskFailedRequest sent = reportedFailure();
      shutdown(false);
      return sent;
    }

    /** Waits for the worker to report the task failed, and returns the one failure it reported. */
    RespondActivityTaskFailedRequest reportedFailure() throws InterruptedException {
      assertTrue("the task must be reported failed", failed.await(10, TimeUnit.SECONDS));
      assertEquals(1, reported.size());
      return reported.get(0);
    }

    private void record(RespondActivityTaskFailedRequest request) {
      reported.add(request);
      failed.countDown();
    }
  }
}
