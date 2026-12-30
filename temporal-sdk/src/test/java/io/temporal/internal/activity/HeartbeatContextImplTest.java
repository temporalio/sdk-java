package io.temporal.internal.activity;

import static io.temporal.payload.storage.ExternalStorageTestUtils.plainReferences;
import static org.junit.Assert.*;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.times;

import com.uber.m3.tally.NoopScope;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.activity.ActivityInfo;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.enums.v1.TimeoutType;
import io.temporal.api.workflowservice.v1.GetSystemInfoResponse;
import io.temporal.api.workflowservice.v1.RecordActivityTaskHeartbeatRequest;
import io.temporal.api.workflowservice.v1.RecordActivityTaskHeartbeatResponse;
import io.temporal.api.workflowservice.v1.RespondActivityTaskFailedRequest;
import io.temporal.api.workflowservice.v1.RespondActivityTaskFailedResponse;
import io.temporal.api.workflowservice.v1.WorkflowServiceGrpc;
import io.temporal.client.ActivityCanceledException;
import io.temporal.client.ActivityCompletionException;
import io.temporal.client.ActivityWorkerShutdownException;
import io.temporal.client.WorkflowClient;
import io.temporal.common.CancellationToken;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.common.converter.GlobalDataConverter;
import io.temporal.failure.TimeoutFailure;
import io.temporal.internal.payload.limits.LimitClass;
import io.temporal.internal.payload.limits.LimitSeverity;
import io.temporal.internal.payload.limits.PayloadErrorLimits;
import io.temporal.internal.payload.limits.PayloadLimitViolation;
import io.temporal.internal.payload.limits.PayloadLimitViolationException;
import io.temporal.internal.payload.storage.EnvelopeCodec;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.payload.storage.PayloadCache;
import io.temporal.payload.storage.StorageDriver;
import io.temporal.payload.storage.StorageDriverActivityInfo;
import io.temporal.payload.storage.StorageDriverClaim;
import io.temporal.payload.storage.StorageDriverRetrieveContext;
import io.temporal.payload.storage.StorageDriverStoreContext;
import io.temporal.payload.storage.StorageDriverWorkflowInfo;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.testUtils.Eventually;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nonnull;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

public class HeartbeatContextImplTest {

  private static final long TEST_BUFFER_MILLIS = 200;

  private ScheduledExecutorService heartbeatExecutor;
  private ScheduledHeartbeats scheduledHeartbeats;
  private WorkflowServiceStubs service;
  private WorkflowServiceGrpc.WorkflowServiceBlockingStub blockingStub;

  @Before
  public void setUp() {
    heartbeatExecutor = Executors.newScheduledThreadPool(1);
    scheduledHeartbeats = new ScheduledHeartbeats();
    service = mock(WorkflowServiceStubs.class);
    blockingStub = mock(WorkflowServiceGrpc.WorkflowServiceBlockingStub.class);
    when(service.blockingStub()).thenReturn(blockingStub);
    when(blockingStub.withOption(any(), any())).thenReturn(blockingStub);
    when(service.getServerCapabilities())
        .thenReturn(() -> GetSystemInfoResponse.Capabilities.getDefaultInstance());
  }

  @After
  public void tearDown() {
    heartbeatExecutor.shutdownNow();
  }

