package io.temporal.internal.worker;

import static java.nio.charset.StandardCharsets.UTF_8;
import static junit.framework.TestCase.assertEquals;
import static org.junit.Assert.*;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.common.util.concurrent.Futures;
import com.google.protobuf.ByteString;
import com.google.protobuf.MessageOrBuilder;
import com.uber.m3.tally.NoopScope;
import com.uber.m3.tally.RootScopeBuilder;
import com.uber.m3.tally.Scope;
import com.uber.m3.util.ImmutableMap;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.api.command.v1.Command;
import io.temporal.api.command.v1.CompleteWorkflowExecutionCommandAttributes;
import io.temporal.api.command.v1.CompleteWorkflowExecutionCommandAttributesOrBuilder;
import io.temporal.api.command.v1.ContinueAsNewWorkflowExecutionCommandAttributes;
import io.temporal.api.command.v1.FailWorkflowExecutionCommandAttributes;
import io.temporal.api.command.v1.FailWorkflowExecutionCommandAttributesOrBuilder;
import io.temporal.api.command.v1.ScheduleActivityTaskCommandAttributes;
import io.temporal.api.command.v1.ScheduleNexusOperationCommandAttributes;
import io.temporal.api.command.v1.SignalExternalWorkflowExecutionCommandAttributes;
import io.temporal.api.command.v1.StartChildWorkflowExecutionCommandAttributes;
import io.temporal.api.common.v1.ActivityType;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.common.v1.WorkflowType;
import io.temporal.api.enums.v1.WorkflowTaskFailedCause;
import io.temporal.api.failure.v1.ApplicationFailureInfo;
import io.temporal.api.failure.v1.Failure;
import io.temporal.api.namespace.v1.NamespaceInfo;
import io.temporal.api.query.v1.WorkflowQuery;
import io.temporal.api.sdk.v1.EventGroupMarker;
import io.temporal.api.update.v1.Input;
import io.temporal.api.update.v1.Meta;
import io.temporal.api.update.v1.Outcome;
import io.temporal.api.update.v1.Rejection;
import io.temporal.api.update.v1.RejectionOrBuilder;
import io.temporal.api.update.v1.Request;
import io.temporal.api.update.v1.Response;
import io.temporal.api.update.v1.ResponseOrBuilder;
import io.temporal.api.workflowservice.v1.*;
import io.temporal.api.workflowservice.v1.RespondQueryTaskCompletedRequest;
import io.temporal.api.workflowservice.v1.RespondWorkflowTaskFailedRequest;
import io.temporal.common.CancellationToken;
import io.temporal.common.reporter.TestStatsReporter;
import io.temporal.internal.common.InternalUtils;
import io.temporal.internal.concurrent.structured.CancelSource;
import io.temporal.internal.payload.limits.LimitClass;
import io.temporal.internal.payload.limits.LimitSeverity;
import io.temporal.internal.payload.limits.PayloadErrorLimits;
import io.temporal.internal.payload.limits.PayloadLimitViolation;
import io.temporal.internal.payload.limits.PayloadLimitViolationException;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.payload.storage.StorageOperationMetrics;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.internal.replay.ReplayWorkflow;
import io.temporal.internal.replay.ReplayWorkflowFactory;
import io.temporal.internal.replay.ReplayWorkflowTaskHandler;
import io.temporal.internal.replay.WorkflowRunTaskHandler;
import io.temporal.payload.context.NexusSerializationContext;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.payload.storage.PayloadCache;
import io.temporal.payload.storage.StorageDriverNexusInfo;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import io.temporal.payload.storage.StorageDriverWorkflowInfo;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.testUtils.Eventually;
import io.temporal.testUtils.HistoryUtils;
import io.temporal.worker.MetricsType;
import io.temporal.worker.tuning.FixedSizeSlotSupplier;
import io.temporal.worker.tuning.PollerBehaviorSimpleMaximum;
import io.temporal.worker.tuning.SlotSupplier;
import io.temporal.worker.tuning.WorkflowSlotInfo;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import javax.annotation.Nullable;
import junitparams.JUnitParamsRunner;
import junitparams.Parameters;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@RunWith(JUnitParamsRunner.class)
public class WorkflowWorkerTest {
  private static final Logger log = LoggerFactory.getLogger(WorkflowWorkerTest.class);
  private final TestStatsReporter reporter = new TestStatsReporter();
  private static final String WORKFLOW_ID = "test-workflow-id";
  private static final String RUN_ID = "test-run-id";
  private static final String WORKFLOW_TYPE = "test-workflow-type";

  @Test
  public void concurrentPollRequestLockTest() throws Exception {
    // Test that if the server sends multiple concurrent workflow tasks for the same workflow the
    // SDK holds the lock during all processing.
    WorkflowServiceStubs client = mock(WorkflowServiceStubs.class);
    when(client.getServerCapabilities())
        .thenReturn(() -> GetSystemInfoResponse.Capabilities.newBuilder().build());

    WorkflowRunLockManager runLockManager = new WorkflowRunLockManager();

    Scope metricsScope =
        new RootScopeBuilder()
            .reporter(reporter)
            .reportEvery(com.uber.m3.util.Duration.ofMillis(1));
    SlotSupplier<WorkflowSlotInfo> slotSupplier = new FixedSizeSlotSupplier<>(100);
    WorkflowExecutorCache cache = new WorkflowExecutorCache(10, runLockManager, metricsScope);

    WorkflowTaskHandler taskHandler = mock(WorkflowTaskHandler.class);
    when(taskHandler.isAnyTypeSupported()).thenReturn(true);

    EagerActivityDispatcher eagerActivityDispatcher = mock(EagerActivityDispatcher.class);
    WorkflowWorker worker =
        new WorkflowWorker(
            client,
            "default",
            "task_queue",
            "sticky_task_queue",
            SingleWorkerOptions.newBuilder()
                .setIdentity("test_identity")
                .setBuildId(UUID.randomUUID().toString())
                .setWorkerInstanceKey(UUID.randomUUID().toString())
                .setPollerOptions(
                    PollerOptions.newBuilder()
                        .setPollerBehavior(new PollerBehaviorSimpleMaximum(3))
                        .build())
                .setMetricsScope(metricsScope)
                .build(),
            runLockManager,
            cache,
            taskHandler,
            eagerActivityDispatcher,
            3,
            slotSupplier,
            new NamespaceCapabilities());

    WorkflowServiceGrpc.WorkflowServiceFutureStub futureStub =
        mock(WorkflowServiceGrpc.WorkflowServiceFutureStub.class);
    when(futureStub.shutdownWorker(any(ShutdownWorkerRequest.class)))
        .thenReturn(Futures.immediateFuture(ShutdownWorkerResponse.newBuilder().build()));

    WorkflowServiceGrpc.WorkflowServiceBlockingStub blockingStub =
        mock(WorkflowServiceGrpc.WorkflowServiceBlockingStub.class);
    when(client.blockingStub()).thenReturn(blockingStub);
    when(client.futureStub()).thenReturn(futureStub);
    when(blockingStub.withOption(any(), any())).thenReturn(blockingStub);

    PollWorkflowTaskQueueResponse pollResponse =
        PollWorkflowTaskQueueResponse.newBuilder()
            .setTaskToken(ByteString.copyFrom("token", UTF_8))
            .setWorkflowExecution(
                WorkflowExecution.newBuilder().setWorkflowId(WORKFLOW_ID).setRunId(RUN_ID).build())
            .setWorkflowType(WorkflowType.newBuilder().setName(WORKFLOW_TYPE).build())
            .build();

    CountDownLatch blockFirstPollLatch = new CountDownLatch(1);
    CountDownLatch pollTaskQueueLatch = new CountDownLatch(1);
    CountDownLatch blockPollTaskQueueLatch = new CountDownLatch(1);

    when(blockingStub.pollWorkflowTaskQueue(any(PollWorkflowTaskQueueRequest.class)))
        .thenAnswer(
            (Answer<PollWorkflowTaskQueueResponse>)
                invocation -> {
                  blockFirstPollLatch.await();
                  return pollResponse;
                })
        .thenReturn(pollResponse)
        .thenAnswer(
            (Answer<PollWorkflowTaskQueueResponse>)
                invocation -> {
                  pollTaskQueueLatch.countDown();
                  return pollResponse;
                })
        .thenAnswer(
            (Answer<PollWorkflowTaskQueueResponse>)
                invocation -> {
                  blockPollTaskQueueLatch.await();
                  return null;
                });

    CountDownLatch handleTaskLatch = new CountDownLatch(1);
    when(taskHandler.handleWorkflowTask(any(PollWorkflowTaskQueueResponse.class), any()))
        .thenAnswer(
            (Answer<WorkflowTaskHandler.Result>)
                invocation -> {
                  // Slightly larger than the lock timeout hard coded in WorkflowWorker
                  handleTaskLatch.countDown();
                  Thread.sleep(6000);

                  return new WorkflowTaskHandler.Result(
                      WORKFLOW_TYPE,
                      RespondWorkflowTaskCompletedRequest.newBuilder().build(),
                      null,
                      null,
                      null,
                      false,
                      (id) -> {
                        // verify the lock is still being held
                        assertEquals(1, runLockManager.totalLocks());
                      },
                      null);
                });

    // Mock the server responding to a workflow task complete with another workflow task
    CountDownLatch respondTaskLatch = new CountDownLatch(1);
    when(blockingStub.respondWorkflowTaskCompleted(any(RespondWorkflowTaskCompletedRequest.class)))
        .thenAnswer(
            (Answer<RespondWorkflowTaskCompletedResponse>)
                invocation -> {
                  // verify the lock is still being held
                  assertEquals(1, runLockManager.totalLocks());
                  return RespondWorkflowTaskCompletedResponse.newBuilder()
                      .setWorkflowTask(pollResponse)
                      .build();
                })
        .thenAnswer(
            (Answer<RespondWorkflowTaskCompletedResponse>)
                invocation -> {
                  // verify the lock is still being held
                  assertEquals(1, runLockManager.totalLocks());
                  respondTaskLatch.countDown();
                  return RespondWorkflowTaskCompletedResponse.newBuilder().build();
                });

    assertTrue(worker.start());
    // Unblock the first poll
    blockFirstPollLatch.countDown();
    // Wait until we have got all the polls
    pollTaskQueueLatch.await();
    // Wait until the worker handles at least one WFT
    handleTaskLatch.await();
    // Verify 3 slots have been used
    Eventually.assertEventually(
        Duration.ofSeconds(10),
        () -> {
          // Since all polls have the same runID only one should get through, the other two should
          // be
          // blocked
          assertEquals(1, runLockManager.totalLocks());
          reporter.assertGauge(
              MetricsType.WORKER_TASK_SLOTS_AVAILABLE,
              ImmutableMap.of("worker_type", "WorkflowWorker"),
              97.0);
        });
    // Wait for the worker to respond, by this time the other blocked tasks should have timed out
    respondTaskLatch.await();
    // All slots should be available
    Eventually.assertEventually(
        Duration.ofSeconds(10),
        () -> {
          // No task should have the lock anymore
          assertEquals(0, runLockManager.totalLocks());
          reporter.assertGauge(
              MetricsType.WORKER_TASK_SLOTS_AVAILABLE,
              ImmutableMap.of("worker_type", "WorkflowWorker"),
              100.0);
        });
    // Cleanup
    worker.shutdown(new ShutdownManager(), false).get();
    // Verify we only handled two tasks
    verify(taskHandler, times(2)).handleWorkflowTask(any(), any());
  }

