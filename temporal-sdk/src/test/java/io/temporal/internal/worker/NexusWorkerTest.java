package io.temporal.internal.worker;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.Futures;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.uber.m3.tally.NoopScope;
import com.uber.m3.tally.RootScopeBuilder;
import com.uber.m3.tally.Scope;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.nexusrpc.Operation;
import io.nexusrpc.Service;
import io.nexusrpc.handler.HandlerException;
import io.nexusrpc.handler.OperationHandler;
import io.nexusrpc.handler.OperationImpl;
import io.nexusrpc.handler.ServiceImpl;
import io.temporal.api.common.v1.Memo;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.common.v1.WorkflowType;
import io.temporal.api.enums.v1.NexusHandlerErrorRetryBehavior;
import io.temporal.api.failure.v1.ApplicationFailureInfo;
import io.temporal.api.failure.v1.Failure;
import io.temporal.api.namespace.v1.NamespaceInfo;
import io.temporal.api.nexus.v1.Request;
import io.temporal.api.nexus.v1.Response;
import io.temporal.api.nexus.v1.StartOperationRequest;
import io.temporal.api.nexus.v1.StartOperationResponse;
import io.temporal.api.sdk.v1.ExternalStorageReference;
import io.temporal.api.workflowservice.v1.GetSystemInfoResponse;
import io.temporal.api.workflowservice.v1.PollNexusTaskQueueRequest;
import io.temporal.api.workflowservice.v1.PollNexusTaskQueueResponse;
import io.temporal.api.workflowservice.v1.RespondNexusTaskCompletedRequest;
import io.temporal.api.workflowservice.v1.RespondNexusTaskFailedRequest;
import io.temporal.api.workflowservice.v1.ShutdownWorkerRequest;
import io.temporal.api.workflowservice.v1.ShutdownWorkerResponse;
import io.temporal.api.workflowservice.v1.SignalWithStartWorkflowExecutionRequest;
import io.temporal.api.workflowservice.v1.WorkflowServiceGrpc;
import io.temporal.client.WorkflowClient;
import io.temporal.common.CancellationToken;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.common.interceptors.WorkerInterceptor;
import io.temporal.common.reporter.TestStatsReporter;
import io.temporal.internal.nexus.NexusTaskHandlerImpl;
import io.temporal.internal.nexus.system.SystemNexusDataConverter;
import io.temporal.internal.payload.limits.LimitClass;
import io.temporal.internal.payload.limits.LimitSeverity;
import io.temporal.internal.payload.limits.PayloadErrorLimits;
import io.temporal.internal.payload.limits.PayloadLimitViolation;
import io.temporal.internal.payload.limits.PayloadLimitViolationException;
import io.temporal.internal.payload.storage.ExternalStorageOperations;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.payload.storage.ReferenceFailingCodec;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.internal.payload.visitor.SystemNexusPayloads;
import io.temporal.nexus.OnCompleteRequest;
import io.temporal.nexus.OnCompleteRequestResult;
import io.temporal.nexus.OnCompleteResponse;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.context.NexusSerializationContext;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.payload.storage.PayloadCache;
import io.temporal.payload.storage.StorageDriver;
import io.temporal.payload.storage.StorageDriverClaim;
import io.temporal.payload.storage.StorageDriverNexusInfo;
import io.temporal.payload.storage.StorageDriverRetrieveContext;
import io.temporal.payload.storage.StorageDriverStoreContext;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.testUtils.Eventually;
import io.temporal.worker.MetricsType;
import io.temporal.worker.WorkerMetricsTag;
import io.temporal.worker.tuning.FixedSizeSlotSupplier;
import io.temporal.worker.tuning.PollerBehaviorSimpleMaximum;
import io.temporal.worker.tuning.SlotSupplier;
import io.temporal.workflow.SignalWithStartWorkflowRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;
import org.slf4j.LoggerFactory;

public class NexusWorkerTest {

  private static final String KNOWN_SYSTEM_TYPE =
      SignalWithStartWorkflowExecutionRequest.getDescriptor().getFullName();

  private final TestStatsReporter reporter = new TestStatsReporter();
  private final Scope metricsScope =
      new RootScopeBuilder().reporter(reporter).reportEvery(com.uber.m3.util.Duration.ofMillis(10));

  @Test
  public void interruptingShutdownCancelsInFlightStorage() throws Exception {
    NexusWorker worker = worker();

    try (ShutdownManager shutdownManager = new ShutdownManager()) {
      worker.shutdown(shutdownManager, true).get();
    }

    assertTrue(worker.storageCancellation.token().isCancellationRequested());
  }

  @Test
  public void gracefulShutdownLeavesStorageRunning() throws Exception {
    NexusWorker worker = worker();

    try (ShutdownManager shutdownManager = new ShutdownManager()) {
      worker.shutdown(shutdownManager, false).get();
    }

    assertFalse(worker.storageCancellation.token().isCancellationRequested());
  }

  /**
   * A forced shutdown cancels in-flight external storage. That cancellation means we abandoned the
   * task, not that the handler failed, so nothing may be reported to the server.
   */
  @Test
  public void storageCancelledByAForcedShutdownIsNotReportedAsATaskFailure() throws Exception {
    CountDownLatch storeEntered = new CountDownLatch(1);
    // Never completes: the store is still in flight when the shutdown cancels it.
    BlockingDriver driver = new BlockingDriver(storeEntered, new CompletableFuture<>());

    Fixture fixture = new Fixture(driver);
    assertTrue(fixture.worker.start());
    assertTrue("the store must be reached", storeEntered.await(10, TimeUnit.SECONDS));

    try (ShutdownManager shutdownManager = new ShutdownManager()) {
      fixture.worker.shutdown(shutdownManager, true).get();
    }

    verify(fixture.blockingStub, never()).respondNexusTaskFailed(any());
  }

