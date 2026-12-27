package io.temporal.workflow.childWorkflowTests;

import static org.junit.Assert.assertEquals;

import io.temporal.api.command.v1.CancelWorkflowExecutionCommandAttributes;
import io.temporal.api.command.v1.Command;
import io.temporal.api.enums.v1.CommandType;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.taskqueue.v1.TaskQueue;
import io.temporal.api.workflowservice.v1.PollWorkflowTaskQueueRequest;
import io.temporal.api.workflowservice.v1.PollWorkflowTaskQueueResponse;
import io.temporal.api.workflowservice.v1.RespondWorkflowTaskCompletedRequest;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowStub;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.failure.CanceledFailure;
import io.temporal.failure.ChildWorkflowFailure;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.WorkflowImplementationOptions;
import io.temporal.workflow.CancellationScope;
import io.temporal.workflow.ChildWorkflowCancellationType;
import io.temporal.workflow.ChildWorkflowOptions;
import io.temporal.workflow.ChildWorkflowStub;
import io.temporal.workflow.Promise;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.shared.TestWorkflows.TestWorkflow1;
import org.junit.Rule;
import org.junit.Test;

public class ChildWorkflowCancelDetailsTest {

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(
              WorkflowImplementationOptions.newBuilder()
                  .setFailWorkflowExceptionTypes(Throwable.class)
                  .build(),
              TestParentWorkflowImpl.class)
          .build();

  @Test
  public void parentReadsCanceledChildDetails() {
    String childTaskQueue = testWorkflowRule.getTaskQueue() + "-child";
    TestWorkflow1 parent = testWorkflowRule.newWorkflowStub(TestWorkflow1.class);
    WorkflowClient.start(parent::execute, childTaskQueue);

    cancelChildWithDetails(childTaskQueue, "cleaned up");

    assertEquals("cleaned up", WorkflowStub.fromTyped(parent).getResult(String.class));
  }

  // Java workflows can't complete as canceled with details, so the test completes the child's
  // workflow tasks itself.
  private void cancelChildWithDetails(String childTaskQueue, String details) {
    WorkflowServiceStubs service = testWorkflowRule.getWorkflowServiceStubs();
    String namespace = testWorkflowRule.getWorkflowClient().getOptions().getNamespace();
    while (true) {
      PollWorkflowTaskQueueResponse task =
          service
              .blockingStub()
              .pollWorkflowTaskQueue(
                  PollWorkflowTaskQueueRequest.newBuilder()
                      .setNamespace(namespace)
                      .setTaskQueue(TaskQueue.newBuilder().setName(childTaskQueue).build())
                      .build());
      if (task.getTaskToken().isEmpty()) {
        continue;
      }
      RespondWorkflowTaskCompletedRequest.Builder completion =
          RespondWorkflowTaskCompletedRequest.newBuilder()
              .setNamespace(namespace)
              .setTaskToken(task.getTaskToken());
      boolean cancelRequested = false;
      for (HistoryEvent event : task.getHistory().getEventsList()) {
        if (event.getEventType() == EventType.EVENT_TYPE_WORKFLOW_EXECUTION_CANCEL_REQUESTED) {
          cancelRequested = true;
        }
      }
      if (cancelRequested) {
        completion.addCommands(
            Command.newBuilder()
                .setCommandType(CommandType.COMMAND_TYPE_CANCEL_WORKFLOW_EXECUTION)
                .setCancelWorkflowExecutionCommandAttributes(
                    CancelWorkflowExecutionCommandAttributes.newBuilder()
                        .setDetails(
                            DefaultDataConverter.STANDARD_INSTANCE.toPayloads(details).get())));
      }
      service.blockingStub().respondWorkflowTaskCompleted(completion.build());
      if (cancelRequested) {
        return;
      }
    }
  }

  public static class TestParentWorkflowImpl implements TestWorkflow1 {
    @Override
    public String execute(String childTaskQueue) {
      ChildWorkflowStub child =
          Workflow.newUntypedChildWorkflowStub(
              "ExternallyCanceledChild",
              ChildWorkflowOptions.newBuilder()
                  .setTaskQueue(childTaskQueue)
                  .setCancellationType(ChildWorkflowCancellationType.WAIT_CANCELLATION_COMPLETED)
                  .build());
      @SuppressWarnings("unchecked")
      Promise<Void>[] result = new Promise[1];
      CancellationScope scope =
          Workflow.newCancellationScope(() -> result[0] = child.executeAsync(Void.class));
      scope.run();
      child.getExecution().get();
      scope.cancel();
      try {
        result[0].get();
        throw new IllegalStateException("The child should have been canceled.");
      } catch (ChildWorkflowFailure e) {
        return ((CanceledFailure) e.getCause()).getDetails().get(String.class);
      }
    }
  }
}
