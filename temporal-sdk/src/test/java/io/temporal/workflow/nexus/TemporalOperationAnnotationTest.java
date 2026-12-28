package io.temporal.workflow.nexus;

import io.nexusrpc.Operation;
import io.nexusrpc.OperationException;
import io.nexusrpc.Service;
import io.nexusrpc.handler.OperationHandler;
import io.nexusrpc.handler.OperationImpl;
import io.nexusrpc.handler.ServiceImpl;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.NexusOperationFailure;
import io.temporal.nexus.Nexus;
import io.temporal.nexus.TemporalNexusClient;
import io.temporal.nexus.TemporalOperation;
import io.temporal.nexus.TemporalOperationHandler;
import io.temporal.nexus.TemporalOperationResult;
import io.temporal.testing.CloudTestExclusion.RequiresCloudProvisioning;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.*;
import io.temporal.workflow.shared.TestWorkflows;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/** End-to-end coverage of the {@link TemporalOperation} sugar. */
@CloudTestExclusionNote("Cloud CI does not provision the Nexus endpoint required by this test.")
@Category(RequiresCloudProvisioning.class)
public class TemporalOperationAnnotationTest {

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(
              SugarCaller.class,
              MixedCaller.class,
              SugarTargetWorkflowImpl.class,
              DirectCaller.class)
          .setNexusServiceImplementation(
              new SugarServiceImpl(),
              new SyncSugarServiceImpl(),
              new MixedServiceImpl(),
              new DirectServiceImpl())
          .build();

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void workflowRunSugar_endToEnd() {
    TestWorkflows.TestWorkflow1 stub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(TestWorkflows.TestWorkflow1.class);
    Assert.assertEquals("workflow:wf-input", stub.execute("wf-input"));
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void syncSugar_endToEnd() {
    SyncCallerWorkflow stub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(SyncCallerWorkflow.class);
    Assert.assertEquals("sync:hi", stub.execute("hi"));
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void mixedClass_bothOperationsReachable() {
    MixedCallerWorkflow stub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(MixedCallerWorkflow.class);
    Assert.assertEquals("workflow:mixed-input|legacy:legacy-input", stub.execute("mixed-input"));
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void directReturn_serializesDeclaredOutput() {
    DirectCallerWorkflow stub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(DirectCallerWorkflow.class);
    List<Greeting> result = stub.execute("hi");
    Assert.assertEquals(1, result.size());
    Assert.assertEquals("direct:hi", result.get(0).message);
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void directReturn_nullOutputReachesCaller() {
    DirectCallerWorkflow stub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(DirectCallerWorkflow.class);
    Assert.assertNull(stub.execute("null-output"));
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void directReturn_propagatesOperationFailure() {
    DirectCallerWorkflow stub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(DirectCallerWorkflow.class);
    WorkflowFailedException failure =
        Assert.assertThrows(WorkflowFailedException.class, () -> stub.execute("fail"));
    Assert.assertTrue(failure.getCause() instanceof NexusOperationFailure);
    Throwable operationError = failure.getCause().getCause();
    Assert.assertTrue(operationError instanceof ApplicationFailure);
    Assert.assertEquals("OperationError", ((ApplicationFailure) operationError).getType());
    Throwable cause = operationError.getCause();
    Assert.assertTrue(cause instanceof ApplicationFailure);
    Assert.assertEquals(
        IllegalArgumentException.class.getName(), ((ApplicationFailure) cause).getType());
    Assert.assertEquals("direct failure", ((ApplicationFailure) cause).getOriginalMessage());
  }

  // ----- Caller workflows -----

  @WorkflowInterface
  public interface DirectCallerWorkflow {
    @WorkflowMethod
    List<Greeting> execute(String input);
  }

  public static class DirectCaller implements DirectCallerWorkflow {
    @Override
    public List<Greeting> execute(String input) {
      return Workflow.newNexusServiceStub(DirectService.class, defaultServiceOptions())
          .greet(input);
    }
  }

  public static class Greeting {
    public String message;

    public Greeting() {}

    public Greeting(String message) {
      this.message = message;
    }
  }

  @WorkflowInterface
  public interface SyncCallerWorkflow {
    @WorkflowMethod
    String execute(String arg);
  }

  @WorkflowInterface
  public interface MixedCallerWorkflow {
    @WorkflowMethod
    String execute(String arg);
  }

  @WorkflowInterface
  public interface SugarTargetWorkflow {
    @WorkflowMethod
    String run(String arg);
  }

  public static class SugarTargetWorkflowImpl implements SugarTargetWorkflow {
    @Override
    public String run(String arg) {
      return "workflow:" + arg;
    }
  }

  /** Drives the workflow-run sugar test via {@link TestWorkflows.TestWorkflow1}. */
  public static class SugarCaller implements TestWorkflows.TestWorkflow1, SyncCallerWorkflow {
    @Override
    public String execute(String input) {
      NexusServiceOptions options = defaultServiceOptions();
      // SyncCallerWorkflow re-uses the same impl method via the SyncCallerWorkflow interface;
      // distinguish by sentinel input so each test exercises one path.
      if ("hi".equals(input)) {
        return Workflow.newNexusServiceStub(SyncSugarService.class, options).greet(input);
      }
      return Workflow.newNexusServiceStub(SugarService.class, options).start(input);
    }
  }

  public static class MixedCaller implements MixedCallerWorkflow {
    @Override
    public String execute(String input) {
      MixedService stub = Workflow.newNexusServiceStub(MixedService.class, defaultServiceOptions());
      return stub.workflowOp(input) + "|" + stub.legacyOp("legacy-input");
    }
  }

  private static NexusServiceOptions defaultServiceOptions() {
    return NexusServiceOptions.newBuilder()
        .setOperationOptions(
            NexusOperationOptions.newBuilder()
                .setScheduleToCloseTimeout(Duration.ofSeconds(10))
                .build())
        .build();
  }

  // ----- Nexus services -----

  @Service
  public interface DirectService {
    @Operation
    List<Greeting> greet(String input);
  }

  @ServiceImpl(service = DirectService.class)
  public static class DirectServiceImpl {
    @TemporalOperation
    public List<Greeting> greet(TemporalNexusClient client, String input)
        throws OperationException {
      if ("fail".equals(input)) {
        throw OperationException.failed(new IllegalArgumentException("direct failure"));
      }
      if ("null-output".equals(input)) {
        return null;
      }
      return Collections.singletonList(new Greeting("direct:" + input));
    }
  }

  @Service
  public interface SugarService {
    @Operation
    String start(String input);
  }

  @Service
  public interface SyncSugarService {
    @Operation
    String greet(String input);
  }

  @Service
  public interface MixedService {
    @Operation
    String workflowOp(String input);

    @Operation
    String legacyOp(String input);
  }

  @ServiceImpl(service = SugarService.class)
  public static class SugarServiceImpl {
    @TemporalOperation
    public TemporalOperationResult<String> start(TemporalNexusClient client, String input) {
      return client.startWorkflow(
          SugarTargetWorkflow.class,
          SugarTargetWorkflow::run,
          input,
          WorkflowOptions.newBuilder()
              .setWorkflowId("sugar-" + Nexus.getOperationContext().getInfo().getRequestId())
              .build());
    }
  }

  @ServiceImpl(service = SyncSugarService.class)
  public static class SyncSugarServiceImpl {
    @TemporalOperation
    public TemporalOperationResult<String> greet(TemporalNexusClient client, String input) {
      return TemporalOperationResult.sync("sync:" + input);
    }
  }

  @ServiceImpl(service = MixedService.class)
  public static class MixedServiceImpl {
    @TemporalOperation
    public TemporalOperationResult<String> workflowOp(TemporalNexusClient client, String input) {
      return client.startWorkflow(
          SugarTargetWorkflow.class,
          SugarTargetWorkflow::run,
          input,
          WorkflowOptions.newBuilder()
              .setWorkflowId("mixed-" + Nexus.getOperationContext().getInfo().getRequestId())
              .build());
    }

    @OperationImpl
    public OperationHandler<String, String> legacyOp() {
      return new TemporalOperationHandler<String, String>(
          (client, input) -> TemporalOperationResult.sync("legacy:" + input)) {};
    }
  }


  public static class HistoryReplayFactory
      implements io.temporal.testing.internal.history.ReplayFactory.WithNexusEndpoint {
    @Override public Session create(String endpoint) {
      NexusServiceOptions nexus = NexusServiceOptions.newBuilder().setEndpoint(endpoint).build();
      java.util.Map<String, NexusServiceOptions> services = new java.util.HashMap<>();
      services.put("SugarService", nexus); services.put("SyncSugarService", nexus);
      services.put("MixedService", nexus); services.put("DirectService", nexus);
      return io.temporal.testing.internal.history.ReplaySessions.withOptions(
          io.temporal.worker.WorkerFactoryOptions.getDefaultInstance(),
          io.temporal.worker.WorkflowImplementationOptions.newBuilder()
              .setDefaultNexusServiceOptions(nexus).setNexusServiceOptions(services).build(),
          SugarCaller.class, MixedCaller.class, SugarTargetWorkflowImpl.class, DirectCaller.class);
    }
  }
}