  /**
   * Cancelling storage means we abandoned the work. Storage genuinely breaking at the same moment
   * is a different thing and must still reach the server.
   */
  @Test
  public void storageBreakingDuringAForcedShutdownIsStillReported() throws Exception {
    Fixture fixture = new Fixture(brokenDriver());
    // Already shutting down when the task runs, so a real failure has to survive the cancellation.
    fixture.worker.storageCancellation.cancel();
    CountDownLatch reported = reportedLatch(fixture);

    try {
      assertTrue(fixture.worker.start());
      assertTrue(
          "a real storage failure must still be reported", reported.await(10, TimeUnit.SECONDS));
    } finally {
      shutdown(fixture);
    }

    verify(fixture.blockingStub).respondNexusTaskFailed(any(RespondNexusTaskFailedRequest.class));
  }

  /**
   * Storage breaking on the way out still has to reach the server, and that report must not go back
   * through storage: storage is the thing that just failed.
   */
  @Test
  public void anOutboundStorageFailureIsReportedWithoutRetryingStorage() throws Exception {
    BlockingDriver driver = brokenDriver();
    Fixture fixture = new Fixture(driver);
    CountDownLatch reported = reportedLatch(fixture);

    try {
      assertTrue(fixture.worker.start());
      assertTrue("the storage failure must be reported", reported.await(10, TimeUnit.SECONDS));
    } finally {
      shutdown(fixture);
    }

    verify(fixture.blockingStub, never()).respondNexusTaskCompleted(any());
    assertEquals("the report must not go through storage again", 1, driver.stores.get());
  }

  @Test
  public void anOutboundStorageFailureIsCausedByTheDriverError() throws Exception {
    Failure failure = runToFailure(new Fixture(brokenDriver())).getFailure();

    assertEquals("External storage failed for a nexus task", failure.getMessage());
    assertEquals("storage unavailable", failure.getCause().getMessage());
  }

  @Test
  public void anOutboundStorageFailureWithNoDriverErrorKeepsItsMessage() throws Exception {
    BlockingDriver driver =
        new BlockingDriver(
            new CountDownLatch(1), CompletableFuture.completedFuture(Collections.emptyList()));

    Failure failure = runToFailure(new Fixture(driver)).getFailure();

    assertEquals("External storage failed for a nexus task", failure.getMessage());
    assertEquals(
        "Storage driver 'blocking' returned 0 claims for 1 payloads",
        failure.getCause().getMessage());
  }

  @Test
  public void aReplyIsStoredUnderTheOperationItAnswers() throws Exception {
    BlockingDriver driver = brokenDriver();
    NexusTaskHandler.Result handled = syncSuccess();
    Fixture fixture =
        new Fixture(
            driver,
            new NoopScope(),
            new NexusTaskHandler.Result(
                handled.getResponse(),
                new NexusSerializationContext("endpoint", "service", "operation")));
    CountDownLatch reported = reportedLatch(fixture);

    try {
      assertTrue(fixture.worker.start());
      assertTrue(reported.await(10, TimeUnit.SECONDS));
    } finally {
      shutdown(fixture);
    }

    assertEquals(
        Collections.singletonList(new StorageDriverNexusInfo("endpoint", "service", "operation")),
        driver.targets);
  }

  /**
   * A task whose payloads live in external storage cannot be handled by a worker with no storage
   * configured. That has to be reported rather than silently dropped.
   */
  @Test
  public void anExternallyStoredTaskWithNoStorageConfiguredIsReported() throws Exception {
    Fixture fixture = new Fixture(null, storageReference());
    CountDownLatch reported = reportedLatch(fixture);

    try {
      assertTrue(fixture.worker.start());
      assertTrue("the missing storage must be reported", reported.await(10, TimeUnit.SECONDS));
    } finally {
      shutdown(fixture);
    }

    verify(fixture.blockingStub, never()).respondNexusTaskCompleted(any());
  }

  /** One task counts one exec failure, however many reply attempts a storage failure costs. */
  @Test
  public void anOutboundStorageFailureCountsOneExecFailure() throws Exception {
    Fixture fixture = new Fixture(brokenDriver(), metricsScope, syncSuccess());
    CountDownLatch reported = reportedLatch(fixture);

    try {
      assertTrue(fixture.worker.start());
      assertTrue("the storage failure must be reported", reported.await(10, TimeUnit.SECONDS));
    } finally {
      shutdown(fixture);
    }

    Eventually.assertEventually(
        Duration.ofSeconds(10),
        () ->
            reporter.assertCounter(
                MetricsType.NEXUS_EXEC_FAILED_COUNTER,
                execFailedTags(MetricsTag.TASK_FAILURE_VALUE_HANDLER_ERROR_INTERNAL),
                1));
  }

  /**
   * A handler failure is already counted under its own reason. Storage breaking while reporting it
   * must not count the same task a second time.
   */
  @Test
  public void aHandlerFailureFollowedByAStorageFailureCountsOneExecFailure() throws Exception {
    Fixture fixture = new Fixture(brokenDriver(), metricsScope, operationFailure());
    CountDownLatch reported = reportedLatch(fixture);

    try {
      assertTrue(fixture.worker.start());
      assertTrue("the storage failure must be reported", reported.await(10, TimeUnit.SECONDS));
    } finally {
      shutdown(fixture);
    }

    Eventually.assertEventually(
        Duration.ofSeconds(10),
        () ->
            reporter.assertCounter(
                MetricsType.NEXUS_EXEC_FAILED_COUNTER,
                execFailedTags(MetricsTag.TASK_FAILURE_VALUE_OPERATION_FAILED),
                1));
    reporter.assertNoMetric(
        MetricsType.NEXUS_EXEC_FAILED_COUNTER,
        execFailedTags(MetricsTag.TASK_FAILURE_VALUE_HANDLER_ERROR_INTERNAL));
  }

