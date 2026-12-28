package io.temporal.opentracing;

import static org.junit.Assert.*;

import io.opentracing.Scope;
import io.opentracing.Span;
import io.opentracing.mock.MockSpan;
import io.opentracing.mock.MockTracer;
import io.opentracing.util.ThreadLocalScopeManager;
import io.temporal.client.*;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.WorkerFactoryOptions;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.util.Collections;
import java.util.List;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;

public class SignalWithStartTest {

  private static final MockTracer mockTracer =
      new MockTracer(new ThreadLocalScopeManager(), MockTracer.Propagator.TEXT_MAP);

  private final OpenTracingOptions OT_OPTIONS =
      OpenTracingOptions.newBuilder().setTracer(mockTracer).setEncodeHeaders(true).build();

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowClientOptions(
              WorkflowClientOptions.newBuilder()
                  .setDataConverter(
                      new CodecDataConverter(
                          DefaultDataConverter.STANDARD_INSTANCE,
                          Collections.singletonList(new HeaderCodecTest.CountingCodec())))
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
    String workflow(String input);

    @SignalMethod
    void signal(String signal);
  }

  public static class WorkflowImpl implements TestWorkflow {

    private String signal;

    @Override
    public String workflow(String input) {
      return signal;
    }

    @Override
    public void signal(String signal) {
      this.signal = signal;
    }
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void signalWithStart() {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    TestWorkflow workflow =
        client.newWorkflowStub(
            TestWorkflow.class,
            WorkflowOptions.newBuilder()
                .setTaskQueue(testWorkflowRule.getTaskQueue())
                .validateBuildWithDefaults());

    Span span = mockTracer.buildSpan("ClientFunction").start();

    try (Scope scope = mockTracer.scopeManager().activate(span)) {
      BatchRequest batchRequest = client.newSignalWithStartRequest();
      batchRequest.add(workflow::workflow, "input");
      batchRequest.add(workflow::signal, "signal");
      client.signalWithStart(batchRequest);
    } finally {
      span.finish();
    }

    // wait for the workflow completion
    WorkflowStub.fromTyped(workflow).getResult(String.class);

    OpenTracingSpansHelper spansHelper = new OpenTracingSpansHelper(mockTracer.finishedSpans());

    MockSpan clientSpan = spansHelper.getSpanByOperationName("ClientFunction");

    MockSpan workflowStartSpan = spansHelper.getByParentSpan(clientSpan).get(0);
    assertEquals(clientSpan.context().spanId(), workflowStartSpan.parentId());
    assertEquals("SignalWithStartWorkflow:TestWorkflow", workflowStartSpan.operationName());

    if (SDKTestWorkflowRule.useExternalService) {
      List<MockSpan> workflowSpans = spansHelper.getByParentSpan(workflowStartSpan);
      assertEquals(2, workflowSpans.size());

      MockSpan workflowSignalSpan = workflowSpans.get(0);
      assertEquals(workflowStartSpan.context().spanId(), workflowSignalSpan.parentId());
      assertEquals("HandleSignal:signal", workflowSignalSpan.operationName());

      MockSpan workflowRunSpan = workflowSpans.get(1);
      assertEquals(workflowStartSpan.context().spanId(), workflowRunSpan.parentId());
      assertEquals("RunWorkflow:TestWorkflow", workflowRunSpan.operationName());
    } else {
      List<MockSpan> workflowRunSpans = spansHelper.getByParentSpan(workflowStartSpan);
      assertEquals(1, workflowRunSpans.size());

      MockSpan workflowRunSpan = workflowRunSpans.get(0);
      assertEquals(workflowStartSpan.context().spanId(), workflowRunSpan.parentId());
      assertEquals("RunWorkflow:TestWorkflow", workflowRunSpan.operationName());
    }
  }

  public static class HistoryReplayFactory implements io.temporal.testing.internal.history.ReplayFactory {
    @Override public Session create() {
      mockTracer.reset();
      io.opentracing.Tracer replayTracer = mockTracer;
      OpenTracingOptions replayOptions = OpenTracingOptions.newBuilder()
          .setTracer(replayTracer).setEncodeHeaders(true).build();
      return io.temporal.testing.internal.history.ReplaySessions.withConfiguration(
          io.temporal.client.WorkflowClientOptions.newBuilder().setNamespace("UnitTest")
          .setDataConverter(new io.temporal.common.converter.CodecDataConverter(
              io.temporal.common.converter.DefaultDataConverter.STANDARD_INSTANCE,
              java.util.Collections.singletonList(new HeaderCodecTest.CountingCodec())))
              .setInterceptors(new io.temporal.opentracing.OpenTracingClientInterceptor(replayOptions)).validateAndBuildWithDefaults(),
          io.temporal.worker.WorkerFactoryOptions.newBuilder()
              .setWorkerInterceptors(new io.temporal.opentracing.OpenTracingWorkerInterceptor(replayOptions)).validateAndBuildWithDefaults(),
          io.temporal.worker.WorkerOptions.getDefaultInstance(),
          io.temporal.worker.WorkflowImplementationOptions.getDefaultInstance(),
          WorkflowImpl.class);
    }
  }
}
