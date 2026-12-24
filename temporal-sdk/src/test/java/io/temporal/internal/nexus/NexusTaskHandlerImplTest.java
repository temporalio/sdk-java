package io.temporal.internal.nexus;

import static org.mockito.Mockito.mock;

import com.google.protobuf.ByteString;
import com.uber.m3.tally.RootScopeBuilder;
import com.uber.m3.tally.Scope;
import com.uber.m3.util.Duration;
import io.nexusrpc.Header;
import io.nexusrpc.OperationException;
import io.nexusrpc.handler.*;
import io.temporal.api.common.v1.Link;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.nexus.v1.Request;
import io.temporal.api.nexus.v1.StartOperationRequest;
import io.temporal.api.nexus.v1.StartOperationResponse;
import io.temporal.api.workflowservice.v1.PollNexusTaskQueueResponse;
import io.temporal.client.WorkflowClient;
import io.temporal.common.CancellationToken;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.common.interceptors.WorkerInterceptor;
import io.temporal.common.reporter.TestStatsReporter;
import io.temporal.internal.worker.NexusTask;
import io.temporal.internal.worker.NexusTaskHandler;
import io.temporal.nexus.Nexus;
import io.temporal.nexus.TemporalNexusClient;
import io.temporal.nexus.TemporalOperation;
import io.temporal.nexus.TemporalOperationResult;
import io.temporal.workflow.shared.TestNexusServices;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.annotation.Nullable;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

public class NexusTaskHandlerImplTest {
  static final String NAMESPACE = "testNamespace";
  static final String TASK_QUEUE = "testTaskQueue";
  static final DataConverter dataConverter = DefaultDataConverter.STANDARD_INSTANCE;
  private Scope metricsScope;
  private TestStatsReporter reporter;

  @Before
  public void setUp() {
    reporter = new TestStatsReporter();
    metricsScope = new RootScopeBuilder().reporter(reporter).reportEvery(Duration.ofMillis(10));
  }

  @Test
  public void nexusTaskHandlerImplStartNoService() {
    WorkflowClient client = mock(WorkflowClient.class);
    NexusTaskHandlerImpl nexusTaskHandlerImpl =
        new NexusTaskHandlerImpl(
            client, NAMESPACE, TASK_QUEUE, dataConverter, new WorkerInterceptor[] {});
    // Verify if no service is registered, start should return false
    Assert.assertFalse(nexusTaskHandlerImpl.start());
  }

  @Test
  public void nexusTaskHandlerImplStart() {
    WorkflowClient client = mock(WorkflowClient.class);
    NexusTaskHandlerImpl nexusTaskHandlerImpl =
        new NexusTaskHandlerImpl(
            client, NAMESPACE, TASK_QUEUE, dataConverter, new WorkerInterceptor[] {});
    nexusTaskHandlerImpl.registerNexusServiceImplementations(
        new Object[] {new TestNexusServiceImpl()});
    // Verify if any services are registered, start should return true
    Assert.assertTrue(nexusTaskHandlerImpl.start());
  }

  @Test
  public void startSyncTask() throws TimeoutException {
    WorkflowClient client = mock(WorkflowClient.class);
    NexusTaskHandlerImpl nexusTaskHandlerImpl =
        new NexusTaskHandlerImpl(
            client, NAMESPACE, TASK_QUEUE, dataConverter, new WorkerInterceptor[] {});
    nexusTaskHandlerImpl.registerNexusServiceImplementations(
        new Object[] {new TestNexusServiceImpl()});
    nexusTaskHandlerImpl.start();

    Payload originalPayload = dataConverter.toPayload("world").get();
    PollNexusTaskQueueResponse.Builder task =
        PollNexusTaskQueueResponse.newBuilder()
            .setRequest(
                Request.newBuilder()
                    .setStartOperation(
                        StartOperationRequest.newBuilder()
                            .setOperation("operation")
                            .setService("TestNexusService1")
                            // Passing bytes that are not valid UTF-8 to make sure this does not
                            // error out
                            .setPayload(
                                Payload.newBuilder(originalPayload)
                                    .putMetadata(
                                        "ByteKey", ByteString.copyFrom("\\xc3\\x28".getBytes()))
                                    .build())
                            .build()));

    NexusTaskHandler.Result result =
        nexusTaskHandlerImpl.handle(new NexusTask(task, null, null), metricsScope);
    Assert.assertNull(result.getHandlerException());
    Assert.assertNotNull(result.getResponse());
    Assert.assertEquals(
        "Hello, world!",
        dataConverter.fromPayload(
            result.getResponse().getStartOperation().getSyncSuccess().getPayload(),
            String.class,
            String.class));
  }

