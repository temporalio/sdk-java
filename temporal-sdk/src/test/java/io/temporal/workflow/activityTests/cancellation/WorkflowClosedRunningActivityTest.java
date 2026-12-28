package io.temporal.workflow.activityTests.cancellation;

import static org.junit.Assert.*;

import io.temporal.activity.Activity;
import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityOptions;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.EventType;
import io.temporal.client.*;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.internal.Signal;
import io.temporal.testing.CloudTestExclusion.NeedsCloudAdaptation;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.*;
import io.temporal.workflow.shared.TestWorkflows.TestWorkflow1;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.TimeUnit;
import org.junit.*;
import org.junit.experimental.categories.Category;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import io.temporal.testing.internal.history.*;

/**
 * Covers behavior and observable effects of an activity when the initiating workflow gets cancelled
 */
@RunWith(value = Parameterized.class)
public class WorkflowClosedRunningActivityTest {
  private final Signal activityStarted = new Signal();
  private final Signal activityCancelled = new Signal();

  @Parameterized.Parameters(name = "{0}")
  public static EventType[] closureTypes() {
    return new EventType[] {
      EventType.EVENT_TYPE_WORKFLOW_EXECUTION_CANCELED,
      EventType.EVENT_TYPE_WORKFLOW_EXECUTION_TERMINATED,
      EventType.EVENT_TYPE_WORKFLOW_EXECUTION_TIMED_OUT
    };
  }

  @Parameterized.Parameter(0)
  public EventType eventType;

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(TestCancellationWorkflow.class)
          .setActivityImplementations(new TestCancellationActivityImpl())
          .build();

  @After
  public void tearDown() throws Exception {
    activityStarted.clearSignal();
    activityCancelled.clearSignal();
  }

  @ExportHistory(HistoryReplayFactory.class)
  @Test
  @CloudTestExclusionNote(
      "Cloud cancellation timing can surface a shutdown exception before activity-not-found.")
  @Category(NeedsCloudAdaptation.class)
  public void activitySeesActivityNotExistException() throws InterruptedException {
    TestWorkflow1 workflow =
        eventType == EventType.EVENT_TYPE_WORKFLOW_EXECUTION_TIMED_OUT
            ? testWorkflowRule
                .getWorkflowClient()
                .newWorkflowStub(
                    TestWorkflow1.class,
                    WorkflowOptions.newBuilder()
                        .setTaskQueue(testWorkflowRule.getTaskQueue())
                        .setWorkflowRunTimeout(Duration.of(1, ChronoUnit.SECONDS))
                        .validateBuildWithDefaults())
            : testWorkflowRule.newWorkflowStub(TestWorkflow1.class);

    WorkflowExecution execution = WorkflowClient.start(workflow::execute, "input1");
    WorkflowStub untyped = WorkflowStub.fromTyped(workflow);

    activityStarted.waitForSignal();

    switch (eventType) {
      case EVENT_TYPE_WORKFLOW_EXECUTION_CANCELED:
        untyped.cancel();
        break;
      case EVENT_TYPE_WORKFLOW_EXECUTION_TERMINATED:
        untyped.terminate("test termination");
        break;
      case EVENT_TYPE_WORKFLOW_EXECUTION_TIMED_OUT:
        assertTrue(activityCancelled.waitForSignal(7, TimeUnit.SECONDS));
        break;
    }

    assertTrue(activityCancelled.waitForSignal(1, TimeUnit.SECONDS));

    WorkflowExecutionHistory history =
        testWorkflowRule.getWorkflowClient().fetchHistory(execution.getWorkflowId());
    assertEquals(eventType, history.getLastEvent().getEventType());
  }

  @ActivityInterface
  public interface TestCancellationActivity {
    String activity1(String input);
  }

  private class TestCancellationActivityImpl implements TestCancellationActivity {

    @Override
    public String activity1(String input) {
      activityStarted.signal();
      long start = System.currentTimeMillis();
      while (true) {
        try {
          Activity.getExecutionContext().heartbeat(System.currentTimeMillis() - start);
        } catch (ActivityCompletionException e) {
          // The parent type covers both ways the server reports that the workflow has closed. Older
          // servers fail the next heartbeat with NOT_FOUND, surfacing as
          // ActivityNotExistsException.
          // With system.enableCancelActivityWorkerCommand and frontend.workerCommandsEnabled (both
          // set by this repository's dev server profile) the server instead pushes a CancelActivity
          // worker command, which surfaces as ActivityCanceledException.
          activityCancelled.signal();
        }

        try {
          Thread.sleep(50);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return "interrupted";
        }
      }
    }
  }

  public static class TestCancellationWorkflow implements TestWorkflow1 {

    private final TestCancellationActivity activity =
        Workflow.newActivityStub(
            TestCancellationActivity.class,
            ActivityOptions.newBuilder()
                .setScheduleToCloseTimeout(Duration.ofSeconds(1000))
                .setHeartbeatTimeout(Duration.ofSeconds(1))
                .build());

    @Override
    public String execute(String input) {
      return activity.activity1(input);
    }
  }

  public static class HistoryReplayFactory implements ReplayFactory {
    @Override
    public Session create() {
      return ReplaySessions.defaults(TestCancellationWorkflow.class);
    }
  }
}
