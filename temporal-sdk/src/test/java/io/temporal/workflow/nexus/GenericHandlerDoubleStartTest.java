package io.temporal.workflow.nexus;

import io.nexusrpc.Operation;
import io.nexusrpc.Service;
import io.nexusrpc.handler.HandlerException;
import io.nexusrpc.handler.ServiceImpl;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.NexusOperationFailure;
import io.temporal.nexus.Nexus;
import io.temporal.nexus.NexusOperationInfo;
import io.temporal.nexus.TemporalNexusClient;
import io.temporal.nexus.TemporalOperation;
import io.temporal.nexus.TemporalOperationResult;
import io.temporal.testing.CloudTestExclusion.RequiresCloudProvisioning;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.*;
import io.temporal.workflow.shared.TestWorkflows;
import java.time.Duration;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@CloudTestExclusionNote("Cloud CI does not provision the Nexus endpoint required by this test.")
@Category(RequiresCloudProvisioning.class)
public class GenericHandlerDoubleStartTest {
  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(TestNexus.class, BlockingWorkflowImpl.class)
          .setNexusServiceImplementation(new TestNexusServiceImpl())
          .build();

  private static final String EXPECTED_MESSAGE =
      "Only one async operation can be started per operation handler "
          + "invocation. Use getWorkflowClient() for additional workflow interactions.";

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void doubleStartThrows() {
    TestWorkflows.TestWorkflow1 workflowStub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(TestWorkflows.TestWorkflow1.class);

    WorkflowFailedException e =
        Assert.assertThrows(
            WorkflowFailedException.class,
            () -> workflowStub.execute(testWorkflowRule.getTaskQueue()));

    Assert.assertTrue(e.getCause() instanceof NexusOperationFailure);
    NexusOperationFailure nexusFailure = (NexusOperationFailure) e.getCause();

    Assert.assertTrue(nexusFailure.getCause() instanceof HandlerException);
    HandlerException handlerException = (HandlerException) nexusFailure.getCause();
    Assert.assertEquals("handler error: " + EXPECTED_MESSAGE, handlerException.getMessage());

    Assert.assertTrue(handlerException.getCause() instanceof ApplicationFailure);
    ApplicationFailure appFailure = (ApplicationFailure) handlerException.getCause();
    Assert.assertEquals("java.lang.IllegalStateException", appFailure.getType());
    Assert.assertEquals(EXPECTED_MESSAGE, appFailure.getOriginalMessage());
  }

  public static class TestNexus implements TestWorkflows.TestWorkflow1 {
    @Override
    public String execute(String input) {
      NexusOperationOptions options =
          NexusOperationOptions.newBuilder()
              .setScheduleToCloseTimeout(Duration.ofSeconds(10))
              .build();
      NexusServiceOptions serviceOptions =
          NexusServiceOptions.newBuilder().setOperationOptions(options).build();

      TestNexusServiceDoubleStart serviceStub =
          Workflow.newNexusServiceStub(TestNexusServiceDoubleStart.class, serviceOptions);
      return serviceStub.operation(input);
    }
  }

  @WorkflowInterface
  public interface BlockingWorkflow {
    @WorkflowMethod
    String execute(String input);
  }

  public static class BlockingWorkflowImpl implements BlockingWorkflow {
    @Override
    public String execute(String input) {
      // Block forever so the nexus operation doesn't complete via callback
      // before the handler error propagates
      Workflow.await(() -> false);
      return input;
    }
  }

  @Service
  public interface TestNexusServiceDoubleStart {
    @Operation
    String operation(String input);
  }

  @ServiceImpl(service = TestNexusServiceDoubleStart.class)
  public class TestNexusServiceImpl {
    @TemporalOperation
    public TemporalOperationResult<String> operation(TemporalNexusClient client, String input) {
      // First start should succeed but the workflow blocks indefinitely
      NexusOperationInfo info = Nexus.getOperationContext().getInfo();
      client.startWorkflow(
          BlockingWorkflow.class,
          BlockingWorkflow::execute,
          input,
          WorkflowOptions.newBuilder()
              .setWorkflowId("double-start-first-" + info.getService())
              .build());
      // Second start should throw
      return client.startWorkflow(
          BlockingWorkflow.class,
          BlockingWorkflow::execute,
          input,
          WorkflowOptions.newBuilder()
              .setWorkflowId("double-start-second-" + info.getService())
              .build());
    }
  }

  public static class HistoryReplayFactory
      implements io.temporal.testing.internal.history.ReplayFactory.WithNexusEndpoint {
    @Override public Session create(String endpoint) {
      
      return io.temporal.testing.internal.history.NexusReplaySessions.create(
          endpoint, "TestNexusServiceDoubleStart", TestNexus.class, BlockingWorkflowImpl.class);
    }
  }
}
