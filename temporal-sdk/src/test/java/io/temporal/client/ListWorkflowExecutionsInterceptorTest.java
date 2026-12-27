package io.temporal.client;

import static io.temporal.testUtils.Eventually.assertEventually;
import static org.junit.Assert.assertEquals;
import static org.junit.Assume.assumeTrue;

import io.temporal.common.interceptors.WorkflowClientCallsInterceptor;
import io.temporal.common.interceptors.WorkflowClientCallsInterceptorBase;
import io.temporal.common.interceptors.WorkflowClientInterceptorBase;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.shared.TestWorkflows;
import java.time.Duration;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;

public class ListWorkflowExecutionsInterceptorTest {
  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(TestWorkflows.DoNothingNoArgsWorkflow.class)
          .build();

  @Test
  public void listExecutions_isIntercepted() {
    assumeTrue(
        "Test Server doesn't support listWorkflowExecutions endpoint yet",
        SDKTestWorkflowRule.useExternalService);

    AtomicInteger intercepted = new AtomicInteger();
    WorkflowClient workflowClient =
        newClientWithInterceptor(
            next ->
                new WorkflowClientCallsInterceptorBase(next) {
                  @Override
                  public ListWorkflowExecutionsOutput listWorkflowExecutions(
                      ListWorkflowExecutionsInput input) {
                    intercepted.incrementAndGet();
                    return super.listWorkflowExecutions(input);
                  }
                });

    workflowClient.listExecutions("TaskQueue='" + testWorkflowRule.getTaskQueue() + "'");
    assertEquals(1, intercepted.get());
  }

  @Test
  public void listExecutions_usesQueryFromInterceptor() {
    assumeTrue(
        "Test Server doesn't support listWorkflowExecutions endpoint yet",
        SDKTestWorkflowRule.useExternalService);

    String workflowId =
        WorkflowStub.fromTyped(testWorkflowRule.newWorkflowStub(TestWorkflows.NoArgsWorkflow.class))
            .start()
            .getWorkflowId();
    String interceptorQuery = "WorkflowId='" + workflowId + "'";
    // Matches nothing, so any execution listed comes from interceptorQuery.
    String callerQuery = "WorkflowId='" + UUID.randomUUID() + "'";
    WorkflowClient workflowClient =
        newClientWithInterceptor(
            next ->
                new WorkflowClientCallsInterceptorBase(next) {
                  // Replaces the caller's query with one that matches the started workflow.
                  @Override
                  public ListWorkflowExecutionsOutput listWorkflowExecutions(
                      ListWorkflowExecutionsInput input) {
                    return super.listWorkflowExecutions(
                        new ListWorkflowExecutionsInput(interceptorQuery, input.getPageSize()));
                  }
                });

    assertEventually(
        Duration.ofSeconds(10),
        () ->
            assertEquals(
                Collections.singletonList(workflowId),
                workflowClient
                    .listExecutions(callerQuery)
                    .map(execution -> execution.getExecution().getWorkflowId())
                    .collect(Collectors.toList())));
  }

  private WorkflowClient newClientWithInterceptor(
      Function<WorkflowClientCallsInterceptor, WorkflowClientCallsInterceptor> callsInterceptor) {
    return WorkflowClient.newInstance(
        testWorkflowRule.getWorkflowServiceStubs(),
        WorkflowClientOptions.newBuilder(testWorkflowRule.getWorkflowClient().getOptions())
            .setInterceptors(
                new WorkflowClientInterceptorBase() {
                  @Override
                  public WorkflowClientCallsInterceptor workflowClientCallsInterceptor(
                      WorkflowClientCallsInterceptor next) {
                    return callsInterceptor.apply(next);
                  }
                })
            .validateAndBuildWithDefaults());
  }
}
