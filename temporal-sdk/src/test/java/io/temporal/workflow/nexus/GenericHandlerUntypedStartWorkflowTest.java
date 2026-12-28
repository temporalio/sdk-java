package io.temporal.workflow.nexus;

import io.nexusrpc.Operation;
import io.nexusrpc.Service;
import io.nexusrpc.handler.ServiceImpl;
import io.temporal.client.WorkflowOptions;
import io.temporal.nexus.Nexus;
import io.temporal.nexus.NexusOperationInfo;
import io.temporal.nexus.TemporalNexusClient;
import io.temporal.nexus.TemporalOperation;
import io.temporal.nexus.TemporalOperationResult;
import io.temporal.testing.CloudTestExclusion.RequiresCloudProvisioning;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.*;
import io.temporal.workflow.shared.TestMultiArgWorkflowFunctions;
import io.temporal.workflow.shared.TestWorkflows;
import java.time.Duration;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@CloudTestExclusionNote("Cloud CI does not provision the Nexus endpoint required by this test.")
@Category(RequiresCloudProvisioning.class)
public class GenericHandlerUntypedStartWorkflowTest {
  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(
              TestNexus.class, TestMultiArgWorkflowFunctions.TestMultiArgWorkflowImpl.class)
          .setNexusServiceImplementation(new TestNexusServiceImpl())
          .build();

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void untypedStartWorkflowTest() {
    TestWorkflows.TestWorkflow1 workflowStub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(TestWorkflows.TestWorkflow1.class);
    String result = workflowStub.execute(testWorkflowRule.getTaskQueue());
    Assert.assertEquals("input", result);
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

      TestNexusServiceUntyped serviceStub =
          Workflow.newNexusServiceStub(TestNexusServiceUntyped.class, serviceOptions);
      return serviceStub.operation("input");
    }
  }

  @Service
  public interface TestNexusServiceUntyped {
    @Operation
    String operation(String input);
  }

  @ServiceImpl(service = TestNexusServiceUntyped.class)
  public class TestNexusServiceImpl {
    @TemporalOperation
    public TemporalOperationResult<String> operation(TemporalNexusClient client, String input) {
      NexusOperationInfo info = Nexus.getOperationContext().getInfo();
      return client.startWorkflow(
          "func1",
          String.class,
          WorkflowOptions.newBuilder()
              .setWorkflowId(
                  "generic-handler-untyped-" + info.getService() + "-" + info.getOperation())
              .build(),
          input);
    }
  }

  public static class HistoryReplayFactory
      implements io.temporal.testing.internal.history.ReplayFactory.WithNexusEndpoint {
    @Override public Session create(String endpoint) {
      
      return io.temporal.testing.internal.history.NexusReplaySessions.create(
          endpoint, "TestNexusServiceUntyped", TestNexus.class, TestMultiArgWorkflowFunctions.TestMultiArgWorkflowImpl.class);
    }
  }
}