  @Test
  public void respondWorkflowTaskFailureMetricTest() throws Exception {
    // Test that if the SDK gets a failure on RespondWorkflowTaskCompleted it does not increment
    // workflow_task_execution_failed.
    WorkflowServiceStubs client = mock(WorkflowServiceStubs.class);
    when(client.getServerCapabilities())
        .thenReturn(() -> GetSystemInfoResponse.Capabilities.newBuilder().build());

    WorkflowRunLockManager runLockManager = new WorkflowRunLockManager();

    Scope metricsScope =
        new RootScopeBuilder()
            .reporter(reporter)
            .reportEvery(com.uber.m3.util.Duration.ofMillis(1));
    WorkflowExecutorCache cache = new WorkflowExecutorCache(10, runLockManager, metricsScope);
    SlotSupplier<WorkflowSlotInfo> slotSupplier = new FixedSizeSlotSupplier<>(10);

    WorkflowTaskHandler taskHandler = mock(WorkflowTaskHandler.class);
    when(taskHandler.isAnyTypeSupported()).thenReturn(true);

    EagerActivityDispatcher eagerActivityDispatcher = mock(EagerActivityDispatcher.class);
    WorkflowWorker worker =
        new WorkflowWorker(
            client,
            "default",
            "task_queue",
            "sticky_task_queue",
            SingleWorkerOptions.newBuilder()
                .setIdentity("test_identity")
                .setBuildId(UUID.randomUUID().toString())
                .setWorkerInstanceKey(UUID.randomUUID().toString())
                .setPollerOptions(
                    PollerOptions.newBuilder()
                        .setPollerBehavior(new PollerBehaviorSimpleMaximum(1))
                        .build())
                .setMetricsScope(metricsScope)
                .build(),
            runLockManager,
            cache,
            taskHandler,
            eagerActivityDispatcher,
            3,
            slotSupplier,
            new NamespaceCapabilities());

    WorkflowServiceGrpc.WorkflowServiceFutureStub futureStub =
        mock(WorkflowServiceGrpc.WorkflowServiceFutureStub.class);
    when(futureStub.shutdownWorker(any(ShutdownWorkerRequest.class)))
        .thenReturn(Futures.immediateFuture(ShutdownWorkerResponse.newBuilder().build()));

    WorkflowServiceGrpc.WorkflowServiceBlockingStub blockingStub =
        mock(WorkflowServiceGrpc.WorkflowServiceBlockingStub.class);
    when(client.blockingStub()).thenReturn(blockingStub);
    when(client.futureStub()).thenReturn(futureStub);
    when(blockingStub.withOption(any(), any())).thenReturn(blockingStub);

    PollWorkflowTaskQueueResponse pollResponse =
        PollWorkflowTaskQueueResponse.newBuilder()
            .setTaskToken(ByteString.copyFrom("token", UTF_8))
            .setWorkflowExecution(
                WorkflowExecution.newBuilder().setWorkflowId(WORKFLOW_ID).setRunId(RUN_ID).build())
            .setWorkflowType(WorkflowType.newBuilder().setName(WORKFLOW_TYPE).build())
            .build();

    CountDownLatch pollTaskQueueLatch = new CountDownLatch(1);
    CountDownLatch blockPollTaskQueueLatch = new CountDownLatch(1);

    when(blockingStub.pollWorkflowTaskQueue(any(PollWorkflowTaskQueueRequest.class)))
        .thenReturn(pollResponse)
        .thenAnswer(
            (Answer<PollWorkflowTaskQueueResponse>)
                invocation -> {
                  pollTaskQueueLatch.countDown();
                  blockPollTaskQueueLatch.await();
                  return null;
                });
    ;

    CountDownLatch handleTaskLatch = new CountDownLatch(1);

    when(taskHandler.handleWorkflowTask(any(PollWorkflowTaskQueueResponse.class), any()))
        .thenAnswer(
            (Answer<WorkflowTaskHandler.Result>)
                invocation -> {
                  handleTaskLatch.countDown();

                  return new WorkflowTaskHandler.Result(
                      WORKFLOW_TYPE,
                      RespondWorkflowTaskCompletedRequest.newBuilder().build(),
                      null,
                      null,
                      null,
                      false,
                      null,
                      null);
                });

    when(blockingStub.respondWorkflowTaskCompleted(any(RespondWorkflowTaskCompletedRequest.class)))
        .thenThrow(new RuntimeException());

    assertTrue(worker.start());
    // Wait until we have got all the polls
    pollTaskQueueLatch.await();
    // Wait until the worker handles at least one WFT
    handleTaskLatch.await();
    // Cleanup
    worker.shutdown(new ShutdownManager(), false).get();
    // Make sure we don't report workflow task failure
    reporter.assertNoMetric(
        MetricsType.WORKFLOW_TASK_EXECUTION_FAILURE_COUNTER,
        ImmutableMap.of("worker_type", "WorkflowWorker", "workflow_type", "test-workflow-type"));
  }

  @Test
  public void resetWorkflowIdFromWorkflowTaskTest() throws Throwable {
    WorkflowServiceStubs client = mock(WorkflowServiceStubs.class);
    when(client.getServerCapabilities())
        .thenReturn(() -> GetSystemInfoResponse.Capabilities.newBuilder().build());

    WorkflowRunLockManager runLockManager = new WorkflowRunLockManager();

    Scope metricScope = new NoopScope();
    WorkflowExecutorCache cache = new WorkflowExecutorCache(1, runLockManager, metricScope);

    SlotSupplier<WorkflowSlotInfo> slotSupplier = new FixedSizeSlotSupplier<>(1);

    WorkflowTaskHandler rootTaskHandler =
        new ReplayWorkflowTaskHandler(
            "namespace",
            setUpMockWorkflowFactory(),
            cache,
            SingleWorkerOptions.newBuilder().build(),
            InternalUtils.createStickyTaskQueue("sticky", "taskQueue"),
            Duration.ofSeconds(5),
            client,
            null);
    // Queue to pass the reset event id from WorkflowTaskHandler to the test
    BlockingQueue<Long> resetEventIdQueue = new ArrayBlockingQueue<>(1);
    // Wrap the root task handler to capture the reset event id
    WorkflowTaskHandler taskHandler =
        new WorkflowTaskHandler() {
          @Override
          public WorkflowTaskHandler.Result handleWorkflowTask(
              PollWorkflowTaskQueueResponse task, StorageOperationMetrics downloadMetrics)
              throws Exception {
            WorkflowTaskHandler.Result result = rootTaskHandler.handleWorkflowTask(task, null);
            return new WorkflowTaskHandler.Result(
                result.getWorkflowType(),
                result.getTaskCompleted(),
                result.getTaskFailed(),
                result.getQueryCompleted(),
                result.getRequestRetryOptions(),
                result.isCompletionCommand(),
                (id) -> {
                  resetEventIdQueue.add(id);
                  result.getResetEventIdHandle().apply(id);
                },
                null);
          }

          @Override
          public boolean isAnyTypeSupported() {
            return rootTaskHandler.isAnyTypeSupported();
          }
        };

    EagerActivityDispatcher eagerActivityDispatcher = mock(EagerActivityDispatcher.class);
    WorkflowWorker worker =
        new WorkflowWorker(
            client,
            "default",
            "taskQueue",
            "sticky",
            SingleWorkerOptions.newBuilder()
                .setIdentity("test_identity")
                .setBuildId(UUID.randomUUID().toString())
                .setWorkerInstanceKey(UUID.randomUUID().toString())
                .setPollerOptions(
                    PollerOptions.newBuilder()
                        .setPollerBehavior(new PollerBehaviorSimpleMaximum(1))
                        .build())
                .setMetricsScope(metricScope)
                .build(),
            runLockManager,
            cache,
            taskHandler,
            eagerActivityDispatcher,
            3,
            slotSupplier,
            new NamespaceCapabilities());

    WorkflowServiceGrpc.WorkflowServiceFutureStub futureStub =
        mock(WorkflowServiceGrpc.WorkflowServiceFutureStub.class);
    when(futureStub.shutdownWorker(any(ShutdownWorkerRequest.class)))
        .thenReturn(Futures.immediateFuture(ShutdownWorkerResponse.newBuilder().build()));

    WorkflowServiceGrpc.WorkflowServiceBlockingStub blockingStub =
        mock(WorkflowServiceGrpc.WorkflowServiceBlockingStub.class);
    when(client.blockingStub()).thenReturn(blockingStub);
    when(client.futureStub()).thenReturn(futureStub);
    when(blockingStub.withOption(any(), any())).thenReturn(blockingStub);

    PollWorkflowTaskQueueResponse pollResponse =
        PollWorkflowTaskQueueResponse.newBuilder()
            .setHistory(HistoryUtils.generateWorkflowTaskWithInitialHistory().getHistory())
            .setTaskToken(ByteString.copyFrom("token", UTF_8))
            .setWorkflowExecution(
                WorkflowExecution.newBuilder().setWorkflowId(WORKFLOW_ID).setRunId(RUN_ID).build())
            .setWorkflowType(WorkflowType.newBuilder().setName(WORKFLOW_TYPE).build())
            .build();

    when(blockingStub.pollWorkflowTaskQueue(any(PollWorkflowTaskQueueRequest.class)))
        .thenReturn(pollResponse);
    RespondWorkflowTaskCompletedResponse workflowTaskResponse =
        RespondWorkflowTaskCompletedResponse.newBuilder().setResetHistoryEventId(1).build();
    when(blockingStub.respondWorkflowTaskCompleted(any(RespondWorkflowTaskCompletedRequest.class)))
        .thenReturn(workflowTaskResponse);

    assertTrue(worker.start());
    // Assert that the reset event id is received by WorkflowTaskHandler
    assertEquals(Long.valueOf(1), resetEventIdQueue.take());
    // Cleanup
    worker.shutdown(new ShutdownManager(), true).get();
  }

