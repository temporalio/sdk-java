package io.temporal.workflow.nexus;

import io.nexusrpc.Operation;
import io.nexusrpc.Service;
import io.nexusrpc.handler.ServiceImpl;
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
import io.temporal.testing.internal.history.ExportHistory;
import io.temporal.testing.internal.history.NexusReplaySessions;
import io.temporal.testing.internal.history.ReplayFactory;

@CloudTestExclusionNote("Cloud CI does not provision the Nexus endpoint required by this test.")
@Category(RequiresCloudProvisioning.class)
public class GenericHandlerSyncResultTest {
  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(TestNexus.class)
          .setNexusServiceImplementation(new TestNexusServiceImpl())
          .build();

  @ExportHistory(HistoryReplayFactory.class)
  @Test
  public void syncResultTest() {
    TestWorkflows.TestWorkflow1 workflowStub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(TestWorkflows.TestWorkflow1.class);
    String result = workflowStub.execute(testWorkflowRule.getTaskQueue());
    Assert.assertEquals("sync-hello", result);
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

      TestNexusSyncService serviceStub =
          Workflow.newNexusServiceStub(TestNexusSyncService.class, serviceOptions);
      return serviceStub.operation("hello");
    }
  }

  @Service
  public interface TestNexusSyncService {
    @Operation
    String operation(String input);
  }

  @ServiceImpl(service = TestNexusSyncService.class)
  public class TestNexusServiceImpl {
    @TemporalOperation
    public TemporalOperationResult<String> operation(TemporalNexusClient client, String input) {
      return TemporalOperationResult.sync("sync-" + input);
    }
  }

  public static class HistoryReplayFactory implements ReplayFactory.WithNexusEndpoint {
    @Override
    public Session create(String endpoint) {
      return NexusReplaySessions.create(endpoint, "TestNexusSyncService", TestNexus.class);
    }
  }
}
