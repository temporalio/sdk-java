package io.temporal.testserver.functional;

import static io.temporal.api.enums.v1.UpdateWorkflowExecutionLifecycleStage.UPDATE_WORKFLOW_EXECUTION_LIFECYCLE_STAGE_ADMITTED;
import static org.junit.Assert.*;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.common.v1.WorkflowType;
import io.temporal.api.enums.v1.TaskQueueKind;
import io.temporal.api.enums.v1.UpdateWorkflowExecutionLifecycleStage;
import io.temporal.api.enums.v1.WorkflowIdConflictPolicy;
import io.temporal.api.errordetails.v1.MultiOperationExecutionFailure;
import io.temporal.api.taskqueue.v1.TaskQueue;
import io.temporal.api.update.v1.Input;
import io.temporal.api.update.v1.Meta;
import io.temporal.api.update.v1.Request;
import io.temporal.api.update.v1.WaitPolicy;
import io.temporal.api.workflowservice.v1.*;
import io.temporal.client.*;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.serviceclient.StatusUtils;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.testserver.functional.common.TestWorkflows;
import io.temporal.workflow.*;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.Rule;
import org.junit.Test;

public class MultiOperationTest {
  private static final String WORKFLOW_TYPE = "WorkflowWithUpdate";

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder().setWorkflowTypes(UpdateWorkflowImpl.class).build();

  @Test
  public void startAndUpdate() throws ExecutionException, InterruptedException {
    WorkflowClient workflowClient = testWorkflowRule.getWorkflowClient();
    WorkflowOptions options =
        WorkflowOptions.newBuilder()
            .setWorkflowIdConflictPolicy(WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_FAIL)
            .setTaskQueue(testWorkflowRule.getTaskQueue())
            .setWorkflowId(UUID.randomUUID().toString())
            .build();
    TestWorkflows.WorkflowWithUpdate workflow =
        workflowClient.newWorkflowStub(TestWorkflows.WorkflowWithUpdate.class, options);
    WithStartWorkflowOperation<String> startOp =
        new WithStartWorkflowOperation<>(workflow::execute);
    WorkflowUpdateHandle<Void> updHandle =
        WorkflowClient.startUpdateWithStart(
            workflow::update,
            TestWorkflows.UpdateType.COMPLETE,
            UpdateOptions.<Void>newBuilder().setWaitForStage(WorkflowUpdateStage.COMPLETED).build(),
            startOp);
    assertNull(updHandle.getResultAsync().get());
  }

  @Test(timeout = 21000) // server timeout is 10s (test server) or 20s (real server)
  public void receiveResponseAfterTimeout() {
    String workflowId = UUID.randomUUID().toString();

    // shut down worker to force server timeout
    testWorkflowRule.getTestEnvironment().shutdownNow();
    testWorkflowRule.getTestEnvironment().awaitTermination(5, TimeUnit.SECONDS);

    ExecuteMultiOperationResponse response =
        executeMultiOperation(
            (builder) ->
                builder
                    .addOperations(
                        ExecuteMultiOperationRequest.Operation.newBuilder()
                            .setStartWorkflow(validStartRequest(workflowId)))
                    .addOperations(
                        ExecuteMultiOperationRequest.Operation.newBuilder()
                            .setUpdateWorkflow(validUpdateRequest(workflowId))));

    assertTrue(response.getResponses(0).getStartWorkflow().getStarted());
    assertEquals(
        UPDATE_WORKFLOW_EXECUTION_LIFECYCLE_STAGE_ADMITTED,
        response.getResponses(1).getUpdateWorkflow().getStage());
  }