  @Test
  public void startRequestIdReachesContextFreeHandler() throws TimeoutException {
    NexusTaskHandlerImpl handler =
        new NexusTaskHandlerImpl(
            mock(WorkflowClient.class),
            NAMESPACE,
            TASK_QUEUE,
            dataConverter,
            new WorkerInterceptor[] {});
    handler.registerNexusServiceImplementations(new Object[] {new RequestIdService()});
    handler.start();

    Assert.assertEquals("opaque/id-1", requestIdSeenByHandler(handler, "opaque/id-1"));
    Assert.assertEquals("opaque/id-2", requestIdSeenByHandler(handler, "opaque/id-2"));
    Assert.assertNull(requestIdSeenByHandler(handler, ""));
  }

  private String requestIdSeenByHandler(NexusTaskHandlerImpl handler, String requestId)
      throws TimeoutException {
    PollNexusTaskQueueResponse.Builder task =
        PollNexusTaskQueueResponse.newBuilder()
            .setRequest(
                Request.newBuilder()
                    .setStartOperation(
                        StartOperationRequest.newBuilder()
                            .setService("TestNexusService1")
                            .setOperation("operation")
                            .setRequestId(requestId)
                            .setPayload(dataConverter.toPayload("input").get())));
    NexusTaskHandler.Result result = handler.handle(new NexusTask(task, null, null), metricsScope);
    Assert.assertNull(result.getHandlerException());
    StartOperationResponse response = result.getResponse().getStartOperation();
    Assert.assertTrue("expected a successful start response", response.hasSyncSuccess());
    return dataConverter.fromPayload(
        response.getSyncSuccess().getPayload(), String.class, String.class);
  }

  @ServiceImpl(service = TestNexusServices.TestNexusService1.class)
  public static class RequestIdService {
    @TemporalOperation
    public TemporalOperationResult<String> operation(TemporalNexusClient client, String input) {
      return TemporalOperationResult.sync(Nexus.getOperationContext().getInfo().getRequestId());
    }
  }

  @Test
  public void nexusOperationContextExposesWorkerWorkflowClient() throws TimeoutException {
    WorkflowClient client = mock(WorkflowClient.class);
    ClientContextNexusService service = new ClientContextNexusService(client);
    NexusTaskHandlerImpl nexusTaskHandlerImpl =
        new NexusTaskHandlerImpl(
            client, NAMESPACE, TASK_QUEUE, dataConverter, new WorkerInterceptor[] {});
    nexusTaskHandlerImpl.registerNexusServiceImplementations(new Object[] {service});
    nexusTaskHandlerImpl.start();

    PollNexusTaskQueueResponse.Builder task =
        PollNexusTaskQueueResponse.newBuilder()
            .setRequest(
                Request.newBuilder()
                    .setStartOperation(
                        StartOperationRequest.newBuilder()
                            .setOperation("operation")
                            .setService("TestNexusService1")
                            .setPayload(dataConverter.toPayload("world").get())
                            .build()));

    NexusTaskHandler.Result result =
        nexusTaskHandlerImpl.handle(new NexusTask(task, null, null), metricsScope);
    Assert.assertNull(result.getHandlerException());
    Assert.assertTrue(service.usesWorkerWorkflowClient);
  }

  @Test
  public void syncTimeoutTask() {
    WorkflowClient client = mock(WorkflowClient.class);
    NexusTaskHandlerImpl nexusTaskHandlerImpl =
        new NexusTaskHandlerImpl(
            client, NAMESPACE, TASK_QUEUE, dataConverter, new WorkerInterceptor[] {});
    nexusTaskHandlerImpl.registerNexusServiceImplementations(
        new Object[] {new TestNexusServiceImpl2()});
    nexusTaskHandlerImpl.start();

    PollNexusTaskQueueResponse.Builder task =
        PollNexusTaskQueueResponse.newBuilder()
            .setRequest(
                Request.newBuilder()
                    .putHeader(Header.REQUEST_TIMEOUT, "100ms")
                    .setStartOperation(
                        StartOperationRequest.newBuilder()
                            .setOperation("operation")
                            .setService("TestNexusService2")
                            .setPayload(dataConverter.toPayload(1).get())
                            .build()));

    Assert.assertThrows(
        TimeoutException.class,
        () -> nexusTaskHandlerImpl.handle(new NexusTask(task, null, null), metricsScope));
  }