  private ReplayWorkflowFactory setUpMockWorkflowFactory() throws Throwable {
    ReplayWorkflow mockWorkflow = mock(ReplayWorkflow.class);
    ReplayWorkflowFactory mockFactory = mock(ReplayWorkflowFactory.class);

    when(mockFactory.getWorkflow(any(), any())).thenReturn(mockWorkflow);
    when(mockFactory.isAnyTypeSupported()).thenReturn(true);
    when(mockWorkflow.eventLoop()).thenReturn(false);
    return mockFactory;
  }

  @Test
  public void aTaskAbandonedWhileShuttingDownIsNotReported() throws Exception {
    WorkflowServiceStubs client = mock(WorkflowServiceStubs.class);
    when(client.getServerCapabilities())
        .thenReturn(() -> GetSystemInfoResponse.Capabilities.newBuilder().build());
    WorkflowRunLockManager runLockManager = new WorkflowRunLockManager();
    Scope metricsScope =
        new RootScopeBuilder()
            .reporter(reporter)
            .reportEvery(com.uber.m3.util.Duration.ofMillis(1));
    WorkflowExecutorCache cache = new WorkflowExecutorCache(10, runLockManager, metricsScope);
    WorkflowTaskHandler taskHandler = mock(WorkflowTaskHandler.class);
    when(taskHandler.isAnyTypeSupported()).thenReturn(true);

    CountDownLatch handlerEntered = new CountDownLatch(1);
    CountDownLatch releaseHandler = new CountDownLatch(1);
    CountDownLatch escaped = new CountDownLatch(1);
    CancelSource<CancellationException> storageCancellation =
        new CancelSource<>(() -> new CancellationException("Worker shutdown"));

    WorkflowWorker worker =
        new WorkflowWorker(
            client,
            "default",
            "task_queue",
            "sticky_task_queue",
            SingleWorkerOptions.newBuilder()
                .setIdentity("test_identity")
                .setBuildId(UUID.randomUUID().toString())
                .setWorkerInstanceKey(UUID.randomUUID().toString())
                .setPollerOptions(
                    PollerOptions.newBuilder()
                        .setPollerBehavior(new PollerBehaviorSimpleMaximum(1))
                        .setUncaughtExceptionHandler((thread, error) -> escaped.countDown())
                        .build())
                .setMetricsScope(metricsScope)
                .setStorageCancellation(storageCancellation.token())
                .build(),
            runLockManager,
            cache,
            taskHandler,
            mock(EagerActivityDispatcher.class),
            3,
            new FixedSizeSlotSupplier<>(10),
            new NamespaceCapabilities());

    WorkflowServiceGrpc.WorkflowServiceFutureStub futureStub =
        mock(WorkflowServiceGrpc.WorkflowServiceFutureStub.class);
    when(futureStub.shutdownWorker(any(ShutdownWorkerRequest.class)))
        .thenReturn(Futures.immediateFuture(ShutdownWorkerResponse.newBuilder().build()));
    WorkflowServiceGrpc.WorkflowServiceBlockingStub blockingStub =
        mock(WorkflowServiceGrpc.WorkflowServiceBlockingStub.class);
    when(client.blockingStub()).thenReturn(blockingStub);
    when(client.futureStub()).thenReturn(futureStub);
    when(blockingStub.withOption(any(), any())).thenReturn(blockingStub);

    PollWorkflowTaskQueueResponse pollResponse =
        PollWorkflowTaskQueueResponse.newBuilder()
            .setTaskToken(ByteString.copyFrom("token", UTF_8))
            .setWorkflowExecution(
                WorkflowExecution.newBuilder().setWorkflowId(WORKFLOW_ID).setRunId(RUN_ID).build())
            .setWorkflowType(WorkflowType.newBuilder().setName(WORKFLOW_TYPE).build())
            .build();
    CountDownLatch blockPolls = new CountDownLatch(1);
    when(blockingStub.pollWorkflowTaskQueue(any(PollWorkflowTaskQueueRequest.class)))
        .thenReturn(pollResponse)
        .thenAnswer(
            (Answer<PollWorkflowTaskQueueResponse>)
                invocation -> {
                  blockPolls.await();
                  return null;
                });

    // The task is abandoned part way through, which is what stopping storage looks like.
    when(taskHandler.handleWorkflowTask(any(PollWorkflowTaskQueueResponse.class), any()))
        .thenAnswer(
            (Answer<WorkflowTaskHandler.Result>)
                invocation -> {
                  handlerEntered.countDown();
                  try {
                    releaseHandler.await(10, TimeUnit.SECONDS);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                  throw new CancellationException("Worker shutdown");
                });

    assertTrue(worker.start());
    assertTrue(handlerEntered.await(10, TimeUnit.SECONDS));
    storageCancellation.cancel();
    CompletableFuture<Void> shutdown = worker.shutdown(new ShutdownManager(), true);
    releaseHandler.countDown();

    assertFalse(
        "abandoning a task while shutting down must not surface as an error",
        escaped.await(2, TimeUnit.SECONDS));
    verify(blockingStub, never())
        .respondWorkflowTaskFailed(any(RespondWorkflowTaskFailedRequest.class));
    assertEquals(
        "a task abandoned while shutting down must not count as a failed task",
        0,
        worker.getTaskCounter().getTotalFailed());
    shutdown.get();
  }

  @Test
  public void storageBreakingDuringAForcedShutdownIsStillReported() throws Exception {
    // Cancelling storage means we abandoned the work. Storage genuinely breaking at the same
    // moment is a different thing and must not disappear with it.
    TestStorageDriver driver = TestStorageDriver.create().failStores(1);
    Payload result = Payload.newBuilder().setData(ByteString.copyFrom("result", UTF_8)).build();
    RespondWorkflowTaskCompletedRequest taskCompleted =
        RespondWorkflowTaskCompletedRequest.newBuilder()
            .addCommands(
                Command.newBuilder()
                    .setCompleteWorkflowExecutionCommandAttributes(
                        CompleteWorkflowExecutionCommandAttributes.newBuilder()
                            .setResult(Payloads.newBuilder().addPayloads(result))))
            .build();
    CancelSource<CancellationException> storageCancellation =
        new CancelSource<>(() -> new CancellationException("Worker shutdown"));
    storageCancellation.cancel();

    runOneTask(
        driver,
        new WorkflowTaskHandler.Result(
            WORKFLOW_TYPE, taskCompleted, null, null, null, false, null, null),
        storageCancellation.token(),
        blockingStub ->
            verify(blockingStub)
                .respondWorkflowTaskFailed(any(RespondWorkflowTaskFailedRequest.class)));

    assertEquals("expected one injected store failure", 1, driver.injectedFailures.get());
  }

  @Test
  public void payloadsInAFailedWorkflowTaskAreOffloaded() throws Exception {
    TestStorageDriver driver = TestStorageDriver.create();
    Payload details = Payload.newBuilder().setData(ByteString.copyFrom("details", UTF_8)).build();
    RespondWorkflowTaskFailedRequest taskFailed =
        RespondWorkflowTaskFailedRequest.newBuilder()
            .setFailure(
                Failure.newBuilder()
                    .setMessage("boom")
                    .setApplicationFailureInfo(
                        ApplicationFailureInfo.newBuilder()
                            .setDetails(Payloads.newBuilder().addPayloads(details))))
            .build();

    ArgumentCaptor<RespondWorkflowTaskFailedRequest> sent =
        ArgumentCaptor.forClass(RespondWorkflowTaskFailedRequest.class);
    runOneTask(
        driver,
        new WorkflowTaskHandler.Result(
            WORKFLOW_TYPE, null, taskFailed, null, null, false, null, null),
        blockingStub -> verify(blockingStub).respondWorkflowTaskFailed(sent.capture()));

    assertEquals("the failure details must be offloaded", 1, driver.storedCount());
    assertNotEquals(
        "the failure details must be replaced by a reference",
        details,
        sent.getValue().getFailure().getApplicationFailureInfo().getDetails().getPayloads(0));
  }

  @Test
  public void payloadsInADirectQueryResponseAreOffloaded() throws Exception {
    TestStorageDriver driver = TestStorageDriver.create();
    Payload answer = Payload.newBuilder().setData(ByteString.copyFrom("answer", UTF_8)).build();
    RespondQueryTaskCompletedRequest queryCompleted =
        RespondQueryTaskCompletedRequest.newBuilder()
            .setQueryResult(Payloads.newBuilder().addPayloads(answer))
            .build();

    ArgumentCaptor<RespondQueryTaskCompletedRequest> sent =
        ArgumentCaptor.forClass(RespondQueryTaskCompletedRequest.class);
    runOneTask(
        driver,
        new WorkflowTaskHandler.Result(
            WORKFLOW_TYPE, null, null, queryCompleted, null, false, null, null),
        blockingStub -> verify(blockingStub).respondQueryTaskCompleted(sent.capture()));

    assertEquals("the query answer must be offloaded", 1, driver.storedCount());
    assertNotEquals(
        "the query answer must be replaced by a reference",
        answer,
        sent.getValue().getQueryResult().getPayloads(0));
  }

  @Test
  public void anOversizedCompletionIsOffloadedRatherThanFailed() throws Exception {
    TestStorageDriver driver = TestStorageDriver.create();

    runOneTask(
        driver,
        completionSizeLimit(ONE_MEGABYTE),
        oversizedCompletion(),
        blockingStub -> {
          verify(blockingStub)
              .respondWorkflowTaskCompleted(any(RespondWorkflowTaskCompletedRequest.class));
          verify(blockingStub, never())
              .respondWorkflowTaskFailed(any(RespondWorkflowTaskFailedRequest.class));
        });

    assertEquals("the oversized result must be offloaded", 1, driver.storedCount());
  }

  @Test
  public void anOversizedCompletionStillFailsWithoutExternalStorage() throws Exception {
    ArgumentCaptor<RespondWorkflowTaskFailedRequest> sent =
        ArgumentCaptor.forClass(RespondWorkflowTaskFailedRequest.class);

    runOneTask(
        null,
        completionSizeLimit(ONE_MEGABYTE),
        oversizedCompletion(),
        blockingStub -> {
          verify(blockingStub).respondWorkflowTaskFailed(sent.capture());
          verify(blockingStub, never())
              .respondWorkflowTaskCompleted(any(RespondWorkflowTaskCompletedRequest.class));
        });

    assertEquals(
        WorkflowTaskFailedCause.WORKFLOW_TASK_FAILED_CAUSE_REQUEST_TOO_LARGE,
        sent.getValue().getCause());
  }

  @Test
  public void aRunIsEvictedWhenItsCompletionExceedsTheSizeLimit() throws Exception {
    runOneTask(
        null,
        completionSizeLimit(ONE_MEGABYTE),
        oversizedCompletion(),
        blockingStub ->
            verify(blockingStub)
                .respondWorkflowTaskFailed(any(RespondWorkflowTaskFailedRequest.class)));

    assertEquals(0, taskCache.size());
  }

  @Test
  public void aLaterAttemptOverTheSizeLimitIsLeftToTimeOut() throws Exception {
    runOneTask(
        null,
        completionSizeLimit(ONE_MEGABYTE),
        oversizedCompletion(),
        CancellationToken.none(),
        2,
        blockingStub -> {},
        WorkflowWorkerTest::assertNothingReported);

    assertEquals(0, taskCache.size());
    assertTaskFailureCounted(MetricsTag.TASK_FAILURE_VALUE_REQUEST_TOO_LARGE);
  }

  @Test
  public void aLaterAttemptThatCannotBeStoredIsLeftToTimeOut() throws Exception {
    TestStorageDriver driver = TestStorageDriver.create().failStores(1);

    runOneTask(
        driver,
        new NamespaceCapabilities(),
        oversizedCompletion(),
        CancellationToken.none(),
        2,
        blockingStub -> {},
        WorkflowWorkerTest::assertNothingReported);

    assertEquals(1, driver.injectedFailures.get());
    assertEquals(0, taskCache.size());
    assertTaskFailureCounted(MetricsTag.TASK_FAILURE_VALUE_EXTERNAL_STORAGE_ERROR);
  }

  @Test
  public void aRunStaysCachedWhenItsCompletionIsWithinTheSizeLimit() throws Exception {
    runOneTask(
        null,
        completionSizeLimit(ONE_MEGABYTE),
        smallCompletion(),
        blockingStub ->
            verify(blockingStub)
                .respondWorkflowTaskCompleted(any(RespondWorkflowTaskCompletedRequest.class)));

    assertEquals(1, taskCache.size());
  }

  @Test
  public void aCompletionOverThePayloadErrorLimitFailsTheTaskRetryably() throws Exception {
    NamespaceCapabilities capabilities = payloadErrorLimits();
    ArgumentCaptor<RespondWorkflowTaskFailedRequest> sent =
        ArgumentCaptor.forClass(RespondWorkflowTaskFailedRequest.class);

    ListAppender<ILoggingEvent> logs = captureWorkerLogs();
    try {
      runOneTask(
          null,
          capabilities,
          smallCompletion(),
          CancellationToken.none(),
          1,
          blockingStub ->
              when(blockingStub.respondWorkflowTaskCompleted(
                      any(RespondWorkflowTaskCompletedRequest.class)))
                  .thenThrow(payloadLimitViolation()),
          blockingStub -> verify(blockingStub).respondWorkflowTaskFailed(sent.capture()));
    } finally {
      stopCapturingWorkerLogs(logs);
    }
    assertNoWarnings(logs);

    assertEquals(
        WorkflowTaskFailedCause.WORKFLOW_TASK_FAILED_CAUSE_PAYLOADS_TOO_LARGE,
        sent.getValue().getCause());
    Failure failure = sent.getValue().getFailure();
    assertEquals(PAYLOAD_LIMIT_ERROR_MESSAGE, failure.getMessage());
    assertEquals("PayloadsTooLarge", failure.getApplicationFailureInfo().getType());
    assertFalse(failure.getApplicationFailureInfo().getNonRetryable());
    reporter.assertCounter(
        MetricsType.WORKFLOW_TASK_EXECUTION_FAILURE_COUNTER,
        ImmutableMap.of(
            "worker_type",
            "WorkflowWorker",
            "workflow_type",
            WORKFLOW_TYPE,
            MetricsTag.TASK_FAILURE_TYPE,
            MetricsTag.TASK_FAILURE_VALUE_PAYLOADS_TOO_LARGE),
        1);
  }

  @Test
  public void aLaterAttemptOverThePayloadErrorLimitIsLeftToTimeOut() throws Exception {
    ListAppender<ILoggingEvent> logs = captureWorkerLogs();
    try {
      runOneTask(
          null,
          payloadErrorLimits(),
          smallCompletion(),
          CancellationToken.none(),
          2,
          blockingStub ->
              when(blockingStub.respondWorkflowTaskCompleted(
                      any(RespondWorkflowTaskCompletedRequest.class)))
                  .thenThrow(payloadLimitViolation()),
          blockingStub ->
              verify(blockingStub, never())
                  .respondWorkflowTaskFailed(any(RespondWorkflowTaskFailedRequest.class)));
    } finally {
      stopCapturingWorkerLogs(logs);
    }
    assertNoWarnings(logs);
    reporter.assertCounter(
        MetricsType.WORKFLOW_TASK_EXECUTION_FAILURE_COUNTER,
        ImmutableMap.of(
            "worker_type",
            "WorkflowWorker",
            "workflow_type",
            WORKFLOW_TYPE,
            MetricsTag.TASK_FAILURE_TYPE,
            MetricsTag.TASK_FAILURE_VALUE_PAYLOADS_TOO_LARGE),
        1);
  }

  @Test
  public void completionsCarryTheNamespacePayloadErrorLimits() throws Exception {
    NamespaceCapabilities capabilities = payloadErrorLimits();
    runOneTask(
        null,
        capabilities,
        smallCompletion(),
        CancellationToken.none(),
        1,
        blockingStub -> {},
        blockingStub ->
            verify(blockingStub)
                .withOption(
                    PayloadErrorLimits.CALL_OPTIONS_KEY, capabilities.getPayloadErrorLimits()));
  }

  @Test
  public void aViolationWhileReportingAFailureIsNotConverted() throws Exception {
    // Only completions are rejected for payload limits; a workflow's own failure report must not
    // be turned into a PAYLOADS_TOO_LARGE failure.
    RespondWorkflowTaskFailedRequest taskFailed =
        RespondWorkflowTaskFailedRequest.newBuilder()
            .setCause(
                WorkflowTaskFailedCause
                    .WORKFLOW_TASK_FAILED_CAUSE_WORKFLOW_WORKER_UNHANDLED_FAILURE)
            .build();
    ArgumentCaptor<RespondWorkflowTaskFailedRequest> sent =
        ArgumentCaptor.forClass(RespondWorkflowTaskFailedRequest.class);
    runOneTask(
        null,
        payloadErrorLimits(),
        new WorkflowTaskHandler.Result(
            WORKFLOW_TYPE, null, taskFailed, null, null, false, null, null),
        CancellationToken.none(),
        1,
        blockingStub -> {},
        blockingStub -> verify(blockingStub).respondWorkflowTaskFailed(sent.capture()));
    assertEquals(
        WorkflowTaskFailedCause.WORKFLOW_TASK_FAILED_CAUSE_WORKFLOW_WORKER_UNHANDLED_FAILURE,
        sent.getValue().getCause());
  }

  private static void assertNothingReported(
      WorkflowServiceGrpc.WorkflowServiceBlockingStub blockingStub) {
    verify(blockingStub, never())
        .respondWorkflowTaskCompleted(any(RespondWorkflowTaskCompletedRequest.class));
    verify(blockingStub, never())
        .respondWorkflowTaskFailed(any(RespondWorkflowTaskFailedRequest.class));
  }

  private void assertTaskFailureCounted(String failureType) {
    reporter.assertCounter(
        MetricsType.WORKFLOW_TASK_EXECUTION_FAILURE_COUNTER,
        ImmutableMap.of(
            "worker_type",
            "WorkflowWorker",
            "workflow_type",
            WORKFLOW_TYPE,
            MetricsTag.TASK_FAILURE_TYPE,
            failureType),
        1);
  }

  // The payload limit validator logs the violation, so the worker must not log it again.
  private static void assertNoWarnings(ListAppender<ILoggingEvent> logs) {
    for (ILoggingEvent event : logs.list) {
      assertFalse(
          event.getLevel() + ": " + event.getFormattedMessage(),
          event.getLevel().isGreaterOrEqual(Level.WARN));
    }
  }

  private static final String PAYLOAD_LIMIT_ERROR_MESSAGE =
      "[TMPRL1103] Attempted to upload payloads with size that exceeded the error limit.";

  private static NamespaceCapabilities payloadErrorLimits() {
    NamespaceCapabilities capabilities = new NamespaceCapabilities();
    capabilities.setFromLimits(
        NamespaceInfo.Limits.newBuilder()
            .setBlobSizeLimitError(100)
            .setMemoSizeLimitError(100)
            .build());
    return capabilities;
  }

  /** Returns what the payload limits interceptor throws for a completion over an error limit. */
  private static StatusRuntimeException payloadLimitViolation() {
    PayloadLimitViolation violation =
        new PayloadLimitViolation(
            "commands[0].complete_workflow_execution_command_attributes.result",
            LimitClass.BLOB,
            LimitSeverity.ERROR,
            1000,
            100);
    return Status.INVALID_ARGUMENT
        .withDescription(violation.getMessage())
        .withCause(new PayloadLimitViolationException(violation))
        .asRuntimeException();
  }

  private static WorkflowTaskHandler.Result smallCompletion() {
    RespondWorkflowTaskCompletedRequest taskCompleted =
        RespondWorkflowTaskCompletedRequest.newBuilder()
            .addCommands(
                Command.newBuilder()
                    .setCompleteWorkflowExecutionCommandAttributes(
                        CompleteWorkflowExecutionCommandAttributes.getDefaultInstance()))
            .build();
    return new WorkflowTaskHandler.Result(
        WORKFLOW_TYPE, taskCompleted, null, null, null, false, null, null);
  }

  private static final int ONE_MEGABYTE = 1024 * 1024;

  private static NamespaceCapabilities completionSizeLimit(long limitBytes) {
    NamespaceCapabilities capabilities = new NamespaceCapabilities();
    capabilities.setFromCapabilities(
        NamespaceInfo.Capabilities.newBuilder().setWorkflowTaskCompletionPagination(true).build());
    capabilities.setFromLimits(
        NamespaceInfo.Limits.newBuilder()
            .setWorkflowTaskCompletionSizeLimitError(limitBytes)
            .build());
    return capabilities;
  }

  private static WorkflowTaskHandler.Result oversizedCompletion() {
    Payload result =
        Payload.newBuilder()
            .setData(ByteString.copyFrom(new byte[WorkflowTaskCompletionPaginator.MAX_PAGE_BYTES]))
            .build();
    RespondWorkflowTaskCompletedRequest taskCompleted =
        RespondWorkflowTaskCompletedRequest.newBuilder()
            .addCommands(
                Command.newBuilder()
                    .setCompleteWorkflowExecutionCommandAttributes(
                        CompleteWorkflowExecutionCommandAttributes.newBuilder()
                            .setResult(Payloads.newBuilder().addPayloads(result))))
            .build();
    return new WorkflowTaskHandler.Result(
        WORKFLOW_TYPE, taskCompleted, null, null, null, false, null, null);
  }

  /** The cache of the worker that {@link #runOneTask} ran. */
  private WorkflowExecutorCache taskCache;

  /** Runs a single workflow task through a worker wired to {@code driver}, then verifies. */
  private void runOneTask(
      TestStorageDriver driver,
      WorkflowTaskHandler.Result handlerResult,
      java.util.function.Consumer<WorkflowServiceGrpc.WorkflowServiceBlockingStub> verification)
      throws Exception {
    runOneTask(driver, handlerResult, CancellationToken.none(), verification);
  }

  private void runOneTask(
      @Nullable TestStorageDriver driver,
      NamespaceCapabilities namespaceCapabilities,
      WorkflowTaskHandler.Result handlerResult,
      java.util.function.Consumer<WorkflowServiceGrpc.WorkflowServiceBlockingStub> verification)
      throws Exception {
    runOneTask(
        driver, namespaceCapabilities, handlerResult, CancellationToken.none(), verification);
  }

  private void runOneTask(
      TestStorageDriver driver,
      WorkflowTaskHandler.Result handlerResult,
      CancellationToken<CancellationException> storageCancellation,
      java.util.function.Consumer<WorkflowServiceGrpc.WorkflowServiceBlockingStub> verification)
      throws Exception {
    runOneTask(
        driver, new NamespaceCapabilities(), handlerResult, storageCancellation, verification);
  }

  private void runOneTask(
      @Nullable TestStorageDriver driver,
      NamespaceCapabilities namespaceCapabilities,
      WorkflowTaskHandler.Result handlerResult,
      CancellationToken<CancellationException> storageCancellation,
      java.util.function.Consumer<WorkflowServiceGrpc.WorkflowServiceBlockingStub> verification)
      throws Exception {
    runOneTask(
        driver,
        namespaceCapabilities,
        handlerResult,
        storageCancellation,
        1,
        blockingStub -> {},
        verification);
  }

  /**
   * @param stubSetup runs after the default stubbing, so it can override it.
   */
  private void runOneTask(
      @Nullable TestStorageDriver driver,
      NamespaceCapabilities namespaceCapabilities,
      WorkflowTaskHandler.Result handlerResult,
      CancellationToken<CancellationException> storageCancellation,
      int attempt,
      java.util.function.Consumer<WorkflowServiceGrpc.WorkflowServiceBlockingStub> stubSetup,
      java.util.function.Consumer<WorkflowServiceGrpc.WorkflowServiceBlockingStub> verification)
      throws Exception {
    WorkflowServiceStubs client = mock(WorkflowServiceStubs.class);
    when(client.getServerCapabilities())
        .thenReturn(() -> GetSystemInfoResponse.Capabilities.newBuilder().build());
    WorkflowRunLockManager runLockManager = new WorkflowRunLockManager();
    Scope metricsScope =
        new RootScopeBuilder()
            .reporter(reporter)
            .reportEvery(com.uber.m3.util.Duration.ofMillis(1));
    taskCache = new WorkflowExecutorCache(10, runLockManager, metricsScope);
    WorkflowTaskHandler taskHandler = mock(WorkflowTaskHandler.class);
    when(taskHandler.isAnyTypeSupported()).thenReturn(true);

    WorkflowWorker worker =
        new WorkflowWorker(
            client,
            "default",
            "task_queue",
            "sticky_task_queue",
            SingleWorkerOptions.newBuilder()
                .setIdentity("test_identity")
                .setBuildId(UUID.randomUUID().toString())
                .setWorkerInstanceKey(UUID.randomUUID().toString())
                .setPollerOptions(
                    PollerOptions.newBuilder()
                        .setPollerBehavior(new PollerBehaviorSimpleMaximum(1))
                        .build())
                .setMetricsScope(metricsScope)
                .setExternalStorageRunner(
                    driver == null
                        ? null
                        : ExternalStorageRunner.create(
                            ExternalStorage.newBuilder()
                                .setDriver(driver)
                                .setPayloadSizeThreshold(0)
                                .build(),
                            "default",
                            PayloadCache.disabled(),
                            new NoopScope()))
                .setStorageCancellation(storageCancellation)
                .build(),
            runLockManager,
            taskCache,
            taskHandler,
            mock(EagerActivityDispatcher.class),
            3,
            new FixedSizeSlotSupplier<>(10),
            namespaceCapabilities);

    WorkflowServiceGrpc.WorkflowServiceFutureStub futureStub =
        mock(WorkflowServiceGrpc.WorkflowServiceFutureStub.class);
    when(futureStub.shutdownWorker(any(ShutdownWorkerRequest.class)))
        .thenReturn(Futures.immediateFuture(ShutdownWorkerResponse.newBuilder().build()));
    WorkflowServiceGrpc.WorkflowServiceBlockingStub blockingStub =
        mock(WorkflowServiceGrpc.WorkflowServiceBlockingStub.class);
    when(client.blockingStub()).thenReturn(blockingStub);
    when(client.futureStub()).thenReturn(futureStub);
    when(blockingStub.withOption(any(), any())).thenReturn(blockingStub);
    when(blockingStub.respondWorkflowTaskCompleted(any(RespondWorkflowTaskCompletedRequest.class)))
        .thenReturn(RespondWorkflowTaskCompletedResponse.getDefaultInstance());
    stubSetup.accept(blockingStub);

    PollWorkflowTaskQueueResponse pollResponse =
        PollWorkflowTaskQueueResponse.newBuilder()
            .setTaskToken(ByteString.copyFrom("token", UTF_8))
            .setAttempt(attempt)
            .setWorkflowExecution(
                WorkflowExecution.newBuilder().setWorkflowId(WORKFLOW_ID).setRunId(RUN_ID).build())
            .setWorkflowType(WorkflowType.newBuilder().setName(WORKFLOW_TYPE).build())
            .build();
    CountDownLatch blockPolls = new CountDownLatch(1);
    when(blockingStub.pollWorkflowTaskQueue(any(PollWorkflowTaskQueueRequest.class)))
        .thenReturn(pollResponse)
        .thenAnswer(
            (Answer<PollWorkflowTaskQueueResponse>)
                invocation -> {
                  blockPolls.await();
                  return null;
                });

    CountDownLatch handled = new CountDownLatch(1);
    when(taskHandler.handleWorkflowTask(any(PollWorkflowTaskQueueResponse.class), any()))
        .thenAnswer(
            (Answer<WorkflowTaskHandler.Result>)
                invocation -> {
                  taskCache.addToCache(
                      pollResponse.getWorkflowExecution(), mock(WorkflowRunTaskHandler.class));
                  handled.countDown();
                  return handlerResult;
                });

    assertTrue(worker.start());
    assertTrue(handled.await(10, TimeUnit.SECONDS));
    worker.shutdown(new ShutdownManager(), false).get();
    verification.accept(blockingStub);
  }

  @Test
  public void aStoreThatFailsWhileShuttingDownIsNotTreatedAsAProblem() throws Exception {
    LoggerContext loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.setContext(loggerContext);
    logs.start();
    ch.qos.logback.classic.Logger workerLog =
        loggerContext.getLogger(WorkflowWorker.class.getName());
    workerLog.addAppender(logs);
    try {
      WorkflowServiceStubs client = mock(WorkflowServiceStubs.class);
      when(client.getServerCapabilities())
          .thenReturn(() -> GetSystemInfoResponse.Capabilities.newBuilder().build());

      WorkflowRunLockManager runLockManager = new WorkflowRunLockManager();
      Scope metricsScope =
          new RootScopeBuilder()
              .reporter(reporter)
              .reportEvery(com.uber.m3.util.Duration.ofMillis(1));
      WorkflowExecutorCache cache = new WorkflowExecutorCache(10, runLockManager, metricsScope);
      SlotSupplier<WorkflowSlotInfo> slotSupplier = new FixedSizeSlotSupplier<>(10);

      WorkflowTaskHandler taskHandler = mock(WorkflowTaskHandler.class);
      when(taskHandler.isAnyTypeSupported()).thenReturn(true);

      CountDownLatch storeEntered = new CountDownLatch(1);
      CountDownLatch releaseStore = new CountDownLatch(1);
      TestStorageDriver driver =
          TestStorageDriver.create().blockStores(storeEntered, releaseStore).cancelStores(1);
      CountDownLatch escaped = new CountDownLatch(1);
      CancelSource<CancellationException> storageCancellation =
          new CancelSource<>(() -> new CancellationException("Worker shutdown"));

      WorkflowWorker worker =
          new WorkflowWorker(
              client,
              "default",
              "task_queue",
              "sticky_task_queue",
              SingleWorkerOptions.newBuilder()
                  .setIdentity("test_identity")
                  .setBuildId(UUID.randomUUID().toString())
                  .setWorkerInstanceKey(UUID.randomUUID().toString())
                  .setPollerOptions(
                      PollerOptions.newBuilder()
                          .setPollerBehavior(new PollerBehaviorSimpleMaximum(1))
                          .setUncaughtExceptionHandler((thread, error) -> escaped.countDown())
                          .build())
                  .setMetricsScope(metricsScope)
                  .setExternalStorageRunner(
                      ExternalStorageRunner.create(
                          ExternalStorage.newBuilder()
                              .setDriver(driver)
                              .setPayloadSizeThreshold(0)
                              .build(),
                          "default",
                          PayloadCache.disabled(),
                          new NoopScope()))
                  .setStorageCancellation(storageCancellation.token())
                  .build(),
              runLockManager,
              cache,
              taskHandler,
              mock(EagerActivityDispatcher.class),
              3,
              slotSupplier,
              new NamespaceCapabilities());

      WorkflowServiceGrpc.WorkflowServiceFutureStub futureStub =
          mock(WorkflowServiceGrpc.WorkflowServiceFutureStub.class);
      when(futureStub.shutdownWorker(any(ShutdownWorkerRequest.class)))
          .thenReturn(Futures.immediateFuture(ShutdownWorkerResponse.newBuilder().build()));
      WorkflowServiceGrpc.WorkflowServiceBlockingStub blockingStub =
          mock(WorkflowServiceGrpc.WorkflowServiceBlockingStub.class);
      when(client.blockingStub()).thenReturn(blockingStub);
      when(client.futureStub()).thenReturn(futureStub);
      when(blockingStub.withOption(any(), any())).thenReturn(blockingStub);

      PollWorkflowTaskQueueResponse pollResponse =
          PollWorkflowTaskQueueResponse.newBuilder()
              .setTaskToken(ByteString.copyFrom("token", UTF_8))
              .setWorkflowExecution(
                  WorkflowExecution.newBuilder()
                      .setWorkflowId(WORKFLOW_ID)
                      .setRunId(RUN_ID)
                      .build())
              .setWorkflowType(WorkflowType.newBuilder().setName(WORKFLOW_TYPE).build())
              .build();
      CountDownLatch pollTaskQueueLatch = new CountDownLatch(1);
      CountDownLatch blockPollTaskQueueLatch = new CountDownLatch(1);
      when(blockingStub.pollWorkflowTaskQueue(any(PollWorkflowTaskQueueRequest.class)))
          .thenReturn(pollResponse)
          .thenAnswer(
              (Answer<PollWorkflowTaskQueueResponse>)
                  invocation -> {
                    pollTaskQueueLatch.countDown();
                    blockPollTaskQueueLatch.await();
                    return null;
                  });

      when(taskHandler.handleWorkflowTask(any(PollWorkflowTaskQueueResponse.class), any()))
          .thenAnswer(
              (Answer<WorkflowTaskHandler.Result>)
                  invocation ->
                      new WorkflowTaskHandler.Result(
                          WORKFLOW_TYPE,
                          RespondWorkflowTaskCompletedRequest.newBuilder()
                              .addCommands(
                                  Command.newBuilder()
                                      .setCompleteWorkflowExecutionCommandAttributes(
                                          CompleteWorkflowExecutionCommandAttributes.newBuilder()
                                              .setResult(
                                                  Payloads.newBuilder()
                                                      .addPayloads(
                                                          Payload.newBuilder()
                                                              .setData(
                                                                  ByteString.copyFrom(
                                                                      "result", UTF_8))))))
                              .build(),
                          null,
                          null,
                          null,
                          false,
                          null,
                          null));

      assertTrue(worker.start());
      assertTrue(storeEntered.await(10, TimeUnit.SECONDS));

      CompletableFuture<Void> shutdown = worker.shutdown(new ShutdownManager(), true);
      storageCancellation.cancel();
      releaseStore.countDown();

      assertFalse(
          "a store that fails while shutting down must not surface as an error on the task",
          escaped.await(2, TimeUnit.SECONDS));
      verify(blockingStub, never())
          .respondWorkflowTaskFailed(any(RespondWorkflowTaskFailedRequest.class));
      shutdown.get();

      assertFalse(
          "shutting down must not be logged as a failure to report progress",
          logs.list.stream()
              .anyMatch(
                  event ->
                      event.getLevel() == Level.WARN
                          && event.getMessage().contains("Failure while reporting")));
    } finally {
      workerLog.detachAppender(logs);
      logs.stop();
    }
  }

  /** One driver for these tests: stores in memory, and can block or fail on demand. */
  @Test
  public void deriveStorageTargetPointsSystemNexusAtTheDestinationNamespace() {
    StorageDriverWorkflowInfo caller =
        new StorageDriverWorkflowInfo("caller-ns", "caller", "caller-run", "Caller");
    SignalWithStartWorkflowExecutionRequest request =
        SignalWithStartWorkflowExecutionRequest.newBuilder()
            .setNamespace("destination-ns")
            .setWorkflowId("destination")
            .setWorkflowType(WorkflowType.newBuilder().setName("Destination"))
            .setInput(
                Payloads.newBuilder()
                    .addPayloads(Payload.newBuilder().setData(ByteString.copyFromUtf8("opaque"))))
            .build();
    Command command =
        Command.newBuilder()
            .setScheduleNexusOperationCommandAttributes(
                ScheduleNexusOperationCommandAttributes.newBuilder()
                    .setEndpoint(
                        io.temporal.internal.nexus.system.SystemNexusDataConverter.ENDPOINT)
                    .setService("temporal.api.workflowservice.v1.WorkflowService")
                    .setOperation("SignalWithStartWorkflowExecution")
                    .setInput(
                        io.temporal.internal.payload.visitor.SystemNexusPayloads.pack(request)))
            .build();

    assertEquals(
        new StorageDriverWorkflowInfo("destination-ns", "destination", null, "Destination"),
        WorkflowWorker.deriveStorageTarget(
            "caller-ns", caller, command.getScheduleNexusOperationCommandAttributes()));
    assertSame(caller, WorkflowWorker.deriveStorageTarget("caller-ns", caller, command));

    Payload summary =
        Payload.newBuilder().setData(ByteString.copyFromUtf8("caller-summary")).build();
    Payload followingSummary =
        Payload.newBuilder().setData(ByteString.copyFromUtf8("following-summary")).build();
    RespondWorkflowTaskCompletedRequest.Builder completion =
        RespondWorkflowTaskCompletedRequest.newBuilder()
            .addCommands(
                command.toBuilder()
                    .setUserMetadata(
                        io.temporal.api.sdk.v1.UserMetadata.newBuilder().setSummary(summary)))
            .addCommands(
                Command.newBuilder()
                    .setUserMetadata(
                        io.temporal.api.sdk.v1.UserMetadata.newBuilder()
                            .setSummary(followingSummary))
                    .setScheduleNexusOperationCommandAttributes(
                        ScheduleNexusOperationCommandAttributes.newBuilder()
                            .setEndpoint("ordinary-endpoint")
                            .setInput(
                                Payload.newBuilder()
                                    .setData(ByteString.copyFromUtf8("ordinary-input")))));
    java.util.Map<String, StorageDriverTargetInfo> expected = new java.util.HashMap<>();
    expected.put("caller-summary", caller);
    expected.put(
        "opaque",
        new StorageDriverWorkflowInfo("destination-ns", "destination", null, "Destination"));
    expected.put("following-summary", caller);
    expected.put("ordinary-input", new StorageDriverNexusInfo("ordinary-endpoint", null, null));
    assertEquals(expected, storageTargets("caller-ns", caller, completion, null, m -> null));
  }

  @Test
  public void deriveStorageTargetPointsNexusOperationsAtTheOperation() {
    StorageDriverWorkflowInfo caller =
        new StorageDriverWorkflowInfo("caller-ns", "caller", "caller-run", "Caller");
    // A payload marked as a system one does not make an ordinary endpoint a system one.
    ScheduleNexusOperationCommandAttributes nexus =
        ScheduleNexusOperationCommandAttributes.newBuilder()
            .setEndpoint("ordinary-endpoint")
            .setService("temporal.api.workflowservice.v1.WorkflowService")
            .setOperation("SignalWithStartWorkflowExecution")
            .setInput(
                io.temporal.internal.payload.visitor.SystemNexusPayloads.pack(
                    SignalWithStartWorkflowExecutionRequest.newBuilder()
                        .setNamespace("destination-ns")
                        .setWorkflowId("destination")
                        .build()))
            .build();

    assertEquals(
        new StorageDriverNexusInfo(
            "ordinary-endpoint",
            "temporal.api.workflowservice.v1.WorkflowService",
            "SignalWithStartWorkflowExecution"),
        WorkflowWorker.deriveStorageTarget("caller-ns", caller, nexus));
  }

  @Test
  public void deriveStorageTargetLeavesAnEmptyEndpointUnset() {
    StorageDriverWorkflowInfo caller =
        new StorageDriverWorkflowInfo("caller-ns", "caller", "caller-run", "Caller");
    ScheduleNexusOperationCommandAttributes nexus =
        ScheduleNexusOperationCommandAttributes.newBuilder()
            .setService("service")
            .setOperation("operation")
            .build();

    assertEquals(
        new StorageDriverNexusInfo(null, "service", "operation"),
        WorkflowWorker.deriveStorageTarget("caller-ns", caller, nexus));
  }

  @Test
  public void deriveStorageTargetKeepsSystemNexusWithoutADeclaredTargetOnTheCaller() {
    StorageDriverWorkflowInfo caller =
        new StorageDriverWorkflowInfo("caller-ns", "caller", "caller-run", "Caller");
    ScheduleNexusOperationCommandAttributes nexus =
        ScheduleNexusOperationCommandAttributes.newBuilder()
            .setEndpoint(io.temporal.internal.nexus.system.SystemNexusDataConverter.ENDPOINT)
            .setService("temporal.api.workflowservice.v1.WorkflowService")
            .setOperation("SignalWithStartWorkflowExecution")
            .setInput(Payload.newBuilder().setData(ByteString.copyFromUtf8("opaque")))
            .build();

    assertSame(caller, WorkflowWorker.deriveStorageTarget("caller-ns", caller, nexus));
  }

  @Test
  public void deriveStorageTargetKeepsUnknownSystemOperationsOnTheCaller() {
    StorageDriverWorkflowInfo caller =
        new StorageDriverWorkflowInfo("caller-ns", "caller", "caller-run", "Caller");
    Command command =
        Command.newBuilder()
            .setScheduleNexusOperationCommandAttributes(
                ScheduleNexusOperationCommandAttributes.newBuilder()
                    .setEndpoint(
                        io.temporal.internal.nexus.system.SystemNexusDataConverter.ENDPOINT)
                    .setService("temporal.api.workflowservice.v1.WorkflowService")
                    .setOperation("UnknownOperation")
                    .setInput(
                        io.temporal.internal.payload.visitor.SystemNexusPayloads.pack(
                            SignalWithStartWorkflowExecutionRequest.getDefaultInstance())))
            .build();

    assertSame(
        caller,
        WorkflowWorker.deriveStorageTarget(
            "caller-ns", caller, command.getScheduleNexusOperationCommandAttributes()));
  }

  @Test
  public void deriveStorageTargetPointsACompletionAtItsParent() {
    StorageDriverTargetInfo child = new StorageDriverWorkflowInfo("ns", "child", "run-1", "Child");
    StorageDriverTargetInfo parent =
        new StorageDriverWorkflowInfo("ns", "parent", "parent-run", null);
    Command command =
        Command.newBuilder()
            .setCompleteWorkflowExecutionCommandAttributes(
                CompleteWorkflowExecutionCommandAttributes.newBuilder())
            .build();

    assertEquals(
        parent,
        WorkflowWorker.deriveStorageTarget(
            "ns", child, command.getCompleteWorkflowExecutionCommandAttributes(), parent));
  }

  @Test
  public void deriveStorageTargetKeepsACompletionOnItselfWithoutAParent() {
    StorageDriverTargetInfo self =
        new StorageDriverWorkflowInfo("ns", "wf-1", "run-1", "MyWorkflow");
    Command command =
        Command.newBuilder()
            .setCompleteWorkflowExecutionCommandAttributes(
                CompleteWorkflowExecutionCommandAttributes.newBuilder())
            .build();

    assertEquals(
        self,
        WorkflowWorker.deriveStorageTarget(
            "ns", self, command.getCompleteWorkflowExecutionCommandAttributes(), null));
  }

  @Test
  public void deriveStorageTargetKeepsActivityCommandsOnTheWorkflow() {
    StorageDriverTargetInfo workflowDefault =
        new StorageDriverWorkflowInfo("ns", "wf-1", "run-1", "MyWorkflow");
    Command command =
        Command.newBuilder()
            .setScheduleActivityTaskCommandAttributes(
                ScheduleActivityTaskCommandAttributes.newBuilder()
                    .setActivityId("act-1")
                    .setActivityType(ActivityType.newBuilder().setName("MyActivity")))
            .build();

    assertEquals(
        workflowDefault, WorkflowWorker.deriveStorageTarget("ns", workflowDefault, command));
  }

  @Test
  public void deriveStorageTargetPointsChildWorkflowCommandsAtTheChild() {
    StorageDriverTargetInfo parent =
        new StorageDriverWorkflowInfo("ns", "parent", "parent-run", "Parent");
    Command command =
        Command.newBuilder()
            .setStartChildWorkflowExecutionCommandAttributes(
                StartChildWorkflowExecutionCommandAttributes.newBuilder()
                    .setWorkflowId("child-1")
                    .setWorkflowType(WorkflowType.newBuilder().setName("Child")))
            .build();

    assertEquals(
        new StorageDriverWorkflowInfo("ns", "child-1", null, "Child"),
        WorkflowWorker.deriveStorageTarget("ns", parent, command));
  }

  @Test
  public void deriveStorageTargetPointsSignalCommandsAtTheTargetWorkflow() {
    StorageDriverTargetInfo self = new StorageDriverWorkflowInfo("ns", "self", "self-run", "Self");
    Command command =
        Command.newBuilder()
            .setSignalExternalWorkflowExecutionCommandAttributes(
                SignalExternalWorkflowExecutionCommandAttributes.newBuilder()
                    .setExecution(
                        WorkflowExecution.newBuilder()
                            .setWorkflowId("other")
                            .setRunId("other-run")))
            .build();

    assertEquals(
        new StorageDriverWorkflowInfo("ns", "other", "other-run", null),
        WorkflowWorker.deriveStorageTarget(
            "ns", self, command.getSignalExternalWorkflowExecutionCommandAttributes()));
  }

  @Test
  public void deriveStorageTargetPointsContinueAsNewAtTheNewRun() {
    StorageDriverTargetInfo current =
        new StorageDriverWorkflowInfo("ns", "wf-1", "run-1", "CurrentWorkflow");
    Command command =
        Command.newBuilder()
            .setContinueAsNewWorkflowExecutionCommandAttributes(
                ContinueAsNewWorkflowExecutionCommandAttributes.newBuilder()
                    .setWorkflowType(WorkflowType.newBuilder().setName("NextWorkflow")))
            .build();

    assertEquals(
        new StorageDriverWorkflowInfo("ns", "wf-1", null, "NextWorkflow"),
        WorkflowWorker.deriveStorageTarget(
            "ns", current, command.getContinueAsNewWorkflowExecutionCommandAttributes()));
  }

  @Test
  public void deriveStorageTargetKeepsWorkflowTypeForContinueAsNewWithoutOverride() {
    StorageDriverTargetInfo current =
        new StorageDriverWorkflowInfo("ns", "wf-1", "run-1", "CurrentWorkflow");
    Command command =
        Command.newBuilder()
            .setContinueAsNewWorkflowExecutionCommandAttributes(
                ContinueAsNewWorkflowExecutionCommandAttributes.newBuilder())
            .build();

    assertEquals(
        new StorageDriverWorkflowInfo("ns", "wf-1", null, "CurrentWorkflow"),
        WorkflowWorker.deriveStorageTarget(
            "ns", current, command.getContinueAsNewWorkflowExecutionCommandAttributes()));
  }

  @Test
  public void deriveStorageTargetKeepsTheCurrentTargetForOtherCommands() {
    StorageDriverTargetInfo current =
        new StorageDriverWorkflowInfo("ns", "wf-1", "run-1", "MyWorkflow");
    Command command =
        Command.newBuilder()
            .setCompleteWorkflowExecutionCommandAttributes(
                CompleteWorkflowExecutionCommandAttributes.newBuilder())
            .build();

    assertSame(current, WorkflowWorker.deriveStorageTarget("ns", current, command));
  }

  @Test
  public void deriveStorageTargetKeepsCommandSummariesOnTheWorkflowExceptAChildStart() {
    StorageDriverWorkflowInfo self =
        new StorageDriverWorkflowInfo("ns", "self", "self-run", "Self");
    StorageDriverWorkflowInfo parent =
        new StorageDriverWorkflowInfo("ns", "parent", "parent-run", null);
    RespondWorkflowTaskCompletedRequest.Builder completion =
        RespondWorkflowTaskCompletedRequest.newBuilder()
            .addCommands(
                withSummary(
                    "child-summary",
                    Command.newBuilder()
                        .setStartChildWorkflowExecutionCommandAttributes(
                            StartChildWorkflowExecutionCommandAttributes.newBuilder()
                                .setWorkflowId("child")
                                .setWorkflowType(WorkflowType.newBuilder().setName("Child"))
                                .setInput(payloads("child-input")))))
            .addCommands(
                withSummary(
                    "signal-summary",
                    Command.newBuilder()
                        .setSignalExternalWorkflowExecutionCommandAttributes(
                            SignalExternalWorkflowExecutionCommandAttributes.newBuilder()
                                .setExecution(
                                    WorkflowExecution.newBuilder()
                                        .setWorkflowId("other")
                                        .setRunId("other-run"))
                                .setInput(payloads("signal-input")))))
            .addCommands(
                withSummary(
                    "nexus-summary",
                    Command.newBuilder()
                        .setScheduleNexusOperationCommandAttributes(
                            ScheduleNexusOperationCommandAttributes.newBuilder()
                                .setEndpoint("endpoint")
                                .setService("service")
                                .setOperation("operation")
                                .setInput(payload("nexus-input")))))
            .addCommands(
                withSummary(
                    "continue-summary",
                    Command.newBuilder()
                        .setContinueAsNewWorkflowExecutionCommandAttributes(
                            ContinueAsNewWorkflowExecutionCommandAttributes.newBuilder()
                                .setWorkflowType(WorkflowType.newBuilder().setName("Next"))
                                .setInput(payloads("continue-input")))))
            .addCommands(
                withSummary(
                    "complete-summary",
                    Command.newBuilder()
                        .setCompleteWorkflowExecutionCommandAttributes(
                            CompleteWorkflowExecutionCommandAttributes.newBuilder()
                                .setResult(payloads("complete-result")))));

    java.util.Map<String, StorageDriverTargetInfo> expected = new java.util.HashMap<>();
    StorageDriverWorkflowInfo child = new StorageDriverWorkflowInfo("ns", "child", null, "Child");
    expected.put("child-summary", child);
    expected.put("child-input", child);
    expected.put("signal-summary", self);
    expected.put("signal-input", new StorageDriverWorkflowInfo("ns", "other", "other-run", null));
    expected.put("nexus-summary", self);
    expected.put("nexus-input", new StorageDriverNexusInfo("endpoint", "service", "operation"));
    expected.put("continue-summary", self);
    expected.put("continue-input", new StorageDriverWorkflowInfo("ns", "self", null, "Next"));
    expected.put("complete-summary", self);
    expected.put("complete-result", parent);
    assertEquals(expected, storageTargets("ns", self, completion, parent, m -> null));
  }

  @Test
  public void deriveStorageTargetKeepsAChildStartsEventGroupMarkersOnTheWorkflow() {
    StorageDriverWorkflowInfo self =
        new StorageDriverWorkflowInfo("ns", "self", "self-run", "Self");
    RespondWorkflowTaskCompletedRequest.Builder completion =
        RespondWorkflowTaskCompletedRequest.newBuilder()
            .addCommands(
                withSummary(
                    "child-summary",
                    Command.newBuilder()
                        .addEventGroupMarkers(
                            EventGroupMarker.newBuilder()
                                .setLabel(
                                    EventGroupMarker.Label.newBuilder()
                                        .setId("group")
                                        .setLabel(payload("child-group-label"))))
                        .setStartChildWorkflowExecutionCommandAttributes(
                            StartChildWorkflowExecutionCommandAttributes.newBuilder()
                                .setWorkflowId("child")
                                .setWorkflowType(WorkflowType.newBuilder().setName("Child")))));

    java.util.Map<String, StorageDriverTargetInfo> expected = new java.util.HashMap<>();
    expected.put("child-summary", new StorageDriverWorkflowInfo("ns", "child", null, "Child"));
    expected.put("child-group-label", self);
    assertEquals(expected, storageTargets("ns", self, completion, null, m -> null));
  }

  @Test
  public void deriveStorageTargetPointsWhatGoesBackToANexusCallerAtTheOperation() {
    StorageDriverWorkflowInfo self =
        new StorageDriverWorkflowInfo("ns", "self", "self-run", "Self");
    NexusSerializationContext caller = new NexusSerializationContext("endpoint", "svc", "op");
    RespondWorkflowTaskCompletedRequest.Builder completion =
        RespondWorkflowTaskCompletedRequest.newBuilder()
            .addCommands(
                withSummary(
                    "complete-summary",
                    Command.newBuilder()
                        .setCompleteWorkflowExecutionCommandAttributes(
                            CompleteWorkflowExecutionCommandAttributes.newBuilder()
                                .setResult(payloads("complete-result")))))
            .addCommands(
                Command.newBuilder()
                    .setFailWorkflowExecutionCommandAttributes(
                        FailWorkflowExecutionCommandAttributes.newBuilder()
                            .setFailure(failure("fail-details"))))
            .addMessages(
                message(
                    Response.newBuilder()
                        .setMeta(Meta.newBuilder().setUpdateId("nexus-update"))
                        .setOutcome(Outcome.newBuilder().setSuccess(payloads("update-result")))
                        .build()))
            .addMessages(
                message(
                    Response.newBuilder()
                        .setMeta(Meta.newBuilder().setUpdateId("client-update"))
                        .setOutcome(Outcome.newBuilder().setSuccess(payloads("client-result")))
                        .build()))
            .addMessages(
                message(
                    Rejection.newBuilder()
                        .setRejectedRequest(
                            Request.newBuilder()
                                .setMeta(Meta.newBuilder().setUpdateId("nexus-update"))
                                .setInput(Input.newBuilder().setArgs(payloads("rejected-args"))))
                        .setFailure(failure("rejection-details"))
                        .build()));
    Function<MessageOrBuilder, NexusSerializationContext> returnedNexusContexts =
        message -> {
          if (message instanceof CompleteWorkflowExecutionCommandAttributesOrBuilder
              || message instanceof FailWorkflowExecutionCommandAttributesOrBuilder
              || message instanceof RejectionOrBuilder) {
            return caller;
          }
          if (message instanceof ResponseOrBuilder) {
            String updateId = ((ResponseOrBuilder) message).getMeta().getUpdateId();
            return updateId.equals("nexus-update") ? caller : null;
          }
          return null;
        };

    StorageDriverNexusInfo operation = new StorageDriverNexusInfo("endpoint", "svc", "op");
    java.util.Map<String, StorageDriverTargetInfo> expected = new java.util.HashMap<>();
    expected.put("complete-summary", self);
    expected.put("complete-result", operation);
    expected.put("fail-details", operation);
    expected.put("update-result", operation);
    expected.put("client-result", self);
    // The rejection goes back whole, request included, as its reference context does.
    expected.put("rejected-args", operation);
    expected.put("rejection-details", operation);
    assertEquals(
        expected,
        storageTargets(
            "ns",
            self,
            completion,
            new StorageDriverWorkflowInfo("ns", "parent", "parent-run", null),
            returnedNexusContexts));
  }

  private static java.util.Map<String, StorageDriverTargetInfo> storageTargets(
      String namespace,
      StorageDriverTargetInfo workflow,
      RespondWorkflowTaskCompletedRequest.Builder completion,
      @Nullable StorageDriverTargetInfo parent,
      Function<MessageOrBuilder, NexusSerializationContext> returnedNexusContexts) {
    java.util.Map<String, StorageDriverTargetInfo> targets = new java.util.HashMap<>();
    io.temporal.internal.payload.visitor.PayloadVisitors.visit(
            completion,
            io.temporal.internal.payload.visitor.PayloadVisitorOptions
                .<StorageDriverTargetInfo>newBuilder(
                    (target, payloads) -> {
                      for (Payload payload : payloads) {
                        targets.put(payload.getData().toStringUtf8(), target);
                      }
                      return CompletableFuture.completedFuture(payloads);
                    })
                .setInitialContext(workflow)
                .setMessageVisitor(
                    (current, message) ->
                        WorkflowWorker.deriveStorageTarget(
                            namespace, workflow, current, message, parent, returnedNexusContexts))
                .build())
        .join();
    return targets;
  }

  private static Command.Builder withSummary(String summary, Command.Builder command) {
    return command.setUserMetadata(
        io.temporal.api.sdk.v1.UserMetadata.newBuilder().setSummary(payload(summary)));
  }

  private static io.temporal.api.protocol.v1.Message message(com.google.protobuf.Message body) {
    return io.temporal.api.protocol.v1.Message.newBuilder()
        .setId(body.getClass().getSimpleName())
        .setBody(com.google.protobuf.Any.pack(body))
        .build();
  }

  private static Failure failure(String details) {
    return Failure.newBuilder()
        .setApplicationFailureInfo(
            ApplicationFailureInfo.newBuilder().setDetails(payloads(details)))
        .build();
  }

  private static Payload payload(String data) {
    return Payload.newBuilder().setData(ByteString.copyFromUtf8(data)).build();
  }

  private static Payloads payloads(String data) {
    return Payloads.newBuilder().addPayloads(payload(data)).build();
  }

  private static ListAppender<ILoggingEvent> captureWorkerLogs() {
    LoggerContext loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.setContext(loggerContext);
    logs.start();
    loggerContext.getLogger(WorkflowWorker.class.getName()).addAppender(logs);
    return logs;
  }

  private static void stopCapturingWorkerLogs(ListAppender<ILoggingEvent> logs) {
    LoggerContext loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
    loggerContext.getLogger(WorkflowWorker.class.getName()).detachAppender(logs);
    logs.stop();
  }

  private static PollWorkflowTaskQueueResponse durationLogTask() {
    return PollWorkflowTaskQueueResponse.newBuilder()
        .setWorkflowExecution(WorkflowExecution.newBuilder().setRunId("run-1").build())
        .setStartedEventId(11)
        .setAttempt(3)
        .build();
  }

  @Test
  public void aTaskWithinTheDurationThresholdIsNotWarnedAbout() {
    ListAppender<ILoggingEvent> logs = captureWorkerLogs();
    try {
      WorkflowWorker.logWorkflowTaskDuration(
          durationLogTask(),
          "MyWorkflow",
          Duration.ofSeconds(5),
          Duration.ofSeconds(5),
          new StorageOperationMetrics(),
          new StorageOperationMetrics());
      assertTrue(logs.list.isEmpty());
    } finally {
      stopCapturingWorkerLogs(logs);
    }
  }

  @Test
  public void aSlowDirectQueryIsNotReportedAsASlowWorkflowTask() {
    ListAppender<ILoggingEvent> logs = captureWorkerLogs();
    try {
      PollWorkflowTaskQueueResponse query =
          durationLogTask().toBuilder()
              .setQuery(WorkflowQuery.newBuilder().setQueryType("getState"))
              .build();

      WorkflowWorker.logWorkflowTaskDuration(
          query,
          "MyWorkflow",
          Duration.ofSeconds(30),
          Duration.ofSeconds(5),
          new StorageOperationMetrics(),
          new StorageOperationMetrics());

      assertTrue(logs.list.isEmpty());
    } finally {
      stopCapturingWorkerLogs(logs);
    }
  }

  @Test
  public void aTaskOverTheDurationThresholdWarnsWithItsStorageMetrics() {
    StorageOperationMetrics download = new StorageOperationMetrics();
    download.recordBatch(2, 1024, 0, TimeUnit.MILLISECONDS.toNanos(40), "s3");
    download.recordBatch(1, 512, 0, TimeUnit.MILLISECONDS.toNanos(40), "gcs");
    StorageOperationMetrics upload = new StorageOperationMetrics();
    upload.recordBatch(3, 2048, 0, TimeUnit.MILLISECONDS.toNanos(70), "s3");

    ListAppender<ILoggingEvent> logs = captureWorkerLogs();
    try {
      WorkflowWorker.logWorkflowTaskDuration(
          durationLogTask(),
          "MyWorkflow",
          Duration.ofMillis(6500),
          Duration.ofSeconds(5),
          download,
          upload);

      assertEquals(1, logs.list.size());
      ILoggingEvent event = logs.list.get(0);
      assertEquals(Level.WARN, event.getLevel());
      String message = event.getFormattedMessage();
      // run id, the completion event id (startedEventId + 1) and the attempt.
      assertTrue(message, message.contains("[TMPRL1104] run-1:12:3"));
      assertTrue(message, message.contains("exceeded 5 seconds"));
      assertTrue(message, message.contains("WorkflowType=MyWorkflow"));
      assertTrue(message, message.contains("WorkflowTaskDuration=6500ms"));
      assertTrue(message, message.contains("PayloadDownloadCount=3"));
      assertTrue(message, message.contains("PayloadDownloadSize=1536"));
      // Both download batches ran over the same 40ms, so the union is 40ms rather than 80ms.
      assertTrue(message, message.contains("PayloadDownloadDuration=40ms"));
      assertTrue(message, message.contains("PayloadDownloadDrivers=[gcs, s3]"));
      assertTrue(message, message.contains("PayloadUploadCount=3"));
      assertTrue(message, message.contains("PayloadUploadDuration=70ms"));
      assertTrue(message, message.contains("PayloadUploadDrivers=[s3]"));
    } finally {
      stopCapturingWorkerLogs(logs);
    }
  }

  /** Cases are supplied as objects rather than CSV so null, blank and padded values survive. */
  private Object[] thresholdCases() {
    return new Object[][] {
      {null, Duration.ofSeconds(5)},
      {"10", Duration.ofSeconds(10)},
      {" 30 ", Duration.ofSeconds(30)},
      {"0", Duration.ZERO},
      {"-5", Duration.ofSeconds(5)},
      {"abc", Duration.ofSeconds(5)},
      {"1.5", Duration.ofSeconds(5)},
      {"", Duration.ofSeconds(5)},
    };
  }

  @Test
  @Parameters(method = "thresholdCases")
  public void parsesThresholdOrFallsBackToTheDefault(String value, Duration expected) {
    assertEquals(expected, WorkflowWorker.parseWftDurationWarnThreshold(value));
  }
}