  @Test
  public void aCodecFailingOnTheReplyReferenceIsReportedAsAnInternalHandlerError()
      throws Exception {
    ReferenceFailingCodec codec = new ReferenceFailingCodec();
    TestStorageDriver driver = TestStorageDriver.create();
    codec.failEncodes(1);
    Fixture fixture =
        new Fixture(
            encodingStorage(driver),
            codecConverter(codec),
            null,
            metricsScope,
            syncSuccess(),
            new NamespaceCapabilities());

    RespondNexusTaskFailedRequest sent = runToFailure(fixture);

    verify(fixture.blockingStub, never()).respondNexusTaskCompleted(any());
    assertEquals("the result must have been stored", 1, driver.stores.get());
    assertCodecFailure(sent);
  }

  @Test
  public void aCodecFailingOnAnInputReferenceIsReportedAsAnInternalHandlerError() throws Exception {
    ReferenceFailingCodec codec = new ReferenceFailingCodec();
    ExternalStorageRunner storage = encodingStorage(TestStorageDriver.create());
    Payloads.Builder input =
        Payloads.newBuilder()
            .addPayloads(Payload.newBuilder().setData(ByteString.copyFrom("input", UTF_8)));
    storage.store(input, null, null, CancellationToken.none());
    ExternalStorageOperations.encodeReferences(storage, input, codec);
    codec.failDecodes(1);
    Fixture fixture =
        new Fixture(
            storage,
            codecConverter(codec),
            input.getPayloads(0),
            metricsScope,
            syncSuccess(),
            new NamespaceCapabilities());

    RespondNexusTaskFailedRequest sent = runToFailure(fixture);

    verify(fixture.handler, never()).handle(any(), any());
    assertCodecFailure(sent);
  }

  /** The task fails as it does when the codec fails on any other payload of the operation. */
  private void assertCodecFailure(RespondNexusTaskFailedRequest sent) {
    Failure failure = sent.getFailure();
    assertEquals("internal handler error", failure.getMessage());
    assertEquals("INTERNAL", failure.getNexusHandlerFailureInfo().getType());
    assertEquals(
        NexusHandlerErrorRetryBehavior.NEXUS_HANDLER_ERROR_RETRY_BEHAVIOR_UNSPECIFIED,
        failure.getNexusHandlerFailureInfo().getRetryBehavior());
    assertEquals(ReferenceFailingCodec.MESSAGE, failure.getCause().getMessage());
    Eventually.assertEventually(
        Duration.ofSeconds(10),
        () ->
            reporter.assertCounter(
                MetricsType.NEXUS_EXEC_FAILED_COUNTER,
                execFailedTags(MetricsTag.TASK_FAILURE_VALUE_HANDLER_ERROR_INTERNAL),
                1));
  }

  private static ExternalStorageRunner encodingStorage(StorageDriver driver) {
    return ExternalStorageRunner.create(
        ExternalStorage.newBuilder().setDriver(driver).setPayloadSizeThreshold(0).build(),
        "default",
        PayloadCache.disabled(),
        new NoopScope());
  }

  private static DataConverter codecConverter(ReferenceFailingCodec codec) {
    return new CodecDataConverter(
        DefaultDataConverter.STANDARD_INSTANCE, Collections.singletonList(codec));
  }

  /** Runs the fixture's task and returns the one failure the worker reports for it. */
  private static RespondNexusTaskFailedRequest runToFailure(Fixture fixture) throws Exception {
    CountDownLatch reported = reportedLatch(fixture);
    try {
      assertTrue(fixture.worker.start());
      assertTrue("the failure must be reported", reported.await(10, TimeUnit.SECONDS));
    } finally {
      shutdown(fixture);
    }
    ArgumentCaptor<RespondNexusTaskFailedRequest> sent =
        ArgumentCaptor.forClass(RespondNexusTaskFailedRequest.class);
    verify(fixture.blockingStub).respondNexusTaskFailed(sent.capture());
    return sent.getValue();
  }

  @Service(name = "service")
  public interface SystemInputService {
    @Operation(name = "operation")
    String operation(SignalWithStartWorkflowRequest input);
  }

  @ServiceImpl(service = SystemInputService.class)
  public static class SystemInputServiceImpl {
    volatile SignalWithStartWorkflowRequest input;

    @OperationImpl
    public OperationHandler<SignalWithStartWorkflowRequest, String> operation() {
      return OperationHandler.sync(
          (context, details, request) -> {
            input = request;
            return "handled";
          });
    }
  }

  @Service(name = "service")
  public interface NotificationInputService {
    @Operation(name = "operation")
    OnCompleteResponse operation(OnCompleteRequest<TestOutput, WorkflowType> input);
  }

  @ServiceImpl(service = NotificationInputService.class)
  public static class NotificationInputServiceImpl {
    volatile OnCompleteRequest<TestOutput, WorkflowType> input;

    @OperationImpl
    public OperationHandler<OnCompleteRequest<TestOutput, WorkflowType>, OnCompleteResponse>
        operation() {
      return OperationHandler.sync(
          (context, details, request) -> {
            input = request;
            return OnCompleteResponse.newBuilder().build();
          });
    }
  }

  /** A test output of the source operation. */
  private static final class TestOutput {
    private int count;

    // Jackson calls this constructor.
    TestOutput() {}

    TestOutput(int count) {
      this.count = count;
    }
  }

  /** Wraps each payload. It fails to decode a payload that it did not wrap, such as an envelope. */
  private static final class WrappingCodec implements PayloadCodec {
    private static final ByteString ENCODING = ByteString.copyFrom("test/wrapped", UTF_8);

