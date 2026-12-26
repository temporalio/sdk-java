package io.temporal.workflow;

import static org.junit.Assert.assertEquals;

import io.temporal.client.WorkflowFailedException;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.testing.internal.history.ExportHistory;
import io.temporal.testing.internal.history.ReplayFactory;
import io.temporal.testing.internal.history.ReplaySessions;
import io.temporal.workflow.shared.TestWorkflows.TestWorkflow1;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;

public class WorkflowInitTest {
  public static class HistoryReplayFactory implements ReplayFactory {
    @Override
    public Session create() {
      return ReplaySessions.defaults(TestInitWorkflow.class);
    }
  }

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder().setWorkflowTypes(TestInitWorkflow.class).build();

  @Test
  @ExportHistory(HistoryReplayFactory.class)
  public void testInit() {
    TestWorkflow1 workflowStub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(TestWorkflow1.class);
    String result = workflowStub.execute(testWorkflowRule.getTaskQueue());
    assertEquals(testWorkflowRule.getTaskQueue(), result);
  }

  @Test
  @ExportHistory(HistoryReplayFactory.class)
  public void testInitThrowApplicationFailure() {
    TestWorkflow1 workflowStub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(TestWorkflow1.class);
    WorkflowFailedException failure =
        Assert.assertThrows(WorkflowFailedException.class, () -> workflowStub.execute(""));
    Assert.assertTrue(failure.getCause() instanceof ApplicationFailure);
    ApplicationFailure applicationFailure = (ApplicationFailure) failure.getCause();
    assertEquals("Empty taskQueue", applicationFailure.getOriginalMessage());
  }

  public static class TestInitWorkflow implements TestWorkflow1 {
    private final String taskQueue;

    @WorkflowInit
    public TestInitWorkflow(String taskQueue) {
      if (taskQueue.isEmpty()) {
        throw ApplicationFailure.newFailure("Empty taskQueue", "TestFailure");
      }
      this.taskQueue = taskQueue;
    }

    @Override
    public String execute(String taskQueue) {
      if (!taskQueue.equals(this.taskQueue)) {
        throw new IllegalArgumentException("Unexpected taskQueue: " + taskQueue);
      }
      return taskQueue;
    }
  }
}
