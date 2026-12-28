package io.temporal.workflow.childWorkflowTests;

import static org.junit.Assert.*;

import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.RetryOptions;
import io.temporal.common.interceptors.WorkflowClientCallsInterceptor;
import io.temporal.common.interceptors.WorkflowClientCallsInterceptorBase;
import io.temporal.common.interceptors.WorkflowClientInterceptorBase;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.ChildWorkflowFailure;
import io.temporal.testing.CloudTestExclusion.NeedsCloudAdaptation;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.WorkflowReplayer;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.WorkflowImplementationOptions;
import io.temporal.workflow.ChildWorkflowOptions;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.shared.TestActivities.AngryChildActivityImpl;
import io.temporal.workflow.shared.TestWorkflows.AngryChild;
import io.temporal.workflow.shared.TestWorkflows.ITestChild;
import io.temporal.workflow.shared.TestWorkflows.TestWorkflow1;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

public class ChildWorkflowRetryTest {

  private final AtomicReference<String> lastStartedWorkflowType = new AtomicReference<>();
  private final AngryChildActivityImpl angryChildActivity = new AngryChildActivityImpl();

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(
              WorkflowImplementationOptions.newBuilder()
                  .setFailWorkflowExceptionTypes(UnsupportedOperationException.class)
                  .build(),
              TestChildWorkflowRetryWorkflow.class,
              AngryChild.class)
          .setActivityImplementations(angryChildActivity)
          .setWorkflowClientOptions(
              WorkflowClientOptions.newBuilder()
                  .setInterceptors(
                      new WorkflowClientInterceptorBase() {
                        @Override
                        public WorkflowClientCallsInterceptor workflowClientCallsInterceptor(
                            WorkflowClientCallsInterceptor next) {
                          return new WorkflowClientCallsInterceptorBase(next) {
                            @Override
                            public WorkflowStartOutput start(WorkflowStartInput input) {
                              lastStartedWorkflowType.set(input.getWorkflowType());
                              return super.start(input);
                            }

                            @Override
                            public WorkflowSignalWithStartOutput signalWithStart(
                                WorkflowSignalWithStartInput input) {
                              lastStartedWorkflowType.set(
                                  input.getWorkflowStartInput().getWorkflowType());
                              return super.signalWithStart(input);
                            }
                          };
                        }
                      })
                  .build())
          .build();

  @Test
  @CloudTestExclusionNote(
      "Requires a workflow client interceptor in addition to envconfig client options.")
  @Category(NeedsCloudAdaptation.class)
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testChildWorkflowRetry() {
    WorkflowOptions options =
        WorkflowOptions.newBuilder()
            .setWorkflowRunTimeout(Duration.ofSeconds(20))
            .setWorkflowTaskTimeout(Duration.ofSeconds(2))
            .setTaskQueue(testWorkflowRule.getTaskQueue())
            .build();
    TestWorkflow1 client =
        testWorkflowRule.getWorkflowClient().newWorkflowStub(TestWorkflow1.class, options);
    try {
      client.execute(testWorkflowRule.getTaskQueue());
      fail("unreachable");
    } catch (WorkflowFailedException e) {
      assertTrue(e.toString(), e.getCause() instanceof ChildWorkflowFailure);
      assertTrue(e.toString(), e.getCause().getCause() instanceof ApplicationFailure);
      assertEquals("test", ((ApplicationFailure) e.getCause().getCause()).getType());
      assertEquals(
          "message='simulated failure', type='test', nonRetryable=false",
          e.getCause().getCause().getMessage());
    }
    assertEquals("TestWorkflow1", lastStartedWorkflowType.get());
    assertEquals(3, angryChildActivity.getInvocationCount());
    WorkflowExecution execution = WorkflowStub.fromTyped(client).getExecution();
    testWorkflowRule.regenerateHistoryForReplay(
        execution.getWorkflowId(), "testChildWorkflowRetryHistory");
  }

  /**
   * Tests that history that was created before server side retry was supported is backwards
   * compatible with the client that supports the server side retry.
   */
  @Test
  public void testChildWorkflowRetryReplay() throws Exception {
    WorkflowReplayer.replayWorkflowExecutionFromResource(
        "testChildWorkflowRetryHistory.json", TestChildWorkflowRetryWorkflow.class);
  }

  public static class TestChildWorkflowRetryWorkflow implements TestWorkflow1 {

    public TestChildWorkflowRetryWorkflow() {}

    @Override
    public String execute(String taskQueue) {
      ChildWorkflowOptions options =
          ChildWorkflowOptions.newBuilder()
              .setWorkflowRunTimeout(Duration.ofSeconds(500))
              .setWorkflowTaskTimeout(Duration.ofSeconds(2))
              .setTaskQueue(taskQueue)
              .setRetryOptions(
                  RetryOptions.newBuilder()
                      .setMaximumInterval(Duration.ofSeconds(1))
                      .setInitialInterval(Duration.ofSeconds(1))
                      .setMaximumAttempts(3)
                      .build())
              .build();
      ITestChild child = Workflow.newChildWorkflowStub(ITestChild.class, options);

      return child.execute(taskQueue, 0);
    }
  }


  public static class HistoryReplayFactory implements io.temporal.testing.internal.history.ReplayFactory {
    @Override public Session create() {
      return io.temporal.testing.internal.history.ReplaySessions.withConfiguration(
          io.temporal.client.WorkflowClientOptions.newBuilder().setNamespace("UnitTest").build(),
          io.temporal.worker.WorkerFactoryOptions.getDefaultInstance(),
          io.temporal.worker.WorkerOptions.getDefaultInstance(), WorkflowImplementationOptions.newBuilder().setFailWorkflowExceptionTypes(UnsupportedOperationException.class).build(), TestChildWorkflowRetryWorkflow.class, AngryChild.class);
    }
  }
}
