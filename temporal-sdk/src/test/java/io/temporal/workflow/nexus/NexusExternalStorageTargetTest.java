package io.temporal.workflow.nexus;

import io.nexusrpc.Operation;
import io.nexusrpc.Service;
import io.nexusrpc.handler.OperationHandler;
import io.nexusrpc.handler.OperationImpl;
import io.nexusrpc.handler.ServiceImpl;
import io.temporal.activity.Activity;
import io.temporal.activity.ActivityExecutionContext;
import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import io.temporal.api.common.v1.Payload;
import io.temporal.client.StartActivityOptions;
import io.temporal.client.UpdateOptions;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.client.WorkflowUpdateStage;
import io.temporal.nexus.Nexus;
import io.temporal.nexus.TemporalOperationHandler;
import io.temporal.nexus.WorkflowRunOperation;
import io.temporal.payload.context.NexusSerializationContext;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.payload.storage.StorageDriver;
import io.temporal.payload.storage.StorageDriverActivityInfo;
import io.temporal.payload.storage.StorageDriverClaim;
import io.temporal.payload.storage.StorageDriverNexusInfo;
import io.temporal.payload.storage.StorageDriverRetrieveContext;
import io.temporal.payload.storage.StorageDriverStoreContext;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import io.temporal.payload.storage.StorageDriverWorkflowInfo;
import io.temporal.testing.CloudTestExclusion.RequiresCloudProvisioning;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.NexusOperationOptions;
import io.temporal.workflow.NexusServiceOptions;
import io.temporal.workflow.UpdateMethod;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/**
 * End-to-end coverage of the storage targets of a Nexus operation's payloads: those a workflow
 * sends to the operation, those its handler returns, and those that executions the handler starts
 * return to the caller. Payloads have distinct data, so the targets a payload's data was stored
 * with are that payload's.
 */
@CloudTestExclusionNote("Requires a server with Nexus serialization context propagation.")
@Category(RequiresCloudProvisioning.class)
public class NexusExternalStorageTargetTest {

  private static final RecordingDriver DRIVER = new RecordingDriver();
  private static final String RUN_ID = UUID.randomUUID().toString();

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(
              CallerWorkflowImpl.class, BackingWorkflowImpl.class, UpdateTargetWorkflowImpl.class)
          .setActivityImplementations(new BackingActivityImpl(), new AsyncActivityImpl())
          .setNexusServiceImplementation(new TargetServiceImpl())
          .setWorkflowClientOptions(
              WorkflowClientOptions.newBuilder()
                  .setExternalStorage(
                      ExternalStorage.newBuilder()
                          .setDriver(DRIVER)
                          .setPayloadSizeThreshold(0)
                          .build())
                  .build())
          .build();

  @Before
  public void setUp() {
    Assume.assumeTrue(
        "Nexus operations require a real server", SDKTestWorkflowRule.useExternalService);
    DRIVER.reset();
  }

  @Test
  public void aWorkflowsOperationKeepsItsSummaryAndSendsItsInputToTheOperation() {
    String input = "echo-" + RUN_ID;
    CallerWorkflow caller = newCaller();

    Assert.assertEquals("caller:echo:op-" + input, caller.execute("echo", input));

    assertStoredUnder(operation("echo"), "op-" + input);
    assertStoredUnder(operation("echo"), "echo:op-" + input);
    String callerId = WorkflowStub.fromTyped(caller).getExecution().getWorkflowId();
    List<StorageDriverTargetInfo> summaryTargets = DRIVER.targetsOf(json("summary-" + input));
    Assert.assertFalse("expected the summary to be stored", summaryTargets.isEmpty());
    for (StorageDriverTargetInfo target : summaryTargets) {
      Assert.assertTrue(
          "expected the summary on the caller, got " + target,
          target instanceof StorageDriverWorkflowInfo
              && callerId.equals(((StorageDriverWorkflowInfo) target).getId()));
    }
  }

  @Test
  public void aWorkflowStartedByAHandlerStoresItsResultUnderTheOperation() {
    String input = "workflow-" + RUN_ID;

    Assert.assertEquals("caller:hello " + input, newCaller().execute("startWorkflow", input));

    assertStoredUnder(operation("startWorkflow"), "hello " + input);
  }

  @Test
  public void anUpdateSentByAHandlerStoresItsOutcomeUnderTheOperation() {
    String input = "update-" + RUN_ID;
    UpdateTargetWorkflow target =
        testWorkflowRule
            .getWorkflowClient()
            .newWorkflowStub(
                UpdateTargetWorkflow.class,
                WorkflowOptions.newBuilder()
                    .setWorkflowId(backingId(input))
                    .setTaskQueue(testWorkflowRule.getTaskQueue())
                    .build());
    WorkflowClient.start(target::execute);

    Assert.assertEquals("caller:hello " + input, newCaller().execute("startUpdate", input));

    assertStoredUnder(operation("startUpdate"), "hello " + input);
    target.finish();
    WorkflowStub.fromTyped(target).getResult(Void.class);
  }