    @Nonnull
    @Override
    public List<Payload> encode(@Nonnull List<Payload> payloads) {
      List<Payload> result = new ArrayList<>(payloads.size());
      for (Payload payload : payloads) {
        result.add(
            Payload.newBuilder()
                .putMetadata("encoding", ENCODING)
                .setData(payload.toByteString())
                .build());
      }
      return result;
    }

    @Nonnull
    @Override
    public List<Payload> decode(@Nonnull List<Payload> payloads) {
      List<Payload> result = new ArrayList<>(payloads.size());
      for (Payload payload : payloads) {
        if (!ENCODING.equals(payload.getMetadataMap().get("encoding"))) {
          throw new IllegalStateException("The codec got a payload that it did not wrap");
        }
        try {
          result.add(Payload.parseFrom(payload.getData()));
        } catch (InvalidProtocolBufferException e) {
          throw new IllegalStateException(e);
        }
      }
      return result;
    }
  }

  /**
   * The worker polls a valid envelope. The real task handler decodes the user value in the envelope
   * with the user codec, and the codec gets only the payloads in the envelope.
   */
  @Test
  public void aSystemEnvelopeReachesTheHandlerWithItsUserValueDecoded() throws Exception {
    for (boolean withStorage : new boolean[] {false, true}) {
      String mode = withStorage ? "with storage" : "without storage";
      WrappingCodec codec = new WrappingCodec();
      DataConverter converter =
          new CodecDataConverter(
              DefaultDataConverter.STANDARD_INSTANCE, Collections.singletonList(codec));
      TestStorageDriver driver = TestStorageDriver.create();
      ExternalStorageRunner storage = withStorage ? encodingStorage(driver) : null;
      SignalWithStartWorkflowExecutionRequest.Builder request =
          SignalWithStartWorkflowExecutionRequest.newBuilder()
              .setMemo(
                  Memo.newBuilder().putFields("memo", converter.toPayload("workflow-input").get()));
      if (storage != null) {
        storage.store(request, null, null, CancellationToken.none());
        ExternalStorageOperations.encodeReferences(storage, request, codec);
      }
      SystemInputServiceImpl service = new SystemInputServiceImpl();
      handleSystemEnvelope(
          service, converter, storage, SystemNexusPayloads.pack(request.build()), mode);
      assertEquals(
          mode, Collections.singletonMap("memo", "workflow-input"), service.input.getMemo());
      assertEquals(mode, withStorage, driver.retrieves.get() > 0);
    }
  }

  /**
   * The input type of the operation gives the type arguments of a generic model. The handler must
   * get each value as the type argument that the operation declares.
   */
  @Test
  public void aNotificationEnvelopeDecodesAsTheDeclaredTypeArguments() throws Exception {
    for (boolean withStorage : new boolean[] {false, true}) {
      String mode = withStorage ? "with storage" : "without storage";
      WrappingCodec codec = new WrappingCodec();
      DataConverter converter =
          new CodecDataConverter(
              DefaultDataConverter.STANDARD_INSTANCE, Collections.singletonList(codec));
      TestStorageDriver driver = TestStorageDriver.create();
      ExternalStorageRunner storage = withStorage ? encodingStorage(driver) : null;
      OnCompleteRequest<TestOutput, WorkflowType> model =
          OnCompleteRequest.<TestOutput, WorkflowType>newBuilder()
              .setResult(OnCompleteRequestResult.success(new TestOutput(42)))
              .setSourceContext(WorkflowType.newBuilder().setName("source").build())
              .build();
      // The system converter encodes each value with the user converter.
      io.temporal.api.notificationservice.v1.OnCompleteRequest.Builder request =
          io.temporal.api.notificationservice.v1.OnCompleteRequest.parseFrom(
              new SystemNexusDataConverter(converter).toPayload(model).get().getData())
              .toBuilder();
      if (storage != null) {
        storage.store(request, null, null, CancellationToken.none());
        ExternalStorageOperations.encodeReferences(storage, request, codec);
      }
      NotificationInputServiceImpl service = new NotificationInputServiceImpl();
      handleSystemEnvelope(
          service, converter, storage, SystemNexusPayloads.pack(request.build()), mode);
      // Each cast fails if the worker decodes a value as some other type, such as a Map.
      TestOutput output = (TestOutput) service.input.getResult().getValue();
      WorkflowType sourceContext = service.input.getSourceContext();
      assertEquals(mode, 42, output.count);
      assertEquals(mode, "source", sourceContext.getName());
      assertEquals(mode, withStorage, driver.retrieves.get() > 0);
    }
  }

  /**
   * Polls {@code envelope} and handles it with the real task handler and {@code service}. Checks
   * that the worker reports a synchronous success.
   */
  private static void handleSystemEnvelope(
      Object service,
      DataConverter converter,
      @Nullable ExternalStorageRunner storage,
      Payload envelope,
      String mode)
      throws Exception {
    NexusTaskHandlerImpl taskHandler =
        new NexusTaskHandlerImpl(
            mock(WorkflowClient.class),
            "namespace",
            "task_queue",
            converter,
            new WorkerInterceptor[] {});
    taskHandler.registerNexusServiceImplementations(new Object[] {service});
    Fixture fixture =
        new Fixture(
            storage,
            converter,
            envelope,
            new NoopScope(),
            taskHandler,
            new NamespaceCapabilities());

    CountDownLatch replied = new CountDownLatch(1);
    Answer<Object> countDown =
        invocation -> {
          replied.countDown();
          return null;
        };
    when(fixture.blockingStub.respondNexusTaskCompleted(
            any(RespondNexusTaskCompletedRequest.class)))
        .thenAnswer(countDown);
    when(fixture.blockingStub.respondNexusTaskFailed(any(RespondNexusTaskFailedRequest.class)))
        .thenAnswer(countDown);
    try {
      assertTrue(fixture.worker.start());
      assertTrue(mode, replied.await(10, TimeUnit.SECONDS));
    } finally {
      shutdown(fixture);
    }

    verify(fixture.blockingStub, never()).respondNexusTaskFailed(any());
    ArgumentCaptor<RespondNexusTaskCompletedRequest> sent =
        ArgumentCaptor.forClass(RespondNexusTaskCompletedRequest.class);
    verify(fixture.blockingStub).respondNexusTaskCompleted(sent.capture());
    assertTrue(mode, sent.getValue().getResponse().getStartOperation().hasSyncSuccess());
  }

