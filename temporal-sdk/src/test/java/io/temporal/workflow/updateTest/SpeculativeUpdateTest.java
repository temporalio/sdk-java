package io.temporal.workflow.updateTest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeTrue;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.activity.ActivityOptions;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.errordetails.v1.WorkflowNotReadyFailure;
import io.temporal.client.*;
import io.temporal.serviceclient.StatusUtils;
import io.temporal.testUtils.Eventually;
import io.temporal.testing.internal.SDKTestOptions;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.testing.internal.history.*;
import io.temporal.workflow.Async;
import io.temporal.workflow.CompletablePromise;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.shared.TestActivities;
import io.temporal.workflow.shared.TestWorkflows.WorkflowWithUpdate;
import java.time.Duration;
import java.util.Random;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;

public class SpeculativeUpdateTest {
  public static class HistoryReplayFactory implements ReplayFactory {
    @Override
    public Session create() {
      return ReplaySessions.defaults(TestUpdateWorkflowImpl.class);
    }
  }

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(TestUpdateWorkflowImpl.class)
          .setActivityImplementations(new TestActivities.TestActivitiesImpl())
          .build();

  @Test(timeout = 60000)
  @ExportHistory(HistoryReplayFactory.class)
  public void speculativeUpdateRejected() {
    assumeTrue(
        "Test Server doesn't support speculative update yet",
        SDKTestWorkflowRule.useExternalService);

    String workflowId = UUID.randomUUID().toString();
    WorkflowClient workflowClient = testWorkflowRule.getWorkflowClient();
    WorkflowOptions options =
        SDKTestOptions.newWorkflowOptionsWithTimeouts(testWorkflowRule.getTaskQueue()).toBuilder()
            .setWorkflowId(workflowId)
            .build();
    WorkflowWithUpdate workflow = workflowClient.newWorkflowStub(WorkflowWithUpdate.class, options);
    WorkflowExecution execution = WorkflowClient.start(workflow::execute);

    workflow.update(3, "test value");
    // This update is going to be rejected, the resulting workflow task will not appear in history
    assertThrows(WorkflowUpdateException.class, () -> workflow.update(0, "reject"));

    assertThrows(WorkflowUpdateException.class, () -> workflow.update(0, "reject"));
    // Create more events to make sure the server persists the workflow tasks
    workflow.update(12, "test value");
    // This update is going to be rejected, the resulting workflow task will appear in history
    assertThrows(WorkflowUpdateException.class, () -> workflow.update(0, "reject"));

    assertThrows(WorkflowUpdateException.class, () -> workflow.update(0, "reject"));

    // An event from an earlier update, such as one of its timers firing, can arrive while the
    // workflow task carrying complete() is in flight. The server then rejects the workflow's
    // completion and aborts the update without accepting it, so it is safe to send again.
    Eventually.assertEventually(
        Duration.ofSeconds(10), SpeculativeUpdateTest::isWorkflowNotReady, workflow::complete);
    String result =
        testWorkflowRule
            .getWorkflowClient()
            .newUntypedWorkflowStub(
                WorkflowTargetOptions.newBuilder().setWorkflowExecution(execution).build())
            .getResult(String.class);
    assertEquals("", result);
  }

  private static boolean isWorkflowNotReady(Throwable e) {
    if (!(e instanceof WorkflowServiceException)
        || !(e.getCause() instanceof StatusRuntimeException)) {
      return false;
    }
    StatusRuntimeException sre = (StatusRuntimeException) e.getCause();
    return sre.getStatus().getCode() == Status.Code.FAILED_PRECONDITION
        && StatusUtils.hasFailure(sre, WorkflowNotReadyFailure.class);
  }

  public static class TestUpdateWorkflowImpl implements WorkflowWithUpdate {
    String state = "initial";
    CompletablePromise<Void> promise = Workflow.newPromise();

    private final TestActivities.VariousTestActivities activities =
        Workflow.newActivityStub(
            TestActivities.VariousTestActivities.class,
            ActivityOptions.newBuilder()
                .setScheduleToCloseTimeout(Duration.ofSeconds(200))
                .build());

    @Override
    public String execute() {
      promise.get();
      return "";
    }

    @Override
    public String getState() {
      return state;
    }

    @Override
    public String update(Integer index, String value) {
      Random random = Workflow.newRandom();
      for (int i = 0; i <= index; i++) {
        int choice = random.nextInt(3);
        if (choice == 0) {
          Async.function(activities::sleepActivity, new Long(10000), 0);
        } else if (choice == 1) {
          Workflow.getVersion("test version " + i, Workflow.DEFAULT_VERSION, 1);
        } else {
          Workflow.newTimer(Duration.ofMillis(10));
        }
      }
      return value;
    }

    @Override
    public void updateValidator(Integer index, String value) {
      if (value.equals("reject")) {
        throw new RuntimeException("Rejecting update");
      }
    }

    @Override
    public void complete() {
      promise.complete(null);
    }

    @Override
    public void completeValidator() {}
  }
}
