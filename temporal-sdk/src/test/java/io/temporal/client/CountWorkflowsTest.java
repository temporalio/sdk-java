package io.temporal.client;

import static io.temporal.testUtils.Eventually.assertEventually;
import static org.junit.Assert.assertEquals;
import static org.junit.Assume.assumeTrue;

import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.testing.internal.history.ExportHistory;
import io.temporal.testing.internal.history.ReplayFactory;
import io.temporal.testing.internal.history.ReplaySessions;
import io.temporal.workflow.shared.TestWorkflows;
import java.time.Duration;
import org.junit.Rule;
import org.junit.Test;

public class CountWorkflowsTest {
  public static class HistoryReplayFactory implements ReplayFactory {
    @Override
    public Session create() {
      return ReplaySessions.defaults(
          io.temporal.workflow.shared.TestWorkflows.DoNothingNoArgsWorkflow.class);
    }
  }

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(TestWorkflows.DoNothingNoArgsWorkflow.class)
          .setTestTimeoutSeconds(20)
          .build();

  @Test
  @ExportHistory(HistoryReplayFactory.class)
  public void countWorkflowExecutions_returnsAllExecutions() {
    assumeTrue(
        "Test Server doesn't support countWorkflowExecutions endpoint yet",
        SDKTestWorkflowRule.useExternalService);

    final int EXECUTIONS_COUNT = 5;

    for (int i = 0; i < EXECUTIONS_COUNT; i++) {
      WorkflowStub.fromTyped(testWorkflowRule.newWorkflowStub(TestWorkflows.NoArgsWorkflow.class))
          .start();
    }

    String queryString =
        "TaskQueue='" + testWorkflowRule.getTaskQueue() + "' GROUP BY ExecutionStatus";
    assertEventually(
        Duration.ofSeconds(10),
        () -> {
          WorkflowExecutionCount count =
              testWorkflowRule.getWorkflowClient().countWorkflows(queryString);
          assertEquals(EXECUTIONS_COUNT, count.getCount());
          assertEquals(1, count.getGroups().size());
          assertEquals(EXECUTIONS_COUNT, count.getGroups().get(0).getCount());
          assertEquals("Completed", count.getGroups().get(0).getGroupValues().get(0).get(0));
        });
  }
}
