package io.temporal.workflow.nexus;

import static org.junit.Assume.assumeTrue;

import com.google.common.base.Throwables;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.MethodDescriptor;
import io.nexusrpc.Operation;
import io.nexusrpc.Service;
import io.nexusrpc.handler.HandlerException;
import io.nexusrpc.handler.OperationHandler;
import io.nexusrpc.handler.OperationImpl;
import io.nexusrpc.handler.ServiceImpl;
import io.temporal.api.common.v1.Link;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.enums.v1.WorkflowIdConflictPolicy;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.workflowservice.v1.ExecuteMultiOperationRequest;
import io.temporal.api.workflowservice.v1.StartWorkflowExecutionRequest;
import io.temporal.api.workflowservice.v1.WorkflowServiceGrpc;
import io.temporal.client.UpdateOptions;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.client.WorkflowUpdateStage;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.NexusOperationFailure;
import io.temporal.internal.common.InternalUtils;
import io.temporal.internal.nexus.OperationToken;
import io.temporal.internal.nexus.OperationTokenUtil;
import io.temporal.nexus.TemporalOperationHandler;
import io.temporal.nexus.TemporalOperationResult;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.testing.CloudTestExclusion.RequiresCloudProvisioning;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.NexusOperationHandle;
import io.temporal.workflow.NexusOperationOptions;
import io.temporal.workflow.NexusServiceOptions;
import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.UpdateMethod;
import io.temporal.workflow.UpdateValidatorMethod;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.junit.After;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@CloudTestExclusionNote("Cloud CI does not provision the Nexus endpoint required by this test.")
@Category(RequiresCloudProvisioning.class)
public class UpdateWithStartWorkflowOperationTest extends BaseNexusTest {

  private static final int INVALID_AMOUNT = 3;
  private static final AtomicBoolean lostResponse = new AtomicBoolean();
  private static final MultiOpInterceptor multiOps = new MultiOpInterceptor();
  private final List<String> counterIds = new ArrayList<>();

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowServiceStubsOptions(
              WorkflowServiceStubsOptions.newBuilder()
                  .setGrpcClientInterceptors(Collections.singletonList(multiOps))
                  .build())
          .setWorkflowTypes(CallerWorkflowImpl.class, CounterWorkflowImpl.class)
          .setNexusServiceImplementation(new CounterNexusServiceImpl())
          .setUseTimeskipping(false)
          .build();

  @Override
  protected SDKTestWorkflowRule getTestWorkflowRule() {
    return testWorkflowRule;
  }

  @After
  public void stopCounters() {
    for (String counterId : counterIds) {
      stopCounter(counterId);
    }
  }