  @Test
  public void resendWithSameStartRequestIdReturnsUpdateState() {
    String workflowId = UUID.randomUUID().toString();
    StartWorkflowExecutionRequest.Builder startRequest =
        validStartRequest(workflowId)
            .setWorkflowIdConflictPolicy(
                WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING);
    UpdateWorkflowExecutionRequest.Builder updateRequest = validUpdateRequest(workflowId);

    ExecuteMultiOperationResponse first =
        executeMultiOperation(
            (builder) ->
                builder
                    .addOperations(
                        ExecuteMultiOperationRequest.Operation.newBuilder()
                            .setStartWorkflow(startRequest))
                    .addOperations(
                        ExecuteMultiOperationRequest.Operation.newBuilder()
                            .setUpdateWorkflow(updateRequest)));
    assertTrue(first.getResponses(0).getStartWorkflow().getStarted());

    ExecuteMultiOperationResponse second =
        executeMultiOperation(
            (builder) ->
                builder
                    .addOperations(
                        ExecuteMultiOperationRequest.Operation.newBuilder()
                            .setStartWorkflow(startRequest))
                    .addOperations(
                        ExecuteMultiOperationRequest.Operation.newBuilder()
                            .setUpdateWorkflow(updateRequest)));

    assertFalse(second.getResponses(0).getStartWorkflow().getStarted());
    assertEquals(
        first.getResponses(0).getStartWorkflow().getRunId(),
        second.getResponses(0).getStartWorkflow().getRunId());
    assertEquals(
        first.getResponses(1).getUpdateWorkflow().getUpdateRef(),
        second.getResponses(1).getUpdateWorkflow().getUpdateRef());
    assertEquals(
        UpdateWorkflowExecutionLifecycleStage.UPDATE_WORKFLOW_EXECUTION_LIFECYCLE_STAGE_COMPLETED,
        second.getResponses(1).getUpdateWorkflow().getStage());
  }

  @Test
  public void resendWithSameStartRequestIdAfterWorkflowCompleted() {
    String workflowId = UUID.randomUUID().toString();
    StartWorkflowExecutionRequest.Builder startRequest =
        validStartRequest(workflowId)
            .setWorkflowIdConflictPolicy(
                WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING);
    UpdateWorkflowExecutionRequest.Builder updateRequest = validUpdateRequest(workflowId);
    updateRequest
        .getRequestBuilder()
        .getInputBuilder()
        .setArgs(
            DefaultDataConverter.newDefaultInstance()
                .toPayloads(TestWorkflows.UpdateType.FINISH_WORKFLOW)
                .get());

    Consumer<ExecuteMultiOperationRequest.Builder> apply =
        (builder) ->
            builder
                .addOperations(
                    ExecuteMultiOperationRequest.Operation.newBuilder()
                        .setStartWorkflow(startRequest))
                .addOperations(
                    ExecuteMultiOperationRequest.Operation.newBuilder()
                        .setUpdateWorkflow(updateRequest));
    ExecuteMultiOperationResponse first = executeMultiOperation(apply);
    testWorkflowRule.getWorkflowClient().newUntypedWorkflowStub(workflowId).getResult(Void.class);

    ExecuteMultiOperationResponse resend = executeMultiOperation(apply);

    assertFalse(resend.getResponses(0).getStartWorkflow().getStarted());
    assertEquals(
        first.getResponses(0).getStartWorkflow().getRunId(),
        resend.getResponses(0).getStartWorkflow().getRunId());
    assertEquals(
        UpdateWorkflowExecutionLifecycleStage.UPDATE_WORKFLOW_EXECUTION_LIFECYCLE_STAGE_COMPLETED,
        resend.getResponses(1).getUpdateWorkflow().getStage());
  }

