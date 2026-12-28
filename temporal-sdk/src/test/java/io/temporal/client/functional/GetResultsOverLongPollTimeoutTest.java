package io.temporal.client.functional;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.shared.TestWorkflows;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import io.temporal.testing.internal.history.ExportHistory;
import io.temporal.testing.internal.history.ReplayFactory;
import io.temporal.testing.internal.history.ReplaySessions;

/**
 * These tests are covering the situation when a getResult wait time crosses a boundary of a long
 * poll timeout.
 */
public class GetResultsOverLongPollTimeoutTest {
  private static final int LONG_POLL_TIMEOUT_SECONDS = 5;

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setUseTimeskipping(false)
          .setWorkflowTypes(TestWorkflowImpl.class)
          .build();

  private WorkflowServiceStubs clientStubs;
  private WorkflowClient workflowClient;

  @Before
  public void setUp() {
    testWorkflowRule.getWorkflowClient().getWorkflowServiceStubs();
    WorkflowServiceStubsOptions options =
        testWorkflowRule.getWorkflowClient().getWorkflowServiceStubs().getOptions();
    WorkflowServiceStubsOptions modifiedOptions =
        WorkflowServiceStubsOptions.newBuilder(options)
            .setRpcLongPollTimeout(Duration.ofSeconds(LONG_POLL_TIMEOUT_SECONDS))
            .build();

    this.clientStubs = WorkflowServiceStubs.newServiceStubs(modifiedOptions);
    this.workflowClient =
        WorkflowClient.newInstance(clientStubs, testWorkflowRule.getWorkflowClient().getOptions());
  }

  @After
  public void tearDown() {
    clientStubs.shutdown();
  }

  @ExportHistory(HistoryReplayFactory.class)
  @Test(timeout = 2 * LONG_POLL_TIMEOUT_SECONDS * 1000)
  public void testGetResults() {
    TestWorkflows.NoArgsWorkflow workflow =
        workflowClient.newWorkflowStub(
            TestWorkflows.NoArgsWorkflow.class,
            WorkflowOptions.newBuilder()
                .setTaskQueue(testWorkflowRule.getTaskQueue())
                .validateBuildWithDefaults());
    WorkflowClient.start(workflow::execute);
    WorkflowStub.fromTyped(workflow).getResult(Void.class);
  }

  @ExportHistory(HistoryReplayFactory.class)
  @Test(timeout = 2 * LONG_POLL_TIMEOUT_SECONDS * 1000)
  public void testGetResultAsync() throws ExecutionException, InterruptedException {
    TestWorkflows.NoArgsWorkflow workflow =
        workflowClient.newWorkflowStub(
            TestWorkflows.NoArgsWorkflow.class,
            WorkflowOptions.newBuilder()
                .setTaskQueue(testWorkflowRule.getTaskQueue())
                .validateBuildWithDefaults());
    WorkflowClient.start(workflow::execute);
    WorkflowStub.fromTyped(workflow).getResultAsync(Void.class).get();
  }

  public static class TestWorkflowImpl implements TestWorkflows.NoArgsWorkflow {
    @Override
    public void execute() {
      Workflow.sleep(Duration.ofSeconds(3 * LONG_POLL_TIMEOUT_SECONDS / 2));
    }
  }

  public static class HistoryReplayFactory implements ReplayFactory {
    @Override
    public Session create() {
      return ReplaySessions.defaults(TestWorkflowImpl.class);
    }
  }
}