  @Test
  public void anActivityStartedByAHandlerStoresItsResultUnderTheOperation() {
    String input = "activity-" + RUN_ID;

    Assert.assertEquals("caller:hello " + input, newCaller().execute("startActivity", input));

    assertStoredUnder(operation("startActivity"), "hello " + input);
    List<StorageDriverTargetInfo> heartbeatTargets = DRIVER.targetsOf(json("heartbeat-" + input));
    Assert.assertFalse("expected the heartbeat to be stored", heartbeatTargets.isEmpty());
    for (StorageDriverTargetInfo target : heartbeatTargets) {
      Assert.assertTrue(
          "expected the heartbeat on the activity, got " + target,
          target instanceof StorageDriverActivityInfo);
    }
  }

  @Test
  public void anActivityCompletedByAClientStoresItsResultUnderTheOperation() throws Exception {
    String input = "async-" + RUN_ID;
    AsyncActivityImpl.pending = new CompletableFuture<>();
    CallerWorkflow caller = newCaller();
    CompletableFuture<String> result =
        WorkflowClient.execute(caller::execute, "startAsyncActivity", input);

    PendingActivity pending = AsyncActivityImpl.pending.get(30, TimeUnit.SECONDS);
    testWorkflowRule
        .getWorkflowClient()
        .newActivityCompletionClient()
        .withContext(pending.nexusContext)
        .complete(pending.taskToken, "hello " + input);

    Assert.assertEquals("caller:hello " + input, result.get(30, TimeUnit.SECONDS));
    assertStoredUnder(operation("startAsyncActivity"), "hello " + input);
  }

  private CallerWorkflow newCaller() {
    return testWorkflowRule.newWorkflowStubTimeoutOptions(CallerWorkflow.class);
  }

  private StorageDriverNexusInfo operation(String operation) {
    return new StorageDriverNexusInfo(
        testWorkflowRule.getNexusEndpoint().getSpec().getName(),
        TargetService.class.getSimpleName(),
        operation);
  }

  private static void assertStoredUnder(StorageDriverTargetInfo target, String value) {
    List<StorageDriverTargetInfo> targets = DRIVER.targetsOf(json(value));
    Assert.assertFalse("expected " + value + " to be stored", targets.isEmpty());
    for (StorageDriverTargetInfo stored : targets) {
      Assert.assertEquals(value, target, stored);
    }
  }

  private static String json(String value) {
    return "\"" + value + "\"";
  }

  private static String backingId(String input) {
    return "backing-" + input;
  }

  @Service
  public interface TargetService {
    @Operation
    String echo(String input);

    @Operation
    String startWorkflow(String input);

    @Operation
    String startUpdate(String input);

    @Operation
    String startActivity(String input);

    @Operation
    String startAsyncActivity(String input);
  }

  @ServiceImpl(service = TargetService.class)
  public static class TargetServiceImpl {
    @OperationImpl
    public OperationHandler<String, String> echo() {
      return OperationHandler.sync((context, details, input) -> "echo:" + input);
    }

    @OperationImpl
    public OperationHandler<String, String> startWorkflow() {
      return WorkflowRunOperation.fromWorkflowMethod(
          (context, details, input) ->
              Nexus.getOperationContext()
                      .getWorkflowClient()
                      .newWorkflowStub(
                          BackingWorkflow.class,
                          WorkflowOptions.newBuilder()
                              .setWorkflowId(backingId(input))
                              .setTaskQueue(Nexus.getOperationContext().getInfo().getTaskQueue())
                              .build())
                  ::execute);
    }

    @OperationImpl
    public OperationHandler<String, String> startUpdate() {
      return TemporalOperationHandler.create(
          (client, input) ->
              client.startWorkflowUpdate(
                  UpdateTargetWorkflow.class,
                  backingId(input),
                  UpdateTargetWorkflow::echo,
                  input,
                  UpdateOptions.newBuilder(String.class)
                      .setUpdateName("echo")
                      .setUpdateId(backingId(input))
                      .setWaitForStage(WorkflowUpdateStage.ACCEPTED)
                      .build()));
    }

    @OperationImpl
    public OperationHandler<String, String> startActivity() {
      return TemporalOperationHandler.create(
          (client, input) ->
              client.startActivity(
                  BackingActivity.class,
                  BackingActivity::process,
                  input,
                  StartActivityOptions.newBuilder()
                      .setId(backingId(input))
                      .setStartToCloseTimeout(Duration.ofSeconds(10))
                      .build()));
    }

    @OperationImpl
    public OperationHandler<String, String> startAsyncActivity() {
      return TemporalOperationHandler.create(
          (client, input) ->
              client.startActivity(
                  AsyncActivity.class,
                  AsyncActivity::process,
                  input,
                  StartActivityOptions.newBuilder()
                      .setId(backingId(input))
                      .setStartToCloseTimeout(Duration.ofSeconds(30))
                      .build()));
    }
  }

  @WorkflowInterface
  public interface CallerWorkflow {
    @WorkflowMethod
    String execute(String operation, String input);
  }