  @Test
  public void requestTimeoutReachesContextFreeHandlerCancellationToken() {
    ContextFreeCancellationService service = new ContextFreeCancellationService();
    NexusTaskHandlerImpl handler =
        new NexusTaskHandlerImpl(
            mock(WorkflowClient.class),
            NAMESPACE,
            TASK_QUEUE,
            dataConverter,
            new WorkerInterceptor[] {});
    handler.registerNexusServiceImplementations(new Object[] {service});
    handler.start();
    PollNexusTaskQueueResponse.Builder task =
        PollNexusTaskQueueResponse.newBuilder()
            .setRequest(
                Request.newBuilder()
                    .putHeader(Header.REQUEST_TIMEOUT, "100ms")
                    .setStartOperation(
                        StartOperationRequest.newBuilder()
                            .setService("TestNexusService1")
                            .setOperation("operation")
                            .setPayload(dataConverter.toPayload("input").get())));

    Assert.assertThrows(
        TimeoutException.class,
        () -> handler.handle(new NexusTask(task, null, null), metricsScope));
    Assert.assertFalse(CurrentNexusOperationContext.isNexusContext());
    Assert.assertNotNull("handler should observe the request timeout", service.cancellation);
    Assert.assertEquals("timeout", service.cancellation.getMessage());
  }

  @Test
  public void followUpTaskOnSameThreadAfterTimeout() throws TimeoutException {
    NexusTaskHandlerImpl handler =
        new NexusTaskHandlerImpl(
            mock(WorkflowClient.class),
            NAMESPACE,
            TASK_QUEUE,
            dataConverter,
            new WorkerInterceptor[] {});
    handler.registerNexusServiceImplementations(
        new Object[] {new TestNexusServiceImpl2(), new RequestIdService()});
    handler.start();
    PollNexusTaskQueueResponse.Builder task =
        PollNexusTaskQueueResponse.newBuilder()
            .setRequest(
                Request.newBuilder()
                    .putHeader(Header.REQUEST_TIMEOUT, "100ms")
                    .setStartOperation(
                        StartOperationRequest.newBuilder()
                            .setService("TestNexusService2")
                            .setOperation("operation")
                            .setPayload(dataConverter.toPayload(1).get())));

    Assert.assertThrows(
        TimeoutException.class,
        () -> handler.handle(new NexusTask(task, null, null), metricsScope));
    Assert.assertEquals("follow-up-id", requestIdSeenByHandler(handler, "follow-up-id"));
    Assert.assertFalse(CurrentNexusOperationContext.isNexusContext());
  }

  @Test
  public void startTaskWithUndeserializableInput() throws TimeoutException {
    WorkflowClient client = mock(WorkflowClient.class);
    NexusTaskHandlerImpl nexusTaskHandlerImpl =
        new NexusTaskHandlerImpl(
            client, NAMESPACE, TASK_QUEUE, dataConverter, new WorkerInterceptor[] {});
    nexusTaskHandlerImpl.registerNexusServiceImplementations(
        new Object[] {new TestNexusServiceImpl2Echo()});
    nexusTaskHandlerImpl.start();

    PollNexusTaskQueueResponse.Builder task =
        PollNexusTaskQueueResponse.newBuilder()
            .setRequest(
                Request.newBuilder()
                    .setStartOperation(
                        StartOperationRequest.newBuilder()
                            .setOperation("operation")
                            .setService("TestNexusService2")
                            // The operation takes an Integer, so this input never deserializes
                            .setPayload(dataConverter.toPayload("not an integer").get())
                            .build()));

    NexusTaskHandler.Result result =
        nexusTaskHandlerImpl.handle(new NexusTask(task, null, null), metricsScope);
    HandlerException e = result.getHandlerException();
    Assert.assertNotNull(e);
    Assert.assertEquals(HandlerException.ErrorType.BAD_REQUEST, e.getErrorType());
    Assert.assertFalse(e.isRetryable());
  }

