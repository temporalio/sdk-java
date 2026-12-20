package io.temporal.workflow;

import static org.junit.Assert.assertEquals;

import io.temporal.client.WorkflowStub;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.internal.common.SdkFlag;
import io.temporal.internal.statemachines.WorkflowStateMachines;
import io.temporal.testing.WorkflowReplayer;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.shared.TestWorkflows.TestWorkflow1;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

public class PromiseAllOfCompletedFailureTest {

  private List<SdkFlag> savedInitialFlags;

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder().setWorkflowTypes(AllOfWorkflowImpl.class).build();

  @Before
  public void setUp() {
    savedInitialFlags = WorkflowStateMachines.initialFlags;
  }

  @After
  public void tearDown() {
    WorkflowStateMachines.initialFlags = savedInitialFlags;
  }

  @Test
  public void failedInputFailsAllOfWhenFlagEnabled() throws Exception {
    enableFlag();
    WorkflowExecutionHistory history = run("failed,failed,failed,failed");
    WorkflowStateMachines.initialFlags = savedInitialFlags;
    WorkflowReplayer.replayWorkflowExecution(history, AllOfWorkflowImpl.class);
  }

  @Test
  public void historyWithoutFlagKeepsPreviousBehavior() throws Exception {
    WorkflowExecutionHistory history = run("succeeded,succeeded,succeeded,succeeded");
    enableFlag();
    WorkflowReplayer.replayWorkflowExecution(history, AllOfWorkflowImpl.class);
  }

  private void enableFlag() {
    List<SdkFlag> flags = new ArrayList<>(savedInitialFlags);
    flags.add(SdkFlag.FAIL_ALL_OF_ON_COMPLETED_FAILURE);
    WorkflowStateMachines.initialFlags = Collections.unmodifiableList(flags);
  }

  private WorkflowExecutionHistory run(String expected) {
    TestWorkflow1 workflow = testWorkflowRule.newWorkflowStubTimeoutOptions(TestWorkflow1.class);
    assertEquals(expected, workflow.execute(testWorkflowRule.getTaskQueue()));
    return testWorkflowRule
        .getWorkflowClient()
        .fetchHistory(WorkflowStub.fromTyped(workflow).getExecution().getWorkflowId());
  }

  public static class AllOfWorkflowImpl implements TestWorkflow1 {
    @Override
    public String execute(String taskQueue) {
      Promise<Void> failed = Workflow.newFailedPromise(new IllegalStateException("boom"));
      CompletablePromise<Void> pending = Workflow.newPromise();
      List<Promise<Void>> results = new ArrayList<>();
      results.add(Promise.allOf(failed));
      results.add(Promise.allOf(failed, pending));
      results.add(Promise.allOf(Collections.singletonList(failed)));
      results.add(Promise.allOf(Arrays.asList(pending, failed)));
      pending.complete(null);

      List<String> outcomes = new ArrayList<>();
      for (Promise<Void> result : results) {
        outcomes.add(result.getFailure() == null ? "succeeded" : "failed");
      }
      // Records commands after the allOf calls so that replay has something to match.
      if (outcomes.contains("succeeded")) {
        Workflow.sleep(Duration.ofSeconds(1));
      }
      return String.join(",", outcomes);
    }
  }
}