  @Test
  public void startsMissingWorkflow() throws InterruptedException {
    assumeTrue("requires update completion callbacks", SDKTestWorkflowRule.useExternalService);
    String counterId = newCounterId();
    String updateId = "uws-" + UUID.randomUUID();
    AddInput input = new AddInput(counterId, 5);
    input.updateId = updateId;
    input.waitForRelease = true;
    input.expectedResponse = ExpectedResponse.ASYNC;

    CallerRun caller = startCaller(input);
    releaseAfterStart(counterId, caller);
    Assert.assertEquals(5, caller.result());

    HistoryEvent scheduled =
        event(caller.workflowId, EventType.EVENT_TYPE_NEXUS_OPERATION_SCHEDULED);
    String callerRequestId = scheduled.getNexusOperationScheduledEventAttributes().getRequestId();
    // The start gets a stable request ID derived from the operation's, so a retried Nexus task
    // is deduplicated without sharing the update's request ID.
    List<ExecuteMultiOperationRequest> requests = multiOps.requestsFor(counterId);
    Assert.assertFalse("handler sent no ExecuteMultiOperation request", requests.isEmpty());
    StartWorkflowExecutionRequest start = requests.get(0).getOperations(0).getStartWorkflow();
    Assert.assertEquals(InternalUtils.nameUuidV5(callerRequestId + ":start"), start.getRequestId());
    Assert.assertEquals(
        callerRequestId,
        requests.get(0).getOperations(1).getUpdateWorkflow().getRequest().getRequestId());
    // The task queue defaults to the handler's.
    Assert.assertEquals(testWorkflowRule.getTaskQueue(), start.getTaskQueue().getName());

    // The start and update events link back to the caller's scheduled event.
    Link.WorkflowEvent backward =
        Link.WorkflowEvent.newBuilder()
            .setNamespace(testWorkflowRule.getTestEnvironment().getNamespace())
            .setWorkflowId(caller.workflowId)
            .setRunId(caller.runId)
            .setEventRef(
                Link.WorkflowEvent.EventReference.newBuilder()
                    .setEventId(scheduled.getEventId())
                    .setEventType(EventType.EVENT_TYPE_NEXUS_OPERATION_SCHEDULED))
            .build();
    Assert.assertTrue(
        hasLink(event(counterId, EventType.EVENT_TYPE_WORKFLOW_EXECUTION_STARTED), backward));
    Assert.assertTrue(
        hasLink(
            event(counterId, EventType.EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_ACCEPTED), backward));

    // The caller's started event links forward to the update's accepted event.
    String counterRunId =
        event(counterId, EventType.EVENT_TYPE_WORKFLOW_EXECUTION_STARTED)
            .getWorkflowExecutionStartedEventAttributes()
            .getOriginalExecutionRunId();
    HistoryEvent opStarted = event(caller.workflowId, EventType.EVENT_TYPE_NEXUS_OPERATION_STARTED);
    Link.WorkflowEvent forward =
        Link.WorkflowEvent.newBuilder()
            .setNamespace(testWorkflowRule.getTestEnvironment().getNamespace())
            .setWorkflowId(counterId)
            .setRunId(counterRunId)
            .setRequestIdRef(
                Link.WorkflowEvent.RequestIdReference.newBuilder()
                    .setRequestId(callerRequestId)
                    .setEventType(EventType.EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_ACCEPTED))
            .build();
    Assert.assertTrue(hasLink(opStarted, forward));

    // The async token names the run the server started.
    OperationToken token =
        OperationTokenUtil.loadWorkflowUpdateOperationToken(
            opStarted.getNexusOperationStartedEventAttributes().getOperationToken());
    Assert.assertEquals(counterId, token.getWorkflowId());
    Assert.assertEquals(counterRunId, token.getRunId());
    Assert.assertEquals(updateId, token.getUpdateId());
  }

  @Test
  public void immediateThenRepeatedUpdate() {
    String counterId = newCounterId();
    AddInput input = new AddInput(counterId, 5);
    input.updateId = "uws-" + UUID.randomUUID();
    Assert.assertEquals(5, startCaller(input).result());

    // The same update ID is deduplicated and returns the completed result synchronously.
    input.expectedResponse = ExpectedResponse.SYNC;
    Assert.assertEquals(5, startCaller(input).result());
  }

  @Test
  public void rejectedUpdateFailsOperation() {
    String counterId = newCounterId();
    AddInput input = new AddInput(counterId, INVALID_AMOUNT);
    input.updateId = "uws-" + UUID.randomUUID();
    CallerRun caller = startCaller(input);
    WorkflowFailedException e = Assert.assertThrows(WorkflowFailedException.class, caller::result);
    Assert.assertTrue(e.getCause() instanceof NexusOperationFailure);
    ApplicationFailure root = (ApplicationFailure) Throwables.getRootCause(e);
    Assert.assertEquals("invalid increment", root.getOriginalMessage());
    Assert.assertEquals(IllegalArgumentException.class.getName(), root.getType());
    // The rejection fails the operation synchronously, so it never started.
    Assert.assertTrue(
        testWorkflowRule
            .getHistoryEvents(caller.workflowId, EventType.EVENT_TYPE_NEXUS_OPERATION_STARTED)
            .isEmpty());
  }