  /**
   * A worker with a newer SDK can know a message type that this worker does not know. Thus the task
   * fails with a retryable internal handler error.
   */
  @Test
  public void aSystemEnvelopeOfAnUnknownMessageTypeIsARetryableInternalHandlerError()
      throws Exception {
    String type = "temporal.api.workflowservice.v1.UnknownRequest";
    assertInvalidSystemEnvelope(
        systemEnvelope("binary/protobuf", type, ByteString.EMPTY),
        HandlerException.ErrorType.INTERNAL,
        "unrecognized system Nexus envelope message type \"" + type + "\"",
        NexusHandlerErrorRetryBehavior.NEXUS_HANDLER_ERROR_RETRY_BEHAVIOR_RETRYABLE);
  }

  @Test
  public void aSystemEnvelopeWithNoMessageTypeIsABadRequest() throws Exception {
    assertBadSystemEnvelope(systemEnvelope("binary/protobuf", null, ByteString.EMPTY));
  }

  @Test
  public void aSystemEnvelopeWithAnUnsupportedEncodingIsABadRequest() throws Exception {
    assertBadSystemEnvelope(
        systemEnvelope("json/plain", KNOWN_SYSTEM_TYPE, ByteString.copyFrom("{}", UTF_8)));
  }

  @Test
  public void aSystemEnvelopeWithMalformedDataIsABadRequest() throws Exception {
    assertBadSystemEnvelope(
        systemEnvelope(
            "binary/protobuf", KNOWN_SYSTEM_TYPE, ByteString.copyFrom(new byte[] {(byte) 0xff})));
  }

  /** A storage failure in a valid envelope is a storage failure, not an invalid envelope. */
  @Test
  public void aStorageFailureInASystemEnvelopeIsReportedAsAStorageFailure() throws Exception {
    TestStorageDriver driver = TestStorageDriver.create();
    ExternalStorageRunner storage = encodingStorage(driver);
    Payloads.Builder input =
        Payloads.newBuilder()
            .addPayloads(Payload.newBuilder().setData(ByteString.copyFrom("input", UTF_8)));
    storage.store(input, null, null, CancellationToken.none());
    driver.failRetrieves(100);
    Payload envelope =
        SystemNexusPayloads.pack(
            SignalWithStartWorkflowExecutionRequest.newBuilder().setInput(input).build());
    Fixture fixture =
        new Fixture(
            storage,
            DefaultDataConverter.newDefaultInstance(),
            envelope,
            metricsScope,
            syncSuccess(),
            new NamespaceCapabilities());

    RespondNexusTaskFailedRequest sent = runToFailure(fixture);

    verify(fixture.handler, never()).handle(any(), any());
    assertTrue("the worker must have tried to retrieve", driver.injectedFailures.get() > 0);
    Failure failure = sent.getFailure();
    assertEquals("External storage failed for a nexus task", failure.getMessage());
    assertEquals("INTERNAL", failure.getNexusHandlerFailureInfo().getType());
    Eventually.assertEventually(
        Duration.ofSeconds(10),
        () ->
            reporter.assertCounter(
                MetricsType.NEXUS_EXEC_FAILED_COUNTER,
                execFailedTags(MetricsTag.TASK_FAILURE_VALUE_HANDLER_ERROR_INTERNAL),
                1));
  }

  private static void assertBadSystemEnvelope(Payload envelope) throws Exception {
    assertInvalidSystemEnvelope(
        envelope,
        HandlerException.ErrorType.BAD_REQUEST,
        "invalid system Nexus operation input",
        NexusHandlerErrorRetryBehavior.NEXUS_HANDLER_ERROR_RETRY_BEHAVIOR_UNSPECIFIED);
  }

  /**
   * Runs a task with {@code envelope} as its input, one time without external storage and one time
   * with external storage. Each run must fail the task before the handler runs.
   */
  private static void assertInvalidSystemEnvelope(
      Payload envelope,
      HandlerException.ErrorType type,
      String message,
      NexusHandlerErrorRetryBehavior retryBehavior)
      throws Exception {
    for (boolean withStorage : new boolean[] {false, true}) {
      String mode = withStorage ? "with storage" : "without storage";
      TestStatsReporter reporter = new TestStatsReporter();
      try (Scope scope =
          new RootScopeBuilder()
              .reporter(reporter)
              .reportEvery(com.uber.m3.util.Duration.ofMillis(10))) {
        Fixture fixture =
            new Fixture(
                withStorage ? encodingStorage(TestStorageDriver.create()) : null,
                DefaultDataConverter.newDefaultInstance(),
                envelope,
                scope,
                syncSuccess(),
                new NamespaceCapabilities());

        RespondNexusTaskFailedRequest sent = runToFailure(fixture);

        verify(fixture.handler, never()).handle(any(), any());
        Failure failure = sent.getFailure();
        assertEquals(mode, message, failure.getMessage());
        assertEquals(mode, type.name(), failure.getNexusHandlerFailureInfo().getType());
        assertEquals(mode, retryBehavior, failure.getNexusHandlerFailureInfo().getRetryBehavior());
        Eventually.assertEventually(
            Duration.ofSeconds(10),
            () ->
                reporter.assertCounter(
                    MetricsType.NEXUS_EXEC_FAILED_COUNTER,
                    execFailedTags("handler_error_" + type.name()),
                    1));
      }
    }
  }