  @Test
  public void startAsyncSyncOperation() throws TimeoutException {
    WorkflowClient client = mock(WorkflowClient.class);
    NexusTaskHandlerImpl nexusTaskHandlerImpl =
        new NexusTaskHandlerImpl(
            client, NAMESPACE, TASK_QUEUE, dataConverter, new WorkerInterceptor[] {});
    nexusTaskHandlerImpl.registerNexusServiceImplementations(
        new Object[] {new TestNexusServiceImplAsync()});
    nexusTaskHandlerImpl.start();

    PollNexusTaskQueueResponse.Builder task =
        PollNexusTaskQueueResponse.newBuilder()
            .setRequest(
                Request.newBuilder()
                    .setStartOperation(
                        StartOperationRequest.newBuilder()
                            .setOperation("operation")
                            .setService("TestNexusService1")
                            .setPayload(dataConverter.toPayload("test id").get())
                            .build()));

    NexusTaskHandler.Result result =
        nexusTaskHandlerImpl.handle(new NexusTask(task, null, null), metricsScope);
    Assert.assertNull(result.getHandlerException());
    Assert.assertNotNull(result.getResponse());
    Assert.assertEquals(
        "test id", result.getResponse().getStartOperation().getAsyncSuccess().getOperationToken());
  }

  /**
   * Verify that signal response links stashed on the {@link InternalNexusOperationContext} during a
   * handler invocation are merged into the resulting {@code StartOperationResponse.Async} via
   * {@link io.temporal.internal.common.LinkConverter}. No server required.
   */
  @Test
  public void asyncResponseIncludesSignalResponseLinks() throws TimeoutException {
    WorkflowClient client = mock(WorkflowClient.class);
    NexusTaskHandlerImpl nexusTaskHandlerImpl =
        new NexusTaskHandlerImpl(
            client, NAMESPACE, TASK_QUEUE, dataConverter, new WorkerInterceptor[] {});
    nexusTaskHandlerImpl.registerNexusServiceImplementations(
        new Object[] {new ResponseLinkStashingAsyncServiceImpl()});
    nexusTaskHandlerImpl.start();

    PollNexusTaskQueueResponse.Builder task =
        PollNexusTaskQueueResponse.newBuilder()
            .setRequest(
                Request.newBuilder()
                    .setStartOperation(
                        StartOperationRequest.newBuilder()
                            .setOperation("operation")
                            .setService("TestNexusService1")
                            .setPayload(dataConverter.toPayload("op-token").get())
                            .build()));

    NexusTaskHandler.Result result =
        nexusTaskHandlerImpl.handle(new NexusTask(task, null, null), metricsScope);

    Assert.assertNull(result.getHandlerException());
    StartOperationResponse.Async async = result.getResponse().getStartOperation().getAsyncSuccess();
    Assert.assertEquals("op-token", async.getOperationToken());
    Assert.assertEquals(
        "expected one signal response link on the async response", 1, async.getLinksCount());
    // The response link was stashed as a WorkflowEvent for callee workflowId "callee-wf"; the
    // response should contain a temporal:// URL referencing that workflow.
    Assert.assertTrue(
        "expected response link URL to reference the callee workflow, got: "
            + async.getLinks(0).getUrl(),
        async.getLinks(0).getUrl().contains("callee-wf"));
  }

  /**
   * Same as {@link #asyncResponseIncludesSignalResponseLinks} but the handler returns sync. Guards
   * against the sync and async builders drifting (both must call {@code
   * addAllLinks(responseLinks)}).
   */
  @Test
  public void syncResponseIncludesSignalResponseLinks() throws TimeoutException {
    WorkflowClient client = mock(WorkflowClient.class);
    NexusTaskHandlerImpl nexusTaskHandlerImpl =
        new NexusTaskHandlerImpl(
            client, NAMESPACE, TASK_QUEUE, dataConverter, new WorkerInterceptor[] {});
    nexusTaskHandlerImpl.registerNexusServiceImplementations(
        new Object[] {new ResponseLinkStashingSyncServiceImpl()});
    nexusTaskHandlerImpl.start();

    PollNexusTaskQueueResponse.Builder task =
        PollNexusTaskQueueResponse.newBuilder()
            .setRequest(
                Request.newBuilder()
                    .setStartOperation(
                        StartOperationRequest.newBuilder()
                            .setOperation("operation")
                            .setService("TestNexusService1")
                            .setPayload(dataConverter.toPayload("input").get())
                            .build()));

    NexusTaskHandler.Result result =
        nexusTaskHandlerImpl.handle(new NexusTask(task, null, null), metricsScope);

    Assert.assertNull(result.getHandlerException());
    StartOperationResponse.Sync sync = result.getResponse().getStartOperation().getSyncSuccess();
    Assert.assertEquals(
        "expected one signal response link on the sync response", 1, sync.getLinksCount());
    Assert.assertTrue(
        "expected response link URL to reference the callee workflow, got: "
            + sync.getLinks(0).getUrl(),
        sync.getLinks(0).getUrl().contains("callee-wf"));
  }