  @Test
  public void usesExistingWorkflow() {
    String counterId = newCounterId();
    CounterWorkflow existing =
        testWorkflowRule
            .getWorkflowClient()
            .newWorkflowStub(
                CounterWorkflow.class,
                WorkflowOptions.newBuilder()
                    .setWorkflowId(counterId)
                    .setTaskQueue(testWorkflowRule.getTaskQueue())
                    .build());
    String existingRunId = WorkflowClient.start(existing::execute).getRunId();
    AddInput input = new AddInput(counterId, 5);
    input.updateId = "uws-" + UUID.randomUUID();
    Assert.assertEquals(5, startCaller(input).result());
    // USE_EXISTING applied the update to the running workflow instead of starting a new run.
    List<HistoryEvent> accepted =
        testWorkflowRule.getExecutionHistory(counterId, existingRunId).getEvents().stream()
            .filter(
                ev -> ev.getEventType() == EventType.EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_ACCEPTED)
            .collect(Collectors.toList());
    Assert.assertEquals(1, accepted.size());
  }

  @Test
  public void retryAfterLostResponse() throws InterruptedException {
    assumeTrue("requires update completion callbacks", SDKTestWorkflowRule.useExternalService);
    lostResponse.set(false);
    String counterId = newCounterId();
    // The update ID is left empty so it defaults to the request ID, which is stable across
    // retries. The update waits for a signal so it is still pending when the retried task runs.
    AddInput input = new AddInput(counterId, 5);
    input.waitForRelease = true;
    input.loseFirstResponse = true;
    CallerRun caller = startCaller(input);
    releaseAfterStart(counterId, caller);
    Assert.assertEquals(5, caller.result());
    Assert.assertTrue(
        "the Nexus task was not retried", multiOps.requestsFor(counterId).size() >= 2);
    Assert.assertEquals(
        1,
        testWorkflowRule
            .getHistoryEvents(counterId, EventType.EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_ACCEPTED)
            .size());
  }

  @Test
  public void voidUpdate() {
    String counterId = newCounterId();
    AddInput input = new AddInput(counterId, 5);
    input.updateId = "uws-" + UUID.randomUUID();
    input.voidUpdate = true;
    // The caller returns -1 once the void operation completes.
    Assert.assertEquals(-1, startCaller(input).result());
    CounterWorkflow counter =
        testWorkflowRule.getWorkflowClient().newWorkflowStub(CounterWorkflow.class, counterId);
    Assert.assertEquals(5, counter.count());
  }

  // ---------- helpers ----------

  private static final class CallerRun {
    final String workflowId;
    final String runId;
    final CallerWorkflow stub;

    CallerRun(String workflowId, String runId, CallerWorkflow stub) {
      this.workflowId = workflowId;
      this.runId = runId;
      this.stub = stub;
    }

    int result() {
      return WorkflowStub.fromTyped(stub).getResult(Integer.class);
    }
  }

  private String newCounterId() {
    String counterId = "counter-" + UUID.randomUUID();
    counterIds.add(counterId);
    return counterId;
  }

  private CallerRun startCaller(AddInput input) {
    String id = "uws-caller-" + UUID.randomUUID();
    CallerWorkflow stub =
        testWorkflowRule
            .getWorkflowClient()
            .newWorkflowStub(
                CallerWorkflow.class,
                WorkflowOptions.newBuilder()
                    .setWorkflowId(id)
                    .setTaskQueue(testWorkflowRule.getTaskQueue())
                    .setWorkflowTaskTimeout(Duration.ofSeconds(1))
                    .setWorkflowExecutionTimeout(Duration.ofSeconds(60))
                    .build());
    String runId = WorkflowClient.start(stub::execute, input).getRunId();
    return new CallerRun(id, runId, stub);
  }