  /** A payload with the system Nexus marker and the given encoding, message type, and data. */
  private static Payload systemEnvelope(
      String encoding, @Nullable String messageType, ByteString data) {
    Payload.Builder payload =
        Payload.newBuilder()
            .putMetadata("__temporal_system_payload", ByteString.copyFrom("true", UTF_8))
            .putMetadata("encoding", ByteString.copyFrom(encoding, UTF_8))
            .setData(data);
    if (messageType != null) {
      payload.putMetadata("messageType", ByteString.copyFrom(messageType, UTF_8));
    }
    return payload.build();
  }

  /**
   * A completion over the namespace's payload error limit is reported as a retryable handler error
   * instead, and counted once as PayloadsTooLarge.
   */
  @Test
  public void aCompletionOverThePayloadErrorLimitFailsTheTaskRetryably() throws Exception {
    Fixture fixture = new Fixture(metricsScope, payloadErrorLimits(), syncSuccess());
    when(fixture.blockingStub.respondNexusTaskCompleted(
            any(RespondNexusTaskCompletedRequest.class)))
        .thenThrow(payloadLimitViolation());
    CountDownLatch reported = reportedLatch(fixture);

    try {
      assertTrue(fixture.worker.start());
      assertTrue("the violation must be reported", reported.await(10, TimeUnit.SECONDS));
    } finally {
      shutdown(fixture);
    }

    ArgumentCaptor<RespondNexusTaskFailedRequest> sent =
        ArgumentCaptor.forClass(RespondNexusTaskFailedRequest.class);
    verify(fixture.blockingStub).respondNexusTaskFailed(sent.capture());
    Failure failure = sent.getValue().getFailure();
    assertEquals("INTERNAL", failure.getNexusHandlerFailureInfo().getType());
    assertEquals(
        NexusHandlerErrorRetryBehavior.NEXUS_HANDLER_ERROR_RETRY_BEHAVIOR_RETRYABLE,
        failure.getNexusHandlerFailureInfo().getRetryBehavior());
    assertEquals("PayloadsTooLarge", failure.getCause().getApplicationFailureInfo().getType());
    Eventually.assertEventually(
        Duration.ofSeconds(10),
        () ->
            reporter.assertCounter(
                MetricsType.NEXUS_EXEC_FAILED_COUNTER,
                execFailedTags(MetricsTag.TASK_FAILURE_VALUE_PAYLOADS_TOO_LARGE),
                1));
  }

  /**
   * An operation failure is already counted under its own reason. Its report being over the payload
   * error limit must not count the same task a second time.
   */
  @Test
  public void anOperationFailureOverThePayloadErrorLimitCountsOneExecFailure() throws Exception {
    Fixture fixture = new Fixture(metricsScope, payloadErrorLimits(), operationFailure());
    when(fixture.blockingStub.respondNexusTaskCompleted(
            any(RespondNexusTaskCompletedRequest.class)))
        .thenThrow(payloadLimitViolation());
    CountDownLatch reported = reportedLatch(fixture);

    try {
      assertTrue(fixture.worker.start());
      assertTrue("the violation must be reported", reported.await(10, TimeUnit.SECONDS));
    } finally {
      shutdown(fixture);
    }

    Eventually.assertEventually(
        Duration.ofSeconds(10),
        () ->
            reporter.assertCounter(
                MetricsType.NEXUS_EXEC_FAILED_COUNTER,
                execFailedTags(MetricsTag.TASK_FAILURE_VALUE_OPERATION_FAILED),
                1));
    reporter.assertNoMetric(
        MetricsType.NEXUS_EXEC_FAILED_COUNTER,
        execFailedTags(MetricsTag.TASK_FAILURE_VALUE_PAYLOADS_TOO_LARGE));
  }

  @Test
  public void repliesCarryTheNamespacePayloadErrorLimits() throws Exception {
    NamespaceCapabilities capabilities = payloadErrorLimits();
    Fixture fixture = new Fixture(new NoopScope(), capabilities, syncSuccess());
    CountDownLatch completed = new CountDownLatch(1);
    when(fixture.blockingStub.respondNexusTaskCompleted(
            any(RespondNexusTaskCompletedRequest.class)))
        .thenAnswer(
            (Answer<Object>)
                invocation -> {
                  completed.countDown();
                  return null;
                });

    try {
      assertTrue(fixture.worker.start());
      assertTrue("the task must complete", completed.await(10, TimeUnit.SECONDS));
    } finally {
      shutdown(fixture);
    }

    PayloadErrorLimits limits = capabilities.getPayloadErrorLimits();
    assertNotNull(limits);
    verify(fixture.blockingStub).withOption(PayloadErrorLimits.CALL_OPTIONS_KEY, limits);
  }

  @Test
  public void applicationReplyWarningKeepsItsPreviousMessage() throws Exception {
    Fixture fixture = new Fixture(new NoopScope(), new NamespaceCapabilities(), syncSuccess());
    when(fixture.blockingStub.respondNexusTaskCompleted(
            any(RespondNexusTaskCompletedRequest.class)))
        .thenThrow(Status.INVALID_ARGUMENT.asRuntimeException());
    CompletableFuture<String> warning = new CompletableFuture<>();
    Logger logger = (Logger) LoggerFactory.getLogger(NexusWorker.class);
    Level previousLevel = logger.getLevel();
    AppenderBase<ILoggingEvent> appender =
        new AppenderBase<ILoggingEvent>() {
          @Override
          protected void append(ILoggingEvent event) {
            String message = event.getFormattedMessage();
            if (message.startsWith("Failure during reporting of nexus task result")) {
              warning.complete(message);
            }
          }
        };
    appender.start();
    logger.addAppender(appender);
    logger.setLevel(Level.WARN);

    try {
      assertTrue(fixture.worker.start());
      assertEquals(
          "Failure during reporting of nexus task result to the server.",
          warning.get(5, TimeUnit.SECONDS));
    } finally {
      logger.detachAppender(appender);
      logger.setLevel(previousLevel);
      appender.stop();
      shutdown(fixture);
    }
  }