  public static class CallerWorkflowImpl implements CallerWorkflow {
    @Override
    public String execute(String operation, String input) {
      TargetService service =
          Workflow.newNexusServiceStub(
              TargetService.class,
              NexusServiceOptions.newBuilder()
                  .setOperationOptions(
                      NexusOperationOptions.newBuilder()
                          .setScheduleToCloseTimeout(Duration.ofSeconds(30))
                          .setSummary("summary-" + input)
                          .build())
                  .build());
      String result;
      switch (operation) {
        case "echo":
          // Distinct from the workflow's own input, which its client stores.
          result = service.echo("op-" + input);
          break;
        case "startWorkflow":
          result = service.startWorkflow(input);
          break;
        case "startUpdate":
          result = service.startUpdate(input);
          break;
        case "startAsyncActivity":
          result = service.startAsyncActivity(input);
          break;
        default:
          result = service.startActivity(input);
      }
      // Distinct from the operation's result, so the workflow's own result is stored separately.
      return "caller:" + result;
    }
  }

  @WorkflowInterface
  public interface BackingWorkflow {
    @WorkflowMethod
    String execute(String input);
  }

  public static class BackingWorkflowImpl implements BackingWorkflow {
    @Override
    public String execute(String input) {
      return "hello " + input;
    }
  }

  @WorkflowInterface
  public interface UpdateTargetWorkflow {
    @WorkflowMethod
    void execute();

    @UpdateMethod
    String echo(String input);

    @UpdateMethod
    void finish();
  }

  public static class UpdateTargetWorkflowImpl implements UpdateTargetWorkflow {
    private boolean finished;

    @Override
    public void execute() {
      Workflow.await(() -> finished);
    }

    @Override
    public String echo(String input) {
      return "hello " + input;
    }

    @Override
    public void finish() {
      finished = true;
    }
  }

  @ActivityInterface
  public interface BackingActivity {
    @ActivityMethod(name = "ProcessTargets")
    String process(String input);
  }

  public static class BackingActivityImpl implements BackingActivity {
    @Override
    public String process(String input) {
      Activity.getExecutionContext().heartbeat("heartbeat-" + input);
      return "hello " + input;
    }
  }

  @ActivityInterface
  public interface AsyncActivity {
    @ActivityMethod(name = "ProcessTargetsAsync")
    String process(String input);
  }

  static final class PendingActivity {
    final byte[] taskToken;
    final NexusSerializationContext nexusContext;

    PendingActivity(byte[] taskToken, NexusSerializationContext nexusContext) {
      this.taskToken = taskToken;
      this.nexusContext = nexusContext;
    }
  }

  private static final class RecordingDriver implements StorageDriver {
    private final Map<String, Payload> objects = new ConcurrentHashMap<>();
    private final List<Map.Entry<String, StorageDriverTargetInfo>> stores =
        new CopyOnWriteArrayList<>();
    private final AtomicInteger counter = new AtomicInteger();

    void reset() {
      objects.clear();
      stores.clear();
    }

    List<StorageDriverTargetInfo> targetsOf(String data) {
      List<StorageDriverTargetInfo> targets = new ArrayList<>();
      for (Map.Entry<String, StorageDriverTargetInfo> store : stores) {
        if (store.getKey().equals(data)) {
          targets.add(store.getValue());
        }
      }
      return targets;
    }

    @Override
    public String getName() {
      return "nexus-targets";
    }

    @Override
    public String getType() {
      return "test.nexus-targets";
    }

    @Override
    public CompletableFuture<List<StorageDriverClaim>> store(
        StorageDriverStoreContext context, List<Payload> payloads) {
      List<StorageDriverClaim> claims = new ArrayList<>();
      for (Payload payload : payloads) {
        stores.add(
            new AbstractMap.SimpleImmutableEntry<>(
                payload.getData().toStringUtf8(), context.getTarget()));
        String key = String.valueOf(counter.incrementAndGet());
        objects.put(key, payload);
        claims.add(new StorageDriverClaim(Collections.singletonMap("key", key)));
      }
      return CompletableFuture.completedFuture(claims);
    }

    @Override
    public CompletableFuture<List<Payload>> retrieve(
        StorageDriverRetrieveContext context, List<StorageDriverClaim> claims) {
      List<Payload> payloads = new ArrayList<>();
      for (StorageDriverClaim claim : claims) {
        payloads.add(objects.get(claim.getClaimData().get("key")));
      }
      return CompletableFuture.completedFuture(payloads);
    }
  }

  public static class AsyncActivityImpl implements AsyncActivity {
    static volatile CompletableFuture<PendingActivity> pending = new CompletableFuture<>();

    @Override
    public String process(String input) {
      ActivityExecutionContext context = Activity.getExecutionContext();
      pending.complete(
          new PendingActivity(
              context.getInfo().getTaskToken(), context.getInfo().getNexusSerializationContext()));
      context.doNotCompleteOnReturn();
      return null;
    }
  }
}