  /** Releases the pending update once the caller's operation has started. */
  private void releaseAfterStart(String counterId, CallerRun caller) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (testWorkflowRule
        .getHistoryEvents(caller.workflowId, EventType.EVENT_TYPE_NEXUS_OPERATION_STARTED)
        .isEmpty()) {
      Assert.assertTrue("operation never started", System.currentTimeMillis() < deadline);
      Thread.sleep(100);
    }
    testWorkflowRule
        .getWorkflowClient()
        .newWorkflowStub(CounterWorkflow.class, counterId)
        .release();
  }

  private void stopCounter(String workflowId) {
    CounterWorkflow counter =
        testWorkflowRule.getWorkflowClient().newWorkflowStub(CounterWorkflow.class, workflowId);
    counter.done();
    WorkflowStub.fromTyped(counter).getResult(Void.class);
  }

  private HistoryEvent event(String workflowId, EventType type) {
    return testWorkflowRule.getHistoryEvent(workflowId, type);
  }

  private static boolean hasLink(HistoryEvent event, Link.WorkflowEvent expected) {
    return event.getLinksList().stream()
        .anyMatch(l -> l.hasWorkflowEvent() && l.getWorkflowEvent().equals(expected));
  }

  /** Records every ExecuteMultiOperation request by start workflow ID. */
  private static final class MultiOpInterceptor implements ClientInterceptor {
    private final Map<String, List<ExecuteMultiOperationRequest>> requests =
        new ConcurrentHashMap<>();

    List<ExecuteMultiOperationRequest> requestsFor(String workflowId) {
      List<ExecuteMultiOperationRequest> list = requests.get(workflowId);
      if (list == null) {
        return Collections.emptyList();
      }
      synchronized (list) {
        return new ArrayList<>(list);
      }
    }

    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
        MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
      ClientCall<ReqT, RespT> call = next.newCall(method, callOptions);
      if (method != WorkflowServiceGrpc.getExecuteMultiOperationMethod()) {
        return call;
      }
      return new ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(call) {
        @Override
        public void sendMessage(ReqT message) {
          ExecuteMultiOperationRequest r = (ExecuteMultiOperationRequest) message;
          List<ExecuteMultiOperationRequest> list =
              requests.computeIfAbsent(
                  r.getOperations(0).getStartWorkflow().getWorkflowId(),
                  k -> Collections.synchronizedList(new ArrayList<>()));
          list.add(r);
          super.sendMessage(message);
        }
      };
    }
  }

  // ---------- workflows ----------

  public enum ExpectedResponse {
    ANY,
    SYNC,
    ASYNC
  }

  public static final class AddInput {
    public String workflowId;
    public int amount;
    public String updateId;
    public ExpectedResponse expectedResponse = ExpectedResponse.ANY;
    public boolean waitForRelease;
    public boolean loseFirstResponse;
    public boolean voidUpdate;

    public AddInput() {}

    AddInput(String workflowId, int amount) {
      this.workflowId = workflowId;
      this.amount = amount;
    }
  }

  @WorkflowInterface
  public interface CallerWorkflow {
    @WorkflowMethod
    int execute(AddInput input);
  }

  public static class CallerWorkflowImpl implements CallerWorkflow {
    @Override
    public int execute(AddInput input) {
      CounterNexusService service =
          Workflow.newNexusServiceStub(
              CounterNexusService.class,
              NexusServiceOptions.newBuilder()
                  .setEndpoint(getEndpointName())
                  .setOperationOptions(
                      NexusOperationOptions.newBuilder()
                          .setScheduleToCloseTimeout(Duration.ofSeconds(30))
                          .build())
                  .build());
      if (input.voidUpdate) {
        service.addVoid(input);
        return -1;
      }
      NexusOperationHandle<Integer> handle = Workflow.startNexusOperation(service::add, input);
      boolean async = handle.getExecution().get().getOperationToken().isPresent();
      if (input.expectedResponse == ExpectedResponse.SYNC && async) {
        throw ApplicationFailure.newFailure(
            "unexpected operation token on a sync operation", "UnexpectedResponse");
      }
      if (input.expectedResponse == ExpectedResponse.ASYNC && !async) {
        throw ApplicationFailure.newFailure(
            "expected a non-empty async operation token", "UnexpectedResponse");
      }
      return handle.getResult().get();
    }
  }

  @WorkflowInterface
  public interface CounterWorkflow {
    @WorkflowMethod
    void execute();

    @UpdateMethod
    int add(AddInput input);

    @UpdateValidatorMethod(updateName = "add")
    void validateAdd(AddInput input);

    @UpdateMethod
    void addVoid(AddInput input);

    @QueryMethod
    int count();

    @SignalMethod
    void release();

    @SignalMethod
    void done();
  }

  public static class CounterWorkflowImpl implements CounterWorkflow {
    private int count;
    private boolean released;
    private boolean done;

    @Override
    public void execute() {
      Workflow.await(() -> done);
    }

    @Override
    public int add(AddInput input) {
      if (input.waitForRelease) {
        Workflow.await(() -> released);
      }
      count += input.amount;
      return count;
    }

    @Override
    public void addVoid(AddInput input) {
      count += input.amount;
    }

    @Override
    public int count() {
      return count;
    }

    @Override
    public void validateAdd(AddInput input) {
      if (input.amount == INVALID_AMOUNT) {
        throw new IllegalArgumentException("invalid increment");
      }
    }

    @Override
    public void release() {
      released = true;
    }

    @Override
    public void done() {
      done = true;
    }
  }

  // ---------- Nexus service ----------

  @Service
  public interface CounterNexusService {
    @Operation
    int add(AddInput input);

    @Operation
    void addVoid(AddInput input);
  }

  @ServiceImpl(service = CounterNexusService.class)
  public static class CounterNexusServiceImpl {
    @OperationImpl
    public OperationHandler<AddInput, Integer> add() {
      return TemporalOperationHandler.create(
          (client, input) -> {
            // The task queue is omitted to exercise defaulting to the handler's task queue.
            WorkflowOptions options =
                WorkflowOptions.newBuilder()
                    .setWorkflowId(input.workflowId)
                    .setWorkflowIdConflictPolicy(
                        WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING)
                    .build();
            UpdateOptions<Integer> updateOptions =
                UpdateOptions.newBuilder(Integer.class)
                    .setUpdateName("add")
                    .setUpdateId(input.updateId)
                    .setWaitForStage(WorkflowUpdateStage.ACCEPTED)
                    .build();
            TemporalOperationResult<Integer> result =
                client.startWorkflowUpdateWithStart(
                    CounterWorkflow.class,
                    CounterWorkflow::execute,
                    options,
                    wf -> wf.add(input),
                    updateOptions);
            if (input.loseFirstResponse && lostResponse.compareAndSet(false, true)) {
              // The update-with-start went through, but the response never reaches the caller.
              throw new HandlerException(
                  HandlerException.ErrorType.INTERNAL,
                  new RuntimeException("simulated lost response"));
            }
            return result;
          });
    }

    @OperationImpl
    public OperationHandler<AddInput, Void> addVoid() {
      return TemporalOperationHandler.create(
          (client, input) ->
              client.startWorkflowUpdateWithStart(
                  CounterWorkflow.class,
                  CounterWorkflow::execute,
                  WorkflowOptions.newBuilder()
                      .setWorkflowId(input.workflowId)
                      .setWorkflowIdConflictPolicy(
                          WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING)
                      .build(),
                  wf -> wf.addVoid(input),
                  UpdateOptions.newBuilder(Void.class)
                      .setUpdateName("addVoid")
                      .setUpdateId(input.updateId)
                      .setWaitForStage(WorkflowUpdateStage.ACCEPTED)
                      .build()));
    }
  }
}