  /**
   * Failure path: a handler that stashes a response link (as a successful signal RPC would) and
   * then throws afterwards must NOT leak the captured response link onto the failure response.
   * Response links are only drained on the success branch of {@link
   * NexusTaskHandlerImpl#handleStartOperation}; the failure branch builds a {@code
   * StartOperationResponse.failure} that carries no links.
   */
  @Test
  public void failureResponseDropsCapturedResponseLinks() throws TimeoutException {
    WorkflowClient client = mock(WorkflowClient.class);
    NexusTaskHandlerImpl nexusTaskHandlerImpl =
        new NexusTaskHandlerImpl(
            client, NAMESPACE, TASK_QUEUE, dataConverter, new WorkerInterceptor[] {});
    nexusTaskHandlerImpl.registerNexusServiceImplementations(
        new Object[] {new ResponseLinkStashingThenThrowingServiceImpl()});
    nexusTaskHandlerImpl.start();

    PollNexusTaskQueueResponse.Builder task =
        PollNexusTaskQueueResponse.newBuilder()
            .setRequest(
                Request.newBuilder()
                    .setStartOperation(
                        StartOperationRequest.newBuilder()
                            .setOperation("operation")
                            .setService("TestNexusService1")
                            .setPayload(dataConverter.toPayload("input").get())
                            .build()));

    NexusTaskHandler.Result result =
        nexusTaskHandlerImpl.handle(new NexusTask(task, null, null), metricsScope);

    Assert.assertNull(result.getHandlerException());
    StartOperationResponse response = result.getResponse().getStartOperation();
    Assert.assertEquals(
        "expected the failure response variant",
        StartOperationResponse.VariantCase.FAILURE,
        response.getVariantCase());
    // The handler captured a response link before throwing; the failure response must not carry it
    // (and has no links field at all).
    Assert.assertFalse(
        "failure response variant should not expose any success-path links",
        response.hasSyncSuccess() || response.hasAsyncSuccess());
  }

  @ServiceImpl(service = TestNexusServices.TestNexusService1.class)
  public static class ContextFreeCancellationService {
    private CancellationException cancellation;

    @TemporalOperation
    public TemporalOperationResult<String> operation(TemporalNexusClient client, String input) {
      CancellationToken<CancellationException> token =
          Nexus.getOperationContext().getInfo().getCancellationToken();
      CountDownLatch cancelled = new CountDownLatch(1);
      try (CancellationToken.Registration ignored = token.onCancel(cancelled::countDown)) {
        if (!cancelled.await(5, TimeUnit.SECONDS)) {
          throw new IllegalStateException("Handler did not observe invocation cancellation");
        }
        try {
          token.throwIfCancellationRequested();
        } catch (CancellationException e) {
          cancellation = e;
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw Nexus.wrap(e);
      }
      return TemporalOperationResult.sync(input);
    }
  }

  /**
   * Handler that simulates what a real Nexus operation would do after issuing a signal: stash a
   * response link on the operation context, then return an async result. Lets us exercise the
   * async-response link merge in {@link NexusTaskHandlerImpl} without standing up a real signal
   * RPC.
   */
  @ServiceImpl(service = TestNexusServices.TestNexusService1.class)
  public class ResponseLinkStashingAsyncServiceImpl {
    @OperationImpl
    public OperationHandler<String, String> operation() {
      return new OperationHandler<String, String>() {
        @Override
        public OperationStartResult<String> start(
            OperationContext ctx, OperationStartDetails details, @Nullable String token) {
          Link responseLink =
              Link.newBuilder()
                  .setWorkflowEvent(
                      Link.WorkflowEvent.newBuilder()
                          .setNamespace(NAMESPACE)
                          .setWorkflowId("callee-wf")
                          .setRunId("callee-run-id")
                          .setEventRef(
                              Link.WorkflowEvent.EventReference.newBuilder()
                                  .setEventType(EventType.EVENT_TYPE_WORKFLOW_EXECUTION_SIGNALED)))
                  .build();
          CurrentNexusOperationContext.get().addResponseLink(responseLink);
          return OperationStartResult.async(token);
        }

        @Override
        public void cancel(OperationContext ctx, OperationCancelDetails details) {}
      };
    }
  }