  @Test
  public void failWhenStartOperationIsInvalid() {
    String workflowId = UUID.randomUUID().toString();

    // general start workflow validation
    StatusRuntimeException exception =
        assertThrows(
            StatusRuntimeException.class,
            () ->
                executeMultiOperation(
                    (builder) -> {
                      TaskQueue.Builder invalidTaskQueue = TaskQueue.newBuilder();
                      builder
                          .addOperations(
                              ExecuteMultiOperationRequest.Operation.newBuilder()
                                  .setStartWorkflow(
                                      validStartRequest(workflowId).setTaskQueue(invalidTaskQueue)))
                          .addOperations(
                              ExecuteMultiOperationRequest.Operation.newBuilder()
                                  .setUpdateWorkflow(validUpdateRequest(workflowId)));
                    }));
    MultiOperationExecutionFailure failure =
        StatusUtils.getFailure(exception, MultiOperationExecutionFailure.class);
    assertEquals(2, failure.getStatusesCount());
    assertEquals(Status.INVALID_ARGUMENT.getCode().value(), failure.getStatuses(0).getCode());
    assertEquals("Operation was aborted.", failure.getStatuses(1).getMessage());

    // unique to MultiOperation: invalid CronSchedule option
    exception =
        assertThrows(
            StatusRuntimeException.class,
            () ->
                executeMultiOperation(
                    (builder) ->
                        builder
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setStartWorkflow(
                                        validStartRequest(workflowId)
                                            .setCronSchedule("0 */12 * * *")))
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setUpdateWorkflow(validUpdateRequest(workflowId)))));
    failure = StatusUtils.getFailure(exception, MultiOperationExecutionFailure.class);
    assertEquals(2, failure.getStatusesCount());
    assertEquals(Status.INVALID_ARGUMENT.getCode().value(), failure.getStatuses(0).getCode());
    assertEquals("Operation was aborted.", failure.getStatuses(1).getMessage());

    // unique to MultiOperation: invalid RequestEagerExecution option
    exception =
        assertThrows(
            StatusRuntimeException.class,
            () ->
                executeMultiOperation(
                    (builder) ->
                        builder
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setStartWorkflow(
                                        validStartRequest(workflowId)
                                            .setRequestEagerExecution(true)))
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setUpdateWorkflow(validUpdateRequest(workflowId)))));
    failure = StatusUtils.getFailure(exception, MultiOperationExecutionFailure.class);
    assertEquals(2, failure.getStatusesCount());
    assertEquals(Status.INVALID_ARGUMENT.getCode().value(), failure.getStatuses(0).getCode());
    assertEquals("Operation was aborted.", failure.getStatuses(1).getMessage());

    // unique to MultiOperation: invalid WorkflowStartDelay option
    exception =
        assertThrows(
            StatusRuntimeException.class,
            () ->
                executeMultiOperation(
                    (builder) ->
                        builder
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setStartWorkflow(
                                        validStartRequest(workflowId)
                                            .setWorkflowStartDelay(
                                                com.google.protobuf.Duration.newBuilder()
                                                    .setSeconds(1))))
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setUpdateWorkflow(validUpdateRequest(workflowId)))));
    failure = StatusUtils.getFailure(exception, MultiOperationExecutionFailure.class);
    assertEquals(2, failure.getStatusesCount());
    assertEquals(Status.INVALID_ARGUMENT.getCode().value(), failure.getStatuses(0).getCode());
    assertEquals("Operation was aborted.", failure.getStatuses(1).getMessage());
  }

  @Test
  public void failWhenUpdateOperationIsInvalid() {
    String workflowId = UUID.randomUUID().toString();

    // general update workflow validation
    StatusRuntimeException exception =
        assertThrows(
            StatusRuntimeException.class,
            () -> {
              executeMultiOperation(
                  (builder) -> {
                    WaitPolicy.Builder invalidWaitPolicy =
                        WaitPolicy.newBuilder()
                            .setLifecycleStage(UPDATE_WORKFLOW_EXECUTION_LIFECYCLE_STAGE_ADMITTED);
                    builder
                        .addOperations(
                            ExecuteMultiOperationRequest.Operation.newBuilder()
                                .setStartWorkflow(validStartRequest(workflowId)))
                        .addOperations(
                            ExecuteMultiOperationRequest.Operation.newBuilder()
                                .setUpdateWorkflow(
                                    validUpdateRequest(workflowId)
                                        .setWaitPolicy(invalidWaitPolicy)));
                  });
            });
    MultiOperationExecutionFailure failure =
        StatusUtils.getFailure(exception, MultiOperationExecutionFailure.class);
    assertEquals(2, failure.getStatusesCount());
    assertEquals("Operation was aborted.", failure.getStatuses(0).getMessage());
    assertEquals(Status.PERMISSION_DENIED.getCode().value(), failure.getStatuses(1).getCode());

    // unique to MultiOperation: invalid RunId option
    exception =
        assertThrows(
            StatusRuntimeException.class,
            () ->
                executeMultiOperation(
                    (builder) ->
                        builder
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setStartWorkflow(validStartRequest(workflowId)))
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setUpdateWorkflow(
                                        validUpdateRequest(workflowId)
                                            .setWorkflowExecution(
                                                WorkflowExecution.newBuilder()
                                                    .setWorkflowId(workflowId)
                                                    .setRunId("RUN_ID"))))));
    failure = StatusUtils.getFailure(exception, MultiOperationExecutionFailure.class);
    assertEquals(2, failure.getStatusesCount());
    assertEquals("Operation was aborted.", failure.getStatuses(0).getMessage());
    assertEquals(Status.INVALID_ARGUMENT.getCode().value(), failure.getStatuses(1).getCode());

    // unique to MultiOperation: invalid FirstExecutionRunId option
    exception =
        assertThrows(
            StatusRuntimeException.class,
            () ->
                executeMultiOperation(
                    (builder) ->
                        builder
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setStartWorkflow(validStartRequest(workflowId)))
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setUpdateWorkflow(
                                        validUpdateRequest(workflowId)
                                            .setFirstExecutionRunId("RUN_ID")))));
    failure = StatusUtils.getFailure(exception, MultiOperationExecutionFailure.class);
    assertEquals(2, failure.getStatusesCount());
    assertEquals("Operation was aborted.", failure.getStatuses(0).getMessage());
    assertEquals(Status.INVALID_ARGUMENT.getCode().value(), failure.getStatuses(1).getCode());
  }

  @Test
  public void failWhenMultiOperationWorkflowIDsNotMatching() {
    String workflowId = UUID.randomUUID().toString();
    StatusRuntimeException exception =
        assertThrows(
            StatusRuntimeException.class,
            () ->
                executeMultiOperation(
                    (builder) ->
                        builder
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setStartWorkflow(
                                        validStartRequest(workflowId).setWorkflowId("A")))
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setUpdateWorkflow(
                                        validUpdateRequest(workflowId)
                                            .setWorkflowExecution(
                                                WorkflowExecution.newBuilder()
                                                    .setWorkflowId("Z"))))));
    MultiOperationExecutionFailure failure =
        StatusUtils.getFailure(exception, MultiOperationExecutionFailure.class);
    assertEquals(2, failure.getStatusesCount());
    assertEquals("Operation was aborted.", failure.getStatuses(0).getMessage());
    assertEquals(Status.INVALID_ARGUMENT.getCode().value(), failure.getStatuses(1).getCode());
  }

  @Test
  public void failWhenMultiOperationListIsInvalid() {
    // empty operations
    StatusRuntimeException exception =
        assertThrows(StatusRuntimeException.class, () -> executeMultiOperation((builder) -> {}));
    assertEquals(
        "INVALID_ARGUMENT: Operations have to be exactly [Start, Update].", exception.getMessage());

    // too many operations
    exception =
        assertThrows(
            StatusRuntimeException.class,
            () ->
                executeMultiOperation(
                    (builder) ->
                        builder
                            .addOperations(ExecuteMultiOperationRequest.Operation.newBuilder())
                            .addOperations(ExecuteMultiOperationRequest.Operation.newBuilder())
                            .addOperations(ExecuteMultiOperationRequest.Operation.newBuilder())));
    assertEquals(
        "INVALID_ARGUMENT: Operations have to be exactly [Start, Update].", exception.getMessage());

    // too few operations
    exception =
        assertThrows(
            StatusRuntimeException.class,
            () ->
                executeMultiOperation(
                    (builder) ->
                        builder.addOperations(
                            ExecuteMultiOperationRequest.Operation.newBuilder())));
    assertEquals(
        "INVALID_ARGUMENT: Operations have to be exactly [Start, Update].", exception.getMessage());

    // two undefined operations
    exception =
        assertThrows(
            StatusRuntimeException.class,
            () ->
                executeMultiOperation(
                    (builder) ->
                        builder
                            .addOperations(ExecuteMultiOperationRequest.Operation.newBuilder())
                            .addOperations(ExecuteMultiOperationRequest.Operation.newBuilder())));
    assertEquals(
        "INVALID_ARGUMENT: Operations have to be exactly [Start, Update].", exception.getMessage());

    // two update operations
    exception =
        assertThrows(
            StatusRuntimeException.class,
            () ->
                executeMultiOperation(
                    (builder) ->
                        builder
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setUpdateWorkflow(UpdateWorkflowExecutionRequest.newBuilder()))
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setUpdateWorkflow(
                                        UpdateWorkflowExecutionRequest.newBuilder()))));
    assertEquals(
        "INVALID_ARGUMENT: Operations have to be exactly [Start, Update].", exception.getMessage());

    // two start operations
    exception =
        assertThrows(
            StatusRuntimeException.class,
            () ->
                executeMultiOperation(
                    (builder) ->
                        builder
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setStartWorkflow(StartWorkflowExecutionRequest.newBuilder()))
                            .addOperations(
                                ExecuteMultiOperationRequest.Operation.newBuilder()
                                    .setStartWorkflow(
                                        StartWorkflowExecutionRequest.newBuilder()))));
    assertEquals(
        "INVALID_ARGUMENT: Operations have to be exactly [Start, Update].", exception.getMessage());
  }

  private ExecuteMultiOperationResponse executeMultiOperation(
      Consumer<ExecuteMultiOperationRequest.Builder> apply) {
    ExecuteMultiOperationRequest.Builder builder =
        ExecuteMultiOperationRequest.newBuilder().setNamespace(getNamespace());
    apply.accept(builder);
    return testWorkflowRule
        .getWorkflowClient()
        .getWorkflowServiceStubs()
        .blockingStub()
        .executeMultiOperation(builder.build());
  }

  private StartWorkflowExecutionRequest.Builder validStartRequest(String workflowId) {
    return StartWorkflowExecutionRequest.newBuilder()
        .setNamespace(getNamespace())
        .setWorkflowType(WorkflowType.newBuilder().setName(WORKFLOW_TYPE))
        .setTaskQueue(
            TaskQueue.newBuilder()
                .setName(testWorkflowRule.getTaskQueue())
                .setKind(TaskQueueKind.TASK_QUEUE_KIND_NORMAL))
        .setRequestId(UUID.randomUUID().toString())
        .setWorkflowId(workflowId);
  }

  private UpdateWorkflowExecutionRequest.Builder validUpdateRequest(String workflowId) {
    return UpdateWorkflowExecutionRequest.newBuilder()
        .setNamespace(getNamespace())
        .setRequest(
            Request.newBuilder()
                .setInput(
                    Input.newBuilder()
                        .setName("update")
                        .setArgs(
                            DefaultDataConverter.newDefaultInstance()
                                .toPayloads(TestWorkflows.UpdateType.COMPLETE)
                                .get())
                        .build())
                .setMeta(Meta.newBuilder().setUpdateId(UUID.randomUUID().toString()).build()))
        .setWaitPolicy(
            WaitPolicy.newBuilder()
                .setLifecycleStage(
                    UpdateWorkflowExecutionLifecycleStage
                        .UPDATE_WORKFLOW_EXECUTION_LIFECYCLE_STAGE_COMPLETED)
                .build())
        .setWorkflowExecution(WorkflowExecution.newBuilder().setWorkflowId(workflowId).build());
  }

  private String getNamespace() {
    return testWorkflowRule.getWorkflowClient().getOptions().getNamespace();
  }

  public static class UpdateWorkflowImpl implements TestWorkflows.WorkflowWithUpdate {
    boolean unblock = false;

    @Override
    public void execute() {
      // wait forever to keep it in running state
      Workflow.await(() -> unblock);
    }

    @Override
    public void update(TestWorkflows.UpdateType type) {
      if (type == TestWorkflows.UpdateType.DELAYED_COMPLETE) {
        Workflow.sleep(Duration.ofSeconds(1));
      } else if (type == TestWorkflows.UpdateType.BLOCK) {
        Workflow.await(() -> false);
      } else if (type == TestWorkflows.UpdateType.FINISH_WORKFLOW) {
        unblock = true;
      }
    }

    @Override
    public void updateValidator(TestWorkflows.UpdateType type) {
      if (type == TestWorkflows.UpdateType.REJECT) {
        throw new IllegalArgumentException("REJECT");
      }
    }

    @Override
    public void signal() {
      unblock = true;
    }
  }
}