  /** A worker wired to {@code driver}, polling exactly one nexus task that returns a payload. */
  private static final class Fixture {
    final NexusWorker worker;
    final WorkflowServiceGrpc.WorkflowServiceBlockingStub blockingStub;
    final NexusTaskHandler handler;

    Fixture(StorageDriver driver) throws Exception {
      this(driver, null, new NoopScope(), syncSuccess());
    }

    Fixture(StorageDriver driver, Payload inboundPayload) throws Exception {
      this(driver, inboundPayload, new NoopScope(), syncSuccess());
    }

    Fixture(StorageDriver driver, Scope metricsScope, NexusTaskHandler.Result handlerResult)
        throws Exception {
      this(driver, null, metricsScope, handlerResult);
    }

    Fixture(
        Scope metricsScope,
        NamespaceCapabilities namespaceCapabilities,
        NexusTaskHandler.Result handlerResult)
        throws Exception {
      this(
          null,
          DefaultDataConverter.newDefaultInstance(),
          null,
          metricsScope,
          handlerResult,
          namespaceCapabilities);
    }

    private Fixture(
        StorageDriver driver,
        Payload inboundPayload,
        Scope metricsScope,
        NexusTaskHandler.Result handlerResult)
        throws Exception {
      this(
          driver == null
              ? null
              : ExternalStorageRunner.create(
                  ExternalStorage.newBuilder().setDriver(driver).setPayloadSizeThreshold(0).build(),
                  "default",
                  PayloadCache.disabled(),
                  new NoopScope()),
          DefaultDataConverter.newDefaultInstance(),
          inboundPayload,
          metricsScope,
          handlerResult,
          new NamespaceCapabilities());
    }

    Fixture(
        ExternalStorageRunner storage,
        DataConverter dataConverter,
        Payload inboundPayload,
        Scope metricsScope,
        NexusTaskHandler.Result handlerResult,
        NamespaceCapabilities namespaceCapabilities)
        throws Exception {
      this(
          storage,
          dataConverter,
          inboundPayload,
          metricsScope,
          mockHandler(handlerResult),
          namespaceCapabilities);
    }

    Fixture(
        ExternalStorageRunner storage,
        DataConverter dataConverter,
        Payload inboundPayload,
        Scope metricsScope,
        NexusTaskHandler handler,
        NamespaceCapabilities namespaceCapabilities)
        throws Exception {
      this.handler = handler;
      WorkflowServiceStubs service = mock(WorkflowServiceStubs.class);
      when(service.getServerCapabilities())
          .thenReturn(() -> GetSystemInfoResponse.Capabilities.getDefaultInstance());

      blockingStub = mock(WorkflowServiceGrpc.WorkflowServiceBlockingStub.class);
      WorkflowServiceGrpc.WorkflowServiceFutureStub futureStub =
          mock(WorkflowServiceGrpc.WorkflowServiceFutureStub.class);
      when(futureStub.shutdownWorker(any(ShutdownWorkerRequest.class)))
          .thenReturn(Futures.immediateFuture(ShutdownWorkerResponse.newBuilder().build()));
      when(service.blockingStub()).thenReturn(blockingStub);
      when(service.futureStub()).thenReturn(futureStub);
      when(blockingStub.withOption(any(), any())).thenReturn(blockingStub);

      PollNexusTaskQueueResponse pollResponse =
          PollNexusTaskQueueResponse.newBuilder()
              .setTaskToken(ByteString.copyFrom("token", UTF_8))
              .setRequest(
                  Request.newBuilder()
                      .setCapabilities(
                          Request.Capabilities.newBuilder().setTemporalFailureResponses(true))
                      .setStartOperation(startOperation(inboundPayload)))
              .build();
      CountDownLatch blockPolls = new CountDownLatch(1);
      when(blockingStub.pollNexusTaskQueue(any(PollNexusTaskQueueRequest.class)))
          .thenReturn(pollResponse)
          .thenAnswer(
              (Answer<PollNexusTaskQueueResponse>)
                  invocation -> {
                    blockPolls.await();
                    return null;
                  });

      worker =
          new NexusWorker(
              service,
              "namespace",
              "task_queue",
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
              dataConverter,
              new FixedSizeSlotSupplier<>(10),
              namespaceCapabilities);
    }
  }

  private static NexusTaskHandler mockHandler(NexusTaskHandler.Result result) throws Exception {
    NexusTaskHandler handler = mock(NexusTaskHandler.class);
    when(handler.start()).thenReturn(true);
    when(handler.handle(any(), any())).thenReturn(result);
    return handler;
  }

  /** Counts down once the worker reports a task failure to the server. */
  private static CountDownLatch reportedLatch(Fixture fixture) {
    CountDownLatch reported = new CountDownLatch(1);
    when(fixture.blockingStub.respondNexusTaskFailed(any(RespondNexusTaskFailedRequest.class)))
        .thenAnswer(
            (Answer<Object>)
                invocation -> {
                  reported.countDown();
                  return null;
                });
    return reported;
  }

  private static void shutdown(Fixture fixture) throws Exception {
    try (ShutdownManager shutdownManager = new ShutdownManager()) {
      fixture.worker.shutdown(shutdownManager, true).get();
    }
  }

