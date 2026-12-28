package io.temporal.opentracing;

import static org.junit.Assert.assertEquals;

import io.opentracing.Scope;
import io.opentracing.mock.MockSpan;
import io.opentracing.mock.MockTracer;
import io.opentracing.tag.Tags;
import io.opentracing.util.ThreadLocalScopeManager;
import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import io.temporal.activity.ActivityOptions;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ApplicationFailure;
import io.temporal.opentracing.internal.ActionTypeAndNameSpanBuilderProvider;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.WorkerFactoryOptions;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;

public class CustomSpanNamingTest {
  private final MockTracer mockTracer =
      new MockTracer(new ThreadLocalScopeManager(), MockTracer.Propagator.TEXT_MAP);

  private final OpenTracingOptions OT_OPTIONS =
      OpenTracingOptions.newBuilder()
          .setSpanBuilderProvider(new TestSpanBuilderProvider())
          .setTracer(mockTracer)
          .build();

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowClientOptions(
              WorkflowClientOptions.newBuilder()
                  .setInterceptors(new OpenTracingClientInterceptor(OT_OPTIONS))
                  .validateAndBuildWithDefaults())
          .setWorkerFactoryOptions(
              WorkerFactoryOptions.newBuilder()
                  .setWorkerInterceptors(new OpenTracingWorkerInterceptor(OT_OPTIONS))
                  .validateAndBuildWithDefaults())
          .setWorkflowTypes(WorkflowImpl.class)
          .setActivityImplementations(new FailingActivityImpl())
          .build();

  @After
  public void tearDown() {
    mockTracer.reset();
  }

  @ActivityInterface
  public interface TestActivity {
    @ActivityMethod
    String activity(String input);
  }

  @WorkflowInterface
  public interface TestWorkflow {
    @WorkflowMethod
    String workflow(String input);
  }

  private static final AtomicInteger failureCounter = new AtomicInteger(1);

  public static class FailingActivityImpl implements TestActivity {
    @Override
    public String activity(String input) {
      int counter = failureCounter.getAndDecrement();
      if (counter > 0) {
        throw ApplicationFailure.newFailure("fail", "fail");
      } else {
        return "bar";
      }
    }
  }

  public static class WorkflowImpl implements TestWorkflow {
    private final TestActivity activity =
        Workflow.newActivityStub(
            TestActivity.class,
            ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofMinutes(1))
                .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(2).build())
                .validateAndBuildWithDefaults());

    @Override
    public String workflow(String input) {
      return activity.activity(input);
    }
  }

  private static class TestSpanBuilderProvider extends ActionTypeAndNameSpanBuilderProvider {

    @Override
    protected String getSpanName(SpanCreationContext context) {
      return context.getSpanOperationType().getDefaultPrefix();
    }

    @Override
    protected Map<String, String> getSpanTags(SpanCreationContext context) {
      Map<String, String> tags = new HashMap<>();
      tags.putAll(super.getSpanTags(context));
      tags.put("resource.name", context.getActionName());
      return tags;
    }
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testActivityFailureSpanStructure() {
    MockSpan span = mockTracer.buildSpan("ClientFunction").start();

    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    try (Scope scope = mockTracer.scopeManager().activate(span)) {
      TestWorkflow workflow =
          client.newWorkflowStub(
              TestWorkflow.class,
              WorkflowOptions.newBuilder()
                  .setTaskQueue(testWorkflowRule.getTaskQueue())
                  .validateBuildWithDefaults());
      assertEquals("bar", workflow.workflow("input"));
    } finally {
      span.finish();
    }

    OpenTracingSpansHelper spansHelper = new OpenTracingSpansHelper(mockTracer.finishedSpans());

    MockSpan clientSpan = spansHelper.getSpanByOperationName("ClientFunction");

    MockSpan workflowStartSpan = spansHelper.getByParentSpan(clientSpan).get(0);
    assertEquals(clientSpan.context().spanId(), workflowStartSpan.parentId());
    assertEquals("StartWorkflow", workflowStartSpan.operationName());
    assertEquals("TestWorkflow", workflowStartSpan.tags().get("resource.name"));

    MockSpan workflowRunSpan = spansHelper.getByParentSpan(workflowStartSpan).get(0);
    assertEquals(workflowStartSpan.context().spanId(), workflowRunSpan.parentId());
    assertEquals("RunWorkflow", workflowRunSpan.operationName());
    assertEquals("TestWorkflow", workflowRunSpan.tags().get("resource.name"));

    MockSpan activityStartSpan = spansHelper.getByParentSpan(workflowRunSpan).get(0);
    assertEquals(workflowRunSpan.context().spanId(), activityStartSpan.parentId());
    assertEquals("StartActivity", activityStartSpan.operationName());
    assertEquals("Activity", activityStartSpan.tags().get("resource.name"));

    List<MockSpan> activityRunSpans = spansHelper.getByParentSpan(activityStartSpan);

    MockSpan activityFailRunSpan = activityRunSpans.get(0);
    assertEquals(activityStartSpan.context().spanId(), activityFailRunSpan.parentId());
    assertEquals("RunActivity", activityFailRunSpan.operationName());
    assertEquals("Activity", activityFailRunSpan.tags().get("resource.name"));
    assertEquals(true, activityFailRunSpan.tags().get(Tags.ERROR.getKey()));

    MockSpan activitySuccessfulRunSpan = activityRunSpans.get(1);
    assertEquals(activityStartSpan.context().spanId(), activitySuccessfulRunSpan.parentId());
    assertEquals("RunActivity", activitySuccessfulRunSpan.operationName());
    assertEquals("Activity", activitySuccessfulRunSpan.tags().get("resource.name"));
  }

  public static class HistoryReplayFactory
      implements io.temporal.testing.internal.history.ReplayFactory {
    @Override public Session create() {
      io.opentracing.Tracer replayTracer = new io.opentracing.mock.MockTracer(
          new io.opentracing.util.ThreadLocalScopeManager(), io.opentracing.mock.MockTracer.Propagator.TEXT_MAP);
      io.temporal.opentracing.OpenTracingOptions replayOptions =
          io.temporal.opentracing.OpenTracingOptions.newBuilder().setTracer(replayTracer).setSpanBuilderProvider(new TestSpanBuilderProvider()).build();
      return io.temporal.testing.internal.history.ReplaySessions.withConfiguration(
          io.temporal.client.WorkflowClientOptions.newBuilder().setNamespace("UnitTest")
              .setInterceptors(new io.temporal.opentracing.OpenTracingClientInterceptor(replayOptions))
              .validateAndBuildWithDefaults(),
          io.temporal.worker.WorkerFactoryOptions.newBuilder()
              .setWorkerInterceptors(new io.temporal.opentracing.OpenTracingWorkerInterceptor(replayOptions))
              .validateAndBuildWithDefaults(),
          io.temporal.worker.WorkerOptions.getDefaultInstance(),
          io.temporal.worker.WorkflowImplementationOptions.getDefaultInstance(), WorkflowImpl.class);
    }
  }
}
