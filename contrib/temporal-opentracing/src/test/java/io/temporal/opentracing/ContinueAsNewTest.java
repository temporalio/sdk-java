package io.temporal.opentracing;

import static org.junit.Assert.*;
import static org.junit.Assert.assertEquals;

import io.opentracing.Scope;
import io.opentracing.Span;
import io.opentracing.mock.MockSpan;
import io.opentracing.mock.MockTracer;
import io.opentracing.util.ThreadLocalScopeManager;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.WorkerFactoryOptions;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;

public class ContinueAsNewTest {

  private static final String BAGGAGE_ITEM_KEY = "baggage-item-key";

  private static final MockTracer mockTracer =
      new MockTracer(new ThreadLocalScopeManager(), MockTracer.Propagator.TEXT_MAP);

  private final OpenTracingOptions OT_OPTIONS =
      OpenTracingOptions.newBuilder().setTracer(mockTracer).build();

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
          .build();

  @After
  public void tearDown() {
    mockTracer.reset();
  }

  @WorkflowInterface
  public interface TestWorkflow {
    @WorkflowMethod
    String workflow(String input, boolean continueAsNew);
  }

  public static class WorkflowImpl implements TestWorkflow {
    @Override
    public String workflow(String input, boolean continueAsNew) {
      Span activeSpan = mockTracer.scopeManager().activeSpan();

      MockSpan mockSpan = (MockSpan) activeSpan;
      assertNotNull(activeSpan);
      assertNotEquals(0, mockSpan.parentId());

      if (continueAsNew) {
        Workflow.continueAsNew(input);
      }
      return activeSpan.getBaggageItem(BAGGAGE_ITEM_KEY);
    }
  }

  /*
   * We are checking that spans structure looks like this:
   * ClientFunction
   *       |
   *     child
   *       v
   * StartWorkflow:TestWorkflow
   *       |
   *       ↳ follow>  RunWorkflow:TestWorkflow
   *                             |
   *                             ↳ -follow> StartContinueAsNewWorkflow:TestWorkflow  -follow> RunWorkflow:TestWorkflow
   */
  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void continueAsNewCorrectSpanStructureAndBaggagePropagation() {
    Span span = mockTracer.buildSpan("ClientFunction").start();

    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    try (Scope scope = mockTracer.scopeManager().activate(span)) {
      Span activeSpan = mockTracer.scopeManager().activeSpan();
      final String BAGGAGE_ITEM_VALUE = "baggage-item-value";
      activeSpan.setBaggageItem(BAGGAGE_ITEM_KEY, BAGGAGE_ITEM_VALUE);

      TestWorkflow workflow =
          client.newWorkflowStub(
              TestWorkflow.class,
              WorkflowOptions.newBuilder()
                  .setTaskQueue(testWorkflowRule.getTaskQueue())
                  .validateBuildWithDefaults());
      assertEquals(
          "Baggage item should be propagated all the way down continue-as-new chain",
          BAGGAGE_ITEM_VALUE,
          workflow.workflow("input", true));
    } finally {
      span.finish();
    }

    OpenTracingSpansHelper spansHelper = new OpenTracingSpansHelper(mockTracer.finishedSpans());

    MockSpan clientSpan = spansHelper.getSpanByOperationName("ClientFunction");

    MockSpan workflowStartSpan = spansHelper.getByParentSpan(clientSpan).get(0);
    assertEquals(clientSpan.context().spanId(), workflowStartSpan.parentId());
    assertEquals("StartWorkflow:TestWorkflow", workflowStartSpan.operationName());

    MockSpan workflowRunSpan = spansHelper.getByParentSpan(workflowStartSpan).get(0);
    assertEquals(workflowStartSpan.context().spanId(), workflowRunSpan.parentId());
    assertEquals("RunWorkflow:TestWorkflow", workflowRunSpan.operationName());

    MockSpan continueAsNewStartSpan = spansHelper.getByParentSpan(workflowRunSpan).get(0);
    assertEquals(workflowRunSpan.context().spanId(), continueAsNewStartSpan.parentId());
    assertEquals("StartContinueAsNewWorkflow:TestWorkflow", continueAsNewStartSpan.operationName());

    MockSpan continueAsNewRunSpan = spansHelper.getByParentSpan(continueAsNewStartSpan).get(0);
    assertEquals(continueAsNewStartSpan.context().spanId(), continueAsNewRunSpan.parentId());
    assertEquals("RunWorkflow:TestWorkflow", continueAsNewRunSpan.operationName());
  }

  public static class HistoryReplayFactory implements io.temporal.testing.internal.history.ReplayFactory {
    @Override public Session create() {
      mockTracer.reset();
      io.opentracing.Tracer replayTracer = mockTracer;
      OpenTracingOptions replayOptions = OpenTracingOptions.newBuilder()
          .setTracer(replayTracer).build();
      return io.temporal.testing.internal.history.ReplaySessions.withConfiguration(
          io.temporal.client.WorkflowClientOptions.newBuilder().setNamespace("UnitTest")
              .setInterceptors(new io.temporal.opentracing.OpenTracingClientInterceptor(replayOptions)).validateAndBuildWithDefaults(),
          io.temporal.worker.WorkerFactoryOptions.newBuilder()
              .setWorkerInterceptors(new io.temporal.opentracing.OpenTracingWorkerInterceptor(replayOptions)).validateAndBuildWithDefaults(),
          io.temporal.worker.WorkerOptions.getDefaultInstance(),
          io.temporal.worker.WorkflowImplementationOptions.getDefaultInstance(),
          WorkflowImpl.class);
    }
  }
}