  /** Sync mirror of {@link ResponseLinkStashingAsyncServiceImpl}. */
  @ServiceImpl(service = TestNexusServices.TestNexusService1.class)
  public class ResponseLinkStashingSyncServiceImpl {
    @OperationImpl
    public OperationHandler<String, String> operation() {
      return OperationHandler.sync(
          (ctx, details, input) -> {
            Link responseLink =
                Link.newBuilder()
                    .setWorkflowEvent(
                        Link.WorkflowEvent.newBuilder()
                            .setNamespace(NAMESPACE)
                            .setWorkflowId("callee-wf")
                            .setRunId("callee-run-id")
                            .setEventRef(
                                Link.WorkflowEvent.EventReference.newBuilder()
                                    .setEventType(
                                        EventType.EVENT_TYPE_WORKFLOW_EXECUTION_SIGNALED)))
                    .build();
            CurrentNexusOperationContext.get().addResponseLink(responseLink);
            return "result";
          });
    }
  }

  /**
   * Stashes a response link on the operation context (as a successful signal RPC would) and then
   * throws an {@link OperationException}, exercising the failure branch of {@link
   * NexusTaskHandlerImpl#handleStartOperation}.
   */
  @ServiceImpl(service = TestNexusServices.TestNexusService1.class)
  public class ResponseLinkStashingThenThrowingServiceImpl {
    @OperationImpl
    public OperationHandler<String, String> operation() {
      return OperationHandler.sync(
          (ctx, details, input) -> {
            Link responseLink =
                Link.newBuilder()
                    .setWorkflowEvent(
                        Link.WorkflowEvent.newBuilder()
                            .setNamespace(NAMESPACE)
                            .setWorkflowId("callee-wf")
                            .setRunId("callee-run-id")
                            .setEventRef(
                                Link.WorkflowEvent.EventReference.newBuilder()
                                    .setEventType(
                                        EventType.EVENT_TYPE_WORKFLOW_EXECUTION_SIGNALED)))
                    .build();
            CurrentNexusOperationContext.get().addResponseLink(responseLink);
            throw OperationException.failed("boom after capturing a response link");
          });
    }
  }

  @ServiceImpl(service = TestNexusServices.TestNexusService1.class)
  public class TestNexusServiceImpl {
    @OperationImpl
    public OperationHandler<String, String> operation() {
      // Implemented inline
      return OperationHandler.sync((ctx, details, name) -> "Hello, " + name + "!");
    }
  }

  @ServiceImpl(service = TestNexusServices.TestNexusService1.class)
  public class ClientContextNexusService {
    private final WorkflowClient expectedClient;
    private boolean usesWorkerWorkflowClient;

    ClientContextNexusService(WorkflowClient expectedClient) {
      this.expectedClient = expectedClient;
    }

    @OperationImpl
    public OperationHandler<String, String> operation() {
      return OperationHandler.sync(
          (ctx, details, name) -> {
            usesWorkerWorkflowClient =
                io.temporal.nexus.Nexus.getOperationContext().getWorkflowClient() == expectedClient;
            return name;
          });
    }
  }

  @ServiceImpl(service = TestNexusServices.TestNexusService2.class)
  public class TestNexusServiceImpl2 {
    @OperationImpl
    public OperationHandler<Integer, Integer> operation() {
      // Implemented inline
      return OperationHandler.sync(
          (ctx, details, i) -> {
            while (!ctx.isMethodCancelled()) {
              try {
                Thread.sleep(1000 * i);
              } catch (InterruptedException e) {
                throw new RuntimeException(e);
              }
            }
            return i;
          });
    }
  }

  @ServiceImpl(service = TestNexusServices.TestNexusService2.class)
  public class TestNexusServiceImpl2Echo {
    @OperationImpl
    public OperationHandler<Integer, Integer> operation() {
      return OperationHandler.sync((ctx, details, i) -> i);
    }
  }

  @ServiceImpl(service = TestNexusServices.TestNexusService1.class)
  public class TestNexusServiceImplAsync {
    @OperationImpl
    public OperationHandler<String, String> operation() {
      // Implemented via handler
      return new AsyncHandle();
    }

    // Naive example showing async operations tracked in-memory
    private class AsyncHandle implements OperationHandler<String, String> {

      @Override
      public OperationStartResult<String> start(
          OperationContext context, OperationStartDetails details, @Nullable String id) {
        return OperationStartResult.async(id);
      }

      @Override
      public void cancel(OperationContext context, OperationCancelDetails details) {
        throw new UnsupportedOperationException("Not implemented");
      }
    }
  }
}