  @Test
  public void heartbeatTimeoutLocallyCancelsActivity() {
    Duration heartbeatTimeout = Duration.ofMillis(500);

    // All heartbeat RPCs fail with UNAVAILABLE
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));

    ActivityInfo info = activityInfoWithHeartbeatTimeout(heartbeatTimeout);
    HeartbeatContextImpl ctx = createHeartbeatContext(info);

    long startNanos = System.nanoTime();
    ctx.heartbeat("details-1");

    ActivityCompletionException caught =
        Eventually.assertEventually(
            Duration.ofSeconds(10),
            () -> {
              try {
                ctx.heartbeat("poll");
                fail("Expected ActivityCanceledException");
                return null;
              } catch (ActivityCompletionException e) {
                return e;
              }
            });

    long elapsedMs = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();

    assertSame(ActivityCanceledException.class, caught.getClass());
    assertNotNull("Expected a TimeoutFailure cause", caught.getCause());
    assertSame(TimeoutFailure.class, caught.getCause().getClass());
    assertEquals(
        TimeoutType.TIMEOUT_TYPE_HEARTBEAT, ((TimeoutFailure) caught.getCause()).getTimeoutType());
    long expectedMinMs = heartbeatTimeout.toMillis() + TEST_BUFFER_MILLIS;
    assertTrue(
        "Timeout should not fire before heartbeat timeout + buffer ("
            + elapsedMs
            + "ms elapsed, expected >= "
            + expectedMinMs
            + "ms)",
        elapsedMs >= expectedMinMs);

    ctx.cancelOutstandingHeartbeat();
  }

  @Test
  public void heartbeatTimeoutResetsOnSuccessfulSend() {
    Duration heartbeatTimeout = Duration.ofMillis(500);
    AtomicInteger callCount = new AtomicInteger();

    // First call succeeds, then all subsequent calls fail
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenAnswer(
            invocation -> {
              if (callCount.getAndIncrement() == 0) {
                return RecordActivityTaskHeartbeatResponse.getDefaultInstance();
              }
              throw new StatusRuntimeException(Status.UNAVAILABLE);
            });

    ActivityInfo info = activityInfoWithHeartbeatTimeout(heartbeatTimeout);
    HeartbeatContextImpl ctx = createHeartbeatContext(info);

    // The first heartbeat() call sends the RPC synchronously (no scheduled heartbeat yet).
    // Record the time before calling — the timer reset happens during this call.
    long resetNanos = System.nanoTime();
    ctx.heartbeat("details-1");
    assertEquals("First RPC should have been the successful one", 1, callCount.get());

    // Poll until the timeout fires again (from the reset point)
    Eventually.assertEventually(
        Duration.ofSeconds(10),
        () -> {
          try {
            ctx.heartbeat("poll");
            fail("Expected ActivityCanceledException");
          } catch (ActivityCanceledException e) {
            // expected
          }
        });

    long elapsedSinceResetMs = Duration.ofNanos(System.nanoTime() - resetNanos).toMillis();
    long expectedMinMs = heartbeatTimeout.toMillis() + TEST_BUFFER_MILLIS;
    assertTrue(
        "Timeout should not fire before heartbeat timeout + buffer from reset point ("
            + elapsedSinceResetMs
            + "ms elapsed since reset, expected >= "
            + expectedMinMs
            + "ms)",
        elapsedSinceResetMs >= expectedMinMs);

    ctx.cancelOutstandingHeartbeat();
  }

  @Test
  public void heartbeatTimeoutPersistsAcrossMultipleCalls() {
    Duration heartbeatTimeout = Duration.ofMillis(500);

    // All heartbeat RPCs fail with UNAVAILABLE
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));

    ActivityInfo info = activityInfoWithHeartbeatTimeout(heartbeatTimeout);
    HeartbeatContextImpl ctx = createHeartbeatContext(info);

    ctx.heartbeat("details-1");

    // Wait for timeout to fire
    Eventually.assertEventually(
        Duration.ofSeconds(10),
        () -> {
          try {
            ctx.heartbeat("poll");
            fail("Expected ActivityCanceledException");
          } catch (ActivityCanceledException e) {
            // expected
          }
        });

    // Subsequent calls should continue to throw
    for (int i = 0; i < 5; i++) {
      try {
        ctx.heartbeat("details-" + i);
        fail("Expected ActivityCanceledException on call " + i);
      } catch (ActivityCompletionException e) {
        assertSame(ActivityCanceledException.class, e.getClass());
        assertNotNull(e.getCause());
        assertSame(TimeoutFailure.class, e.getCause().getClass());
      }
    }

    ctx.cancelOutstandingHeartbeat();
  }

  @Test
  public void workerCommandCancelStillSendsHeartbeatDetails() {
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenReturn(RecordActivityTaskHeartbeatResponse.getDefaultInstance());

    ActivityInfo info = activityInfoWithHeartbeatTimeout(Duration.ofSeconds(10));
    HeartbeatContextImpl ctx =
        createHeartbeatContext(info, Duration.ofMillis(100), Duration.ofMillis(100));

    assertFalse(ctx.getCancellationToken().isCancellationRequested());
    assertFalse(ctx.getCancellationToken().getCancellationFuture().isDone());

    ctx.heartbeat("before-cancel");
    ctx.cancelFromWorkerCommand();

    assertTrue(ctx.getCancellationToken().isCancellationRequested());
    ActivityCanceledException exception =
        assertThrows(
            ActivityCanceledException.class,
            () -> ctx.getCancellationToken().throwIfCancellationRequested());
    assertSame(
        exception, assertCancellationFutureCompletedExceptionally(ctx.getCancellationToken()));

    try {
      ctx.heartbeat("after-cancel");
      fail("Expected ActivityCanceledException");
    } catch (ActivityCanceledException e) {
      assertNull(e.getCause());
    }

    ArgumentCaptor<RecordActivityTaskHeartbeatRequest> requestCaptor =
        ArgumentCaptor.forClass(RecordActivityTaskHeartbeatRequest.class);
    verify(blockingStub, timeout(1000).times(2))
        .recordActivityTaskHeartbeat(requestCaptor.capture());
    String details =
        GlobalDataConverter.get()
            .fromPayloads(
                0,
                Optional.of(requestCaptor.getAllValues().get(1).getDetails()),
                String.class,
                String.class);
    assertEquals("after-cancel", details);
    ctx.cancelOutstandingHeartbeat();
  }

  @Test
  public void completingReturnedCancellationFutureDoesNotCancelToken() {
    ActivityInfo info = activityInfoWithHeartbeatTimeout(Duration.ofSeconds(10));
    HeartbeatContextImpl ctx =
        createHeartbeatContext(info, Duration.ofMillis(100), Duration.ofMillis(100));

    CompletableFuture<Void> callerFuture = ctx.getCancellationToken().getCancellationFuture();
    callerFuture.complete(null);

    assertTrue(callerFuture.isDone());
    assertFalse(ctx.getCancellationToken().isCancellationRequested());
    ctx.getCancellationToken().throwIfCancellationRequested();

    ctx.cancelFromWorkerCommand();

    ActivityCanceledException exception =
        assertThrows(
            ActivityCanceledException.class,
            () -> ctx.getCancellationToken().throwIfCancellationRequested());
    assertSame(
        exception, assertCancellationFutureCompletedExceptionally(ctx.getCancellationToken()));

    ctx.cancelOutstandingHeartbeat();
  }

  @Test
  public void asyncCompletionRejectsNewHeartbeatsAndFlushesQueuedHeartbeat() {
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenReturn(RecordActivityTaskHeartbeatResponse.getDefaultInstance());

    ActivityInfo info = activityInfoWithHeartbeatTimeout(Duration.ofSeconds(10));
    HeartbeatContextImpl ctx =
        createHeartbeatContext(info, Duration.ofMillis(100), Duration.ofMillis(100));

    ctx.heartbeat("sent-before-return");
    ctx.heartbeat("queued-before-return");
    ctx.asyncCompletionStarted();

    assertFalse(ctx.getCancellationToken().isCancellationRequested());
    assertFalse(ctx.getCancellationToken().getCancellationFuture().isDone());
    assertThrows(IllegalStateException.class, () -> ctx.heartbeat("after-return"));

    ArgumentCaptor<RecordActivityTaskHeartbeatRequest> requestCaptor =
        ArgumentCaptor.forClass(RecordActivityTaskHeartbeatRequest.class);
    verify(blockingStub, timeout(1000).times(2))
        .recordActivityTaskHeartbeat(requestCaptor.capture());
    String details =
        GlobalDataConverter.get()
            .fromPayloads(
                0,
                Optional.of(requestCaptor.getAllValues().get(1).getDetails()),
                String.class,
                String.class);
    assertEquals("queued-before-return", details);
    ctx.cancelOutstandingHeartbeat();
  }

  @Test
  public void heartbeatCancelCompletesCancellationToken() {
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenReturn(
            RecordActivityTaskHeartbeatResponse.newBuilder().setCancelRequested(true).build());

    ActivityInfo info = activityInfoWithHeartbeatTimeout(Duration.ofSeconds(10));
    HeartbeatContextImpl ctx = createHeartbeatContext(info);

    assertFalse(ctx.getCancellationToken().isCancellationRequested());
    assertFalse(ctx.getCancellationToken().getCancellationFuture().isDone());

    assertThrows(ActivityCanceledException.class, () -> ctx.heartbeat("details"));

    assertTrue(ctx.getCancellationToken().isCancellationRequested());
    ActivityCanceledException exception =
        assertThrows(
            ActivityCanceledException.class,
            () -> ctx.getCancellationToken().throwIfCancellationRequested());
    assertSame(
        exception, assertCancellationFutureCompletedExceptionally(ctx.getCancellationToken()));

    ctx.cancelOutstandingHeartbeat();
  }

  @Test
  public void factoryCancelByTaskTokenCompletesCancellationToken() {
    WorkflowClient client = mock(WorkflowClient.class);
    when(client.getWorkflowServiceStubs()).thenReturn(service);

    ActivityExecutionContextFactoryImpl factory =
        new ActivityExecutionContextFactoryImpl(
            client,
            "test-identity",
            "test-namespace",
            Duration.ofSeconds(60),
            Duration.ofSeconds(30),
            GlobalDataConverter.get(),
            heartbeatExecutor,
            null,
            () -> PayloadErrorLimits.NONE);

    ActivityInfoInternal info = activityInfoWithHeartbeatTimeout(Duration.ofSeconds(10));
    InternalActivityExecutionContext context =
        factory.createContext(info, new Object(), new NoopScope());

    assertFalse(context.getCancellationToken().isCancellationRequested());
    assertFalse(factory.cleanupContext(new byte[] {9, 8, 7}, true));
    assertTrue(factory.cleanupContext(new byte[] {1, 2, 3}, true));
    assertTrue(context.getCancellationToken().isCancellationRequested());
    assertCancellationFutureCompletedExceptionally(context.getCancellationToken());

    context.cancelOutstandingHeartbeat();
    assertFalse(factory.cleanupContext(new byte[] {1, 2, 3}, true));
  }

  @Test
  public void flushForShutdownSendsTheThrottledHeartbeatRightAway() {
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenReturn(RecordActivityTaskHeartbeatResponse.getDefaultInstance());
    // Throttles the heartbeats for the 30 second default interval.
    HeartbeatContextImpl ctx =
        createHeartbeatContext(activityInfoWithHeartbeatTimeout(Duration.ZERO));
    ctx.heartbeat("sent");
    ctx.heartbeat("throttled");
    verify(blockingStub, times(1)).recordActivityTaskHeartbeat(any());

    assertEquals(Collections.singletonList(ctx), scheduledHeartbeats.startShutdown());
    ctx.flushForShutdown();

    assertEquals(Arrays.asList("sent", "throttled"), sentHeartbeatDetails(2));
    assertThrows(ActivityWorkerShutdownException.class, () -> ctx.heartbeat("after-shutdown"));
    assertTrue(scheduledHeartbeats.startShutdown().isEmpty());
  }

  @Test
  public void noHeartbeatIsScheduledOnceTheShutdownStarted() {
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenReturn(RecordActivityTaskHeartbeatResponse.getDefaultInstance());
    HeartbeatContextImpl ctx =
        createHeartbeatContext(
            activityInfoWithHeartbeatTimeout(Duration.ZERO),
            Duration.ofMillis(100),
            Duration.ofMillis(100));
    ctx.heartbeat("sent");
    ctx.heartbeat("throttled");

    scheduledHeartbeats.startShutdown();

    // The throttled heartbeat is sent when its interval ends, and no further one is scheduled after
    // it, so a shutdown that missed it can't be held up or cancel heartbeat details.
    assertEquals(Arrays.asList("sent", "throttled"), sentHeartbeatDetails(2));
    Eventually.assertEventually(
        Duration.ofSeconds(5),
        () -> assertTrue(((ScheduledThreadPoolExecutor) heartbeatExecutor).getQueue().isEmpty()));
    assertTrue(scheduledHeartbeats.startShutdown().isEmpty());
  }

  @Test
  public void factoryFlushSendsTheHeartbeatQueuedByAnAsyncCompletedActivity() throws Exception {
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenReturn(RecordActivityTaskHeartbeatResponse.getDefaultInstance());
    WorkflowClient client = mock(WorkflowClient.class);
    when(client.getWorkflowServiceStubs()).thenReturn(service);
    ActivityExecutionContextFactoryImpl factory =
        new ActivityExecutionContextFactoryImpl(
            client,
            "test-identity",
            "test-namespace",
            Duration.ofSeconds(60),
            Duration.ofSeconds(30),
            GlobalDataConverter.get(),
            heartbeatExecutor,
            null,
            () -> PayloadErrorLimits.NONE);
    InternalActivityExecutionContext context =
        factory.createContext(
            activityInfoWithHeartbeatTimeout(Duration.ZERO), new Object(), new NoopScope());
    context.heartbeat("sent");
    context.heartbeat("queued-before-return");
    // The activity returns for async completion, which removes it from the running activities.
    context.asyncCompletionStarted();
    assertTrue(factory.cleanupContext(new byte[] {1, 2, 3}, false));

    factory.flushHeartbeatsForShutdown().get(5, TimeUnit.SECONDS);

    // The heartbeat is sent by the time the flush completes, before the executor is shut down.
    ArgumentCaptor<RecordActivityTaskHeartbeatRequest> requestCaptor =
        ArgumentCaptor.forClass(RecordActivityTaskHeartbeatRequest.class);
    verify(blockingStub, times(2)).recordActivityTaskHeartbeat(requestCaptor.capture());
    assertEquals(
        "queued-before-return",
        GlobalDataConverter.get()
            .fromPayloads(
                0,
                Optional.of(requestCaptor.getAllValues().get(1).getDetails()),
                String.class,
                String.class));
  }

  @Test
  public void heartbeatDoesNotThrowWhenTheExecutorRejectsTheNextHeartbeat() {
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenReturn(RecordActivityTaskHeartbeatResponse.getDefaultInstance());
    // The executor is shut down after the heartbeat call checked it, when the next heartbeat is
    // scheduled.
    heartbeatExecutor.shutdownNow();
    heartbeatExecutor = mock(ScheduledExecutorService.class);
    when(heartbeatExecutor.schedule(any(Runnable.class), anyLong(), any()))
        .thenThrow(new RejectedExecutionException());
    HeartbeatContextImpl ctx =
        createHeartbeatContext(activityInfoWithHeartbeatTimeout(Duration.ZERO));

    ctx.heartbeat("sent");

    assertEquals(Collections.singletonList("sent"), sentHeartbeatDetails(1));
  }

  /** Waits for {@code count} heartbeats to be sent and returns their details. */
  private List<String> sentHeartbeatDetails(int count) {
    ArgumentCaptor<RecordActivityTaskHeartbeatRequest> requestCaptor =
        ArgumentCaptor.forClass(RecordActivityTaskHeartbeatRequest.class);
    verify(blockingStub, timeout(5000).times(count))
        .recordActivityTaskHeartbeat(requestCaptor.capture());
    List<String> details = new ArrayList<>();
    for (RecordActivityTaskHeartbeatRequest request : requestCaptor.getAllValues()) {
      details.add(
          GlobalDataConverter.get()
              .fromPayloads(0, Optional.of(request.getDetails()), String.class, String.class));
    }
    return details;
  }

  @Test
  public void aHeartbeatOverThePayloadErrorLimitFailsTheActivityAndCancelsIt() {
    PayloadLimitViolation violation =
        new PayloadLimitViolation("details", LimitClass.BLOB, LimitSeverity.ERROR, 1000, 100);
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenThrow(
            Status.INVALID_ARGUMENT
                .withDescription(violation.getMessage())
                .withCause(new PayloadLimitViolationException(violation))
                .asRuntimeException());
    when(blockingStub.respondActivityTaskFailed(any()))
        .thenReturn(RespondActivityTaskFailedResponse.getDefaultInstance());
    HeartbeatContextImpl ctx =
        createHeartbeatContext(
            activityInfoWithHeartbeatTimeout(Duration.ZERO), new PayloadErrorLimits(100, 100));

    assertThrows(ActivityCanceledException.class, () -> ctx.heartbeat("details"));

    ArgumentCaptor<RespondActivityTaskFailedRequest> sent =
        ArgumentCaptor.forClass(RespondActivityTaskFailedRequest.class);
    verify(blockingStub).respondActivityTaskFailed(sent.capture());
    assertEquals(violation.getMessage(), sent.getValue().getFailure().getMessage());
    assertEquals(
        "PayloadsTooLarge", sent.getValue().getFailure().getApplicationFailureInfo().getType());
    assertFalse(sent.getValue().getFailure().getApplicationFailureInfo().getNonRetryable());
    assertTrue(ctx.getCancellationToken().isCancellationRequested());
    assertTrue(ctx.awaitTaskReported());
  }

  @Test
  public void aFailedReportAfterAnOversizedHeartbeatLeavesTheViolationForTheActivity() {
    PayloadLimitViolation violation =
        new PayloadLimitViolation("details", LimitClass.BLOB, LimitSeverity.ERROR, 1000, 100);
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenThrow(
            Status.INVALID_ARGUMENT
                .withDescription(violation.getMessage())
                .withCause(new PayloadLimitViolationException(violation))
                .asRuntimeException());
    // FAILED_PRECONDITION is not retried, so the report fails at once.
    when(blockingStub.respondActivityTaskFailed(any()))
        .thenThrow(Status.FAILED_PRECONDITION.asRuntimeException());
    HeartbeatContextImpl ctx =
        createHeartbeatContext(
            activityInfoWithHeartbeatTimeout(Duration.ZERO), new PayloadErrorLimits(100, 100));

    assertThrows(ActivityCanceledException.class, () -> ctx.heartbeat("details"));

    assertFalse(ctx.awaitTaskReported());
    assertSame(violation, ctx.getPayloadLimitViolation());
  }

  @Test
  public void aTransientFailureToReportAnOversizedHeartbeatIsRetried() {
    PayloadLimitViolation violation =
        new PayloadLimitViolation("details", LimitClass.BLOB, LimitSeverity.ERROR, 1000, 100);
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenThrow(
            Status.INVALID_ARGUMENT
                .withDescription(violation.getMessage())
                .withCause(new PayloadLimitViolationException(violation))
                .asRuntimeException());
    when(blockingStub.respondActivityTaskFailed(any()))
        .thenThrow(Status.UNAVAILABLE.asRuntimeException())
        .thenReturn(RespondActivityTaskFailedResponse.getDefaultInstance());
    HeartbeatContextImpl ctx =
        createHeartbeatContext(
            activityInfoWithHeartbeatTimeout(Duration.ZERO), new PayloadErrorLimits(100, 100));

    assertThrows(ActivityCanceledException.class, () -> ctx.heartbeat("details"));

    verify(blockingStub, times(2)).respondActivityTaskFailed(any());
    assertTrue(ctx.awaitTaskReported());
    assertSame(violation, ctx.getPayloadLimitViolation());
  }

  @Test
  public void heartbeatsAfterAnOversizedOneAreNotSent() {
    PayloadLimitViolation violation =
        new PayloadLimitViolation("details", LimitClass.BLOB, LimitSeverity.ERROR, 1000, 100);
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenThrow(
            Status.INVALID_ARGUMENT
                .withDescription(violation.getMessage())
                .withCause(new PayloadLimitViolationException(violation))
                .asRuntimeException());
    when(blockingStub.respondActivityTaskFailed(any()))
        .thenReturn(RespondActivityTaskFailedResponse.getDefaultInstance());
    // A short throttle interval, so that a throttled heartbeat would be sent during the test.
    HeartbeatContextImpl ctx =
        new HeartbeatContextImpl(
            service,
            "test-namespace",
            activityInfoWithHeartbeatTimeout(Duration.ZERO),
            GlobalDataConverter.get(),
            heartbeatExecutor,
            scheduledHeartbeats,
            new NoopScope(),
            "test-identity",
            Duration.ofMillis(50),
            Duration.ofMillis(50),
            null,
            new PayloadErrorLimits(100, 100),
            TEST_BUFFER_MILLIS);

    assertThrows(ActivityCanceledException.class, () -> ctx.heartbeat("details"));
    // An activity that swallows the cancellation and keeps heartbeating must not fail the task
    // a second time.
    assertThrows(ActivityCanceledException.class, () -> ctx.heartbeat("details"));

    verify(blockingStub, after(500).times(1)).recordActivityTaskHeartbeat(any());
    verify(blockingStub, times(1)).respondActivityTaskFailed(any());
  }

  @Test
  public void anOversizedHeartbeatIsReportedWithoutHoldingTheHeartbeatLock() throws Exception {
    PayloadLimitViolation violation =
        new PayloadLimitViolation("details", LimitClass.BLOB, LimitSeverity.ERROR, 1000, 100);
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenThrow(
            Status.INVALID_ARGUMENT
                .withDescription(violation.getMessage())
                .withCause(new PayloadLimitViolationException(violation))
                .asRuntimeException());
    CountDownLatch reportStarted = new CountDownLatch(1);
    CountDownLatch releaseReport = new CountDownLatch(1);
    when(blockingStub.respondActivityTaskFailed(any()))
        .thenAnswer(
            invocation -> {
              reportStarted.countDown();
              releaseReport.await();
              return RespondActivityTaskFailedResponse.getDefaultInstance();
            });
    HeartbeatContextImpl ctx =
        createHeartbeatContext(
            activityInfoWithHeartbeatTimeout(Duration.ZERO), new PayloadErrorLimits(100, 100));

    CompletableFuture<Throwable> heartbeat =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                ctx.heartbeat("details");
                return null;
              } catch (Throwable e) {
                return e;
              }
            });
    try {
      assertTrue(reportStarted.await(10, TimeUnit.SECONDS));
      // While the failure is still being sent, the cancellation is already visible and the lock
      // is free for other callers.
      assertTrue(ctx.getCancellationToken().isCancellationRequested());
      CompletableFuture<Object> lockedCall =
          CompletableFuture.supplyAsync(ctx::getLatestHeartbeatDetails);
      assertEquals("details", lockedCall.get(10, TimeUnit.SECONDS));
    } finally {
      releaseReport.countDown();
    }

    assertTrue(heartbeat.get(10, TimeUnit.SECONDS) instanceof ActivityCanceledException);
    assertTrue(ctx.awaitTaskReported());
  }

  @Test
  public void heartbeatsCarryThePayloadErrorLimits() {
    when(blockingStub.recordActivityTaskHeartbeat(any()))
        .thenReturn(RecordActivityTaskHeartbeatResponse.getDefaultInstance());
    PayloadErrorLimits limits = new PayloadErrorLimits(100, 100);
    HeartbeatContextImpl ctx =
        createHeartbeatContext(activityInfoWithHeartbeatTimeout(Duration.ZERO), limits);

    ctx.heartbeat("details");

    verify(blockingStub).withOption(PayloadErrorLimits.CALL_OPTIONS_KEY, limits);
  }

  private HeartbeatContextImpl createHeartbeatContext(
      ActivityInfo info, PayloadErrorLimits payloadErrorLimits) {
    return new HeartbeatContextImpl(
        service,
        "test-namespace",
        info,
        GlobalDataConverter.get(),
        heartbeatExecutor,
        scheduledHeartbeats,
        new NoopScope(),
        "test-identity",
        Duration.ofSeconds(60),
        Duration.ofSeconds(30),
        null,
        payloadErrorLimits,
        TEST_BUFFER_MILLIS);
  }

  private HeartbeatContextImpl createHeartbeatContext(ActivityInfo info) {
    return createHeartbeatContext(info, Duration.ofSeconds(60), Duration.ofSeconds(30));
  }

  private HeartbeatContextImpl createHeartbeatContext(
      ActivityInfo info,
      Duration maxHeartbeatThrottleInterval,
      Duration defaultHeartbeatThrottleInterval) {
    return new HeartbeatContextImpl(
        service,
        "test-namespace",
        info,
        GlobalDataConverter.get(),
        heartbeatExecutor,
        scheduledHeartbeats,
        new NoopScope(),
        "test-identity",
        maxHeartbeatThrottleInterval,
        defaultHeartbeatThrottleInterval,
        null,
        PayloadErrorLimits.NONE,
        TEST_BUFFER_MILLIS);
  }

  private static ActivityCanceledException assertCancellationFutureCompletedExceptionally(
      CancellationToken<ActivityCanceledException> cancellationToken) {
    CompletableFuture<Void> cancellationFuture = cancellationToken.getCancellationFuture();
    assertTrue(cancellationFuture.isDone());
    assertTrue(cancellationFuture.isCompletedExceptionally());
    ExecutionException exception = assertThrows(ExecutionException.class, cancellationFuture::get);
    assertSame(ActivityCanceledException.class, exception.getCause().getClass());
    return (ActivityCanceledException) exception.getCause();
  }

  private static ActivityInfoInternal activityInfoWithHeartbeatTimeout(Duration heartbeatTimeout) {
    ActivityInfoInternal info = mock(ActivityInfoInternal.class);
    when(info.getHeartbeatTimeout()).thenReturn(heartbeatTimeout);
    when(info.getTaskToken()).thenReturn(new byte[] {1, 2, 3});
    when(info.getWorkflowId()).thenReturn("test-workflow-id");
    when(info.getWorkflowType()).thenReturn("test-workflow-type");
    when(info.getActivityType()).thenReturn("test-activity-type");
    when(info.getActivityTaskQueue()).thenReturn("test-task-queue");
    when(info.getActivityId()).thenReturn("test-activity-id");
    when(info.isLocal()).thenReturn(false);
    when(info.getHeartbeatDetails()).thenReturn(Optional.empty());
    when(info.getCompletionHandle()).thenReturn(() -> {});
    return info;
  }

  @Test
  public void storageTargetForStandaloneActivityTargetsTheActivity() {
    ActivityInfo info = mock(ActivityInfo.class);
    when(info.getActivityRunId()).thenReturn("act-run-1");
    when(info.getActivityId()).thenReturn("act-1");
    when(info.getActivityType()).thenReturn("MyActivity");

    assertEquals(
        new StorageDriverActivityInfo("ns", "act-1", "act-run-1", "MyActivity"),
        HeartbeatContextImpl.storageTargetForActivity("ns", info));
  }

  @Test
  public void storageTargetForWorkflowActivityTargetsTheWorkflow() {
    ActivityInfo info = mock(ActivityInfo.class);
    when(info.getActivityRunId()).thenReturn(null);
    when(info.getWorkflowId()).thenReturn("wf-1");
    when(info.getWorkflowRunId()).thenReturn("wf-run-1");
    when(info.getWorkflowType()).thenReturn("MyWorkflow");

    assertEquals(
        new StorageDriverWorkflowInfo("ns", "wf-1", "wf-run-1", "MyWorkflow"),
        HeartbeatContextImpl.storageTargetForActivity("ns", info));
  }

  private static final Duration OFFLOAD_INTERVAL = Duration.ofMillis(500);

  @Test
  public void aNewerHeartbeatAbandonsAnInFlightOffload() throws Exception {
    BlockingDriver driver = new BlockingDriver();
    HeartbeatContextImpl ctx = createHeartbeatContextWithStorage(driver);

    Thread first = new Thread(() -> ctx.heartbeat(largeDetails("first")));
    first.start();
    assertTrue("the first store should start", driver.storeStarted.await(5, TimeUnit.SECONDS));

    ctx.heartbeat(largeDetails("second"));
    first.join(5000);
    assertFalse("the superseded heartbeat should not still be running", first.isAlive());

    assertEquals("both heartbeats should attempt a store", 2, driver.stores.get());
    verify(blockingStub, times(1))
        .recordActivityTaskHeartbeat(any(RecordActivityTaskHeartbeatRequest.class));
    assertTrue(
        "the abandoned store should have its cancellation token tripped", driver.firstCancelled());
  }

  @Test
  public void aThrottledOffloadIsAbandonedWhenTheHeartbeatPoolHasNoSpareThread() throws Exception {
    when(blockingStub.recordActivityTaskHeartbeat(any(RecordActivityTaskHeartbeatRequest.class)))
        .thenReturn(RecordActivityTaskHeartbeatResponse.getDefaultInstance());
    BlockingDriver driver = new BlockingDriver();
    HeartbeatContextImpl ctx = createHeartbeatContextWithStorage(driver);

    ctx.heartbeat("small");
    ctx.heartbeat(largeDetails("throttled"));

    assertTrue(
        "the throttled heartbeat should offload on the heartbeat pool",
        driver.storeStarted.await(5, TimeUnit.SECONDS));
    Eventually.assertEventually(
        Duration.ofSeconds(5),
        () ->
            assertTrue(
                "the offload must be abandoned even though it occupies the only pool thread",
                driver.firstCancelled()));
  }

  @Test
  public void activityCancellationAbandonsAnInFlightOffload() throws Exception {
    BlockingDriver driver = new BlockingDriver();
    HeartbeatContextImpl ctx = createHeartbeatContextWithStorage(driver);

    Thread heartbeating = new Thread(() -> ctx.heartbeat(largeDetails("cancelled")));
    heartbeating.start();
    assertTrue("the store should start", driver.storeStarted.await(5, TimeUnit.SECONDS));

    long startNanos = System.nanoTime();
    ctx.cancelFromWorkerCommand();
    heartbeating.join(5000);
    long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

    assertFalse("cancellation should not wait for the driver", heartbeating.isAlive());
    assertTrue(
        "cancellation should abandon the store rather than wait out the heartbeat interval, took "
            + elapsedMillis
            + "ms",
        elapsedMillis < OFFLOAD_INTERVAL.toMillis() / 2);
    assertTrue("the abandoned store should be cancelled", driver.firstCancelled());
  }

  @Test
  public void aStoreThatOutlastsTheHeartbeatIntervalIsDropped() {
    ScheduledExecutorService driverThread = Executors.newSingleThreadScheduledExecutor();
    try {
      DelayedDriver driver =
          new DelayedDriver(
              TestStorageDriver.create(), driverThread, OFFLOAD_INTERVAL.toMillis() * 2);
      HeartbeatContextImpl ctx =
          createHeartbeatContextWithStorage(driver, 0, false, GlobalDataConverter.get());

      ctx.heartbeat("details");

      verify(blockingStub, never())
          .recordActivityTaskHeartbeat(any(RecordActivityTaskHeartbeatRequest.class));
      assertTrue(
          "the store should be cancelled once the interval passes",
          driver.lastToken.isCancellationRequested());
    } finally {
      driverThread.shutdownNow();
    }
  }

  @Test
  public void theReferenceCodecIsNotTimedAgainstTheHeartbeatInterval() {
    when(blockingStub.recordActivityTaskHeartbeat(any(RecordActivityTaskHeartbeatRequest.class)))
        .thenReturn(RecordActivityTaskHeartbeatResponse.getDefaultInstance());
    ScheduledExecutorService driverThread = Executors.newSingleThreadScheduledExecutor();
    try {
      // The store completes on another thread halfway through the interval, and the codec then
      // takes the rest of the interval and more to encode the reference.
      StorageDriver driver =
          new DelayedDriver(
              TestStorageDriver.create(), driverThread, OFFLOAD_INTERVAL.toMillis() / 2);
      EnvelopeCodec envelope = new EnvelopeCodec();
      AtomicReference<Thread> referenceEncodeThread = new AtomicReference<>();
      PayloadCodec slowOnReferences =
          new PayloadCodec() {
            @Override
            @Nonnull
            public List<Payload> encode(@Nonnull List<Payload> payloads) {
              int before = envelope.referenceEncodes.get();
              List<Payload> encoded = envelope.encode(payloads);
              if (envelope.referenceEncodes.get() > before) {
                referenceEncodeThread.set(Thread.currentThread());
                sleepUninterruptibly(OFFLOAD_INTERVAL.toMillis());
              }
              return encoded;
            }

            @Override
            @Nonnull
            public List<Payload> decode(@Nonnull List<Payload> payloads) {
              return envelope.decode(payloads);
            }
          };
      HeartbeatContextImpl ctx =
          createHeartbeatContextWithStorage(
              driver,
              0,
              true,
              new CodecDataConverter(
                  DefaultDataConverter.STANDARD_INSTANCE,
                  Collections.singletonList(slowOnReferences)));

      ctx.heartbeat("details");

      ArgumentCaptor<RecordActivityTaskHeartbeatRequest> sent =
          ArgumentCaptor.forClass(RecordActivityTaskHeartbeatRequest.class);
      verify(blockingStub).recordActivityTaskHeartbeat(sent.capture());
      assertTrue(
          "the heartbeat should carry an encoded reference",
          sent.getValue()
              .getDetails()
              .getPayloads(0)
              .containsMetadata("__temporal_external_storage_reference"));
      assertEquals(1, envelope.referenceEncodes.get());
      // The first heartbeat is sent synchronously, so the calling thread is the heartbeat's.
      assertSame(
          "the reference codec should run on the heartbeat's thread, not the driver's",
          Thread.currentThread(),
          referenceEncodeThread.get());
    } finally {
      driverThread.shutdownNow();
    }
  }

  private HeartbeatContextImpl createHeartbeatContextWithStorage(StorageDriver driver) {
    return createHeartbeatContextWithStorage(driver, 100, false, GlobalDataConverter.get());
  }

  private HeartbeatContextImpl createHeartbeatContextWithStorage(
      StorageDriver driver, int threshold, boolean encodeReferences, DataConverter converter) {
    ExternalStorage.Builder storage =
        ExternalStorage.newBuilder().setDriver(driver).setPayloadSizeThreshold(threshold);
    ExternalStorageRunner runner =
        ExternalStorageRunner.create(
            (encodeReferences ? storage : plainReferences(storage)).build(),
            "default",
            PayloadCache.disabled(),
            new NoopScope());
    return new HeartbeatContextImpl(
        service,
        "test-namespace",
        activityInfoWithHeartbeatTimeout(Duration.ZERO),
        converter,
        heartbeatExecutor,
        scheduledHeartbeats,
        new NoopScope(),
        "test-identity",
        Duration.ofSeconds(60),
        OFFLOAD_INTERVAL,
        runner,
        PayloadErrorLimits.NONE,
        TEST_BUFFER_MILLIS);
  }

  private static String largeDetails(String tag) {
    return tag + String.join("", Collections.nCopies(20, "0123456789"));
  }

  private static void sleepUninterruptibly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /** Completes each store on {@code completer} after {@code delayMillis}. */
  private static final class DelayedDriver implements StorageDriver {
    private final StorageDriver delegate;
    private final ScheduledExecutorService completer;
    private final long delayMillis;
    volatile CancellationToken<?> lastToken;

    DelayedDriver(StorageDriver delegate, ScheduledExecutorService completer, long delayMillis) {
      this.delegate = delegate;
      this.completer = completer;
      this.delayMillis = delayMillis;
    }

    @Override
    public String getName() {
      return delegate.getName();
    }

    @Override
    public String getType() {
      return delegate.getType();
    }

    @Override
    public CompletableFuture<List<StorageDriverClaim>> store(
        StorageDriverStoreContext context, List<Payload> payloads) {
      lastToken = context.getCancellationToken();
      CompletableFuture<List<StorageDriverClaim>> claims = new CompletableFuture<>();
      completer.schedule(
          () -> delegate.store(context, payloads).whenComplete(complete(claims)),
          delayMillis,
          TimeUnit.MILLISECONDS);
      return claims;
    }

    @Override
    public CompletableFuture<List<Payload>> retrieve(
        StorageDriverRetrieveContext context, List<StorageDriverClaim> claims) {
      return delegate.retrieve(context, claims);
    }

    private static <T> java.util.function.BiConsumer<T, Throwable> complete(
        CompletableFuture<T> target) {
      return (value, failure) -> {
        if (failure != null) {
          target.completeExceptionally(failure);
        } else {
          target.complete(value);
        }
      };
    }
  }

  /** Never completes its first store, so the SDK has to abandon it. */
  private static final class BlockingDriver implements StorageDriver {
    final CountDownLatch storeStarted = new CountDownLatch(1);
    final AtomicInteger stores = new AtomicInteger();
    private final Map<String, Payload> objects = new HashMap<>();
    private volatile CancellationToken<?> firstStoreToken;
    private int counter = 0;

    boolean firstCancelled() {
      CancellationToken<?> token = firstStoreToken;
      return token != null && token.isCancellationRequested();
    }

    @Override
    public String getName() {
      return "blocking";
    }

    @Override
    public String getType() {
      return "test.blocking";
    }

    @Override
    public synchronized CompletableFuture<List<StorageDriverClaim>> store(
        StorageDriverStoreContext context, List<Payload> payloads) {
      if (stores.getAndIncrement() == 0) {
        firstStoreToken = context.getCancellationToken();
        storeStarted.countDown();
        return new CompletableFuture<>();
      }
      List<StorageDriverClaim> claims = new ArrayList<>();
      for (Payload payload : payloads) {
        String key = "k-" + (counter++);
        objects.put(key, payload);
        claims.add(new StorageDriverClaim(Collections.singletonMap("key", key)));
      }
      return CompletableFuture.completedFuture(claims);
    }

    @Override
    public synchronized CompletableFuture<List<Payload>> retrieve(
        StorageDriverRetrieveContext context, List<StorageDriverClaim> claims) {
      List<Payload> payloads = new ArrayList<>();
      for (StorageDriverClaim claim : claims) {
        payloads.add(objects.get(claim.getClaimData().get("key")));
      }
      return CompletableFuture.completedFuture(payloads);
    }
  }
}