  /** A driver whose every store fails outright. */
  private static BlockingDriver brokenDriver() {
    CompletableFuture<List<StorageDriverClaim>> broken = new CompletableFuture<>();
    broken.completeExceptionally(new IllegalStateException("storage unavailable"));
    return new BlockingDriver(new CountDownLatch(1), broken);
  }

  /** The tags the worker puts on {@code NEXUS_EXEC_FAILED_COUNTER}. */
  private static Map<String, String> execFailedTags(String failureReason) {
    return ImmutableMap.of(
        MetricsTag.WORKER_TYPE,
        WorkerMetricsTag.WorkerType.NEXUS_WORKER.getValue(),
        MetricsTag.NEXUS_SERVICE,
        "service",
        MetricsTag.NEXUS_OPERATION,
        "operation",
        MetricsTag.TASK_FAILURE_TYPE,
        failureReason);
  }

  private static NamespaceCapabilities payloadErrorLimits() {
    NamespaceCapabilities capabilities = new NamespaceCapabilities();
    capabilities.setFromLimits(
        NamespaceInfo.Limits.newBuilder()
            .setBlobSizeLimitError(100)
            .setMemoSizeLimitError(100)
            .build());
    return capabilities;
  }

  /** Returns what the payload limits interceptor throws for a reply over an error limit. */
  private static StatusRuntimeException payloadLimitViolation() {
    PayloadLimitViolation violation =
        new PayloadLimitViolation(
            "response.start_operation.sync_success.payload",
            LimitClass.BLOB,
            LimitSeverity.ERROR,
            1000,
            100);
    return Status.INVALID_ARGUMENT
        .withDescription(violation.getMessage())
        .withCause(new PayloadLimitViolationException(violation))
        .asRuntimeException();
  }

  private static NexusTaskHandler.Result syncSuccess() {
    Payload result = Payload.newBuilder().setData(ByteString.copyFrom("a result", UTF_8)).build();
    return new NexusTaskHandler.Result(
        Response.newBuilder()
            .setStartOperation(
                StartOperationResponse.newBuilder()
                    .setSyncSuccess(StartOperationResponse.Sync.newBuilder().setPayload(result)))
            .build());
  }

  /** An operation failure carrying a payload, so that reporting it has something to store. */
  private static NexusTaskHandler.Result operationFailure() {
    Payload detail = Payload.newBuilder().setData(ByteString.copyFrom("a detail", UTF_8)).build();
    return new NexusTaskHandler.Result(
        Response.newBuilder()
            .setStartOperation(
                StartOperationResponse.newBuilder()
                    .setFailure(
                        Failure.newBuilder()
                            .setMessage("operation failed")
                            .setApplicationFailureInfo(
                                ApplicationFailureInfo.newBuilder()
                                    .setDetails(Payloads.newBuilder().addPayloads(detail)))))
            .build());
  }

  private static StartOperationRequest.Builder startOperation(Payload inboundPayload) {
    StartOperationRequest.Builder request =
        StartOperationRequest.newBuilder().setService("service").setOperation("operation");
    if (inboundPayload != null) {
      request.setPayload(inboundPayload);
    }
    return request;
  }

  /**
   * A payload that looks like an external storage reference to {@code throwIfContainsReference}.
   */
  private static Payload storageReference() {
    return Payload.newBuilder()
        .putMetadata("encoding", ByteString.copyFrom("json/protobuf", UTF_8))
        .putMetadata(
            "messageType",
            ByteString.copyFrom(ExternalStorageReference.getDescriptor().getFullName(), UTF_8))
        .setData(ByteString.copyFrom("{}", UTF_8))
        .build();
  }

  /** Signals when a store is reached and answers every store with {@code answer}. */
  private static final class BlockingDriver implements StorageDriver {
    private final CountDownLatch storeEntered;
    private final CompletableFuture<List<StorageDriverClaim>> answer;
    final AtomicInteger stores = new AtomicInteger();
    final List<StorageDriverTargetInfo> targets = new CopyOnWriteArrayList<>();

    BlockingDriver(
        CountDownLatch storeEntered, CompletableFuture<List<StorageDriverClaim>> answer) {
      this.storeEntered = storeEntered;
      this.answer = answer;
    }

    @Override
    @Nonnull
    public String getName() {
      return "blocking";
    }

    @Override
    @Nonnull
    public String getType() {
      return "test.nexus.blocking";
    }

    @Override
    @Nonnull
    public CompletableFuture<List<StorageDriverClaim>> store(
        @Nonnull StorageDriverStoreContext context, @Nonnull List<Payload> payloads) {
      stores.incrementAndGet();
      targets.add(context.getTarget());
      storeEntered.countDown();
      return answer;
    }

    @Override
    @Nonnull
    public CompletableFuture<List<Payload>> retrieve(
        @Nonnull StorageDriverRetrieveContext context, @Nonnull List<StorageDriverClaim> claims) {
      List<Payload> payloads =
          new ArrayList<>(Collections.nCopies(claims.size(), Payload.getDefaultInstance()));
      return CompletableFuture.completedFuture(payloads);
    }
  }

  @SuppressWarnings("unchecked")
  private static NexusWorker worker() {
    WorkflowServiceStubs service = mock(WorkflowServiceStubs.class);
    when(service.getServerCapabilities())
        .thenReturn(() -> GetSystemInfoResponse.Capabilities.getDefaultInstance());
    return new NexusWorker(
        service,
        "ns",
        "tq",
        SingleWorkerOptions.newBuilder().build(),
        mock(NexusTaskHandler.class),
        DefaultDataConverter.newDefaultInstance(),
        mock(SlotSupplier.class),
        mock(NamespaceCapabilities.class));
  }
}
