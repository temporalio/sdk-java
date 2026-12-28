package io.temporal.opentracing;

import static org.junit.Assert.assertEquals;

import io.nexusrpc.Operation;
import io.nexusrpc.Service;
import io.nexusrpc.handler.OperationHandler;
import io.nexusrpc.handler.OperationImpl;
import io.nexusrpc.handler.ServiceImpl;
import io.opentracing.Scope;
import io.opentracing.mock.MockSpan;
import io.opentracing.mock.MockTracer;
import io.opentracing.util.ThreadLocalScopeManager;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowOptions;
import io.temporal.nexus.Nexus;
import io.temporal.nexus.WorkflowRunOperation;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.WorkerFactoryOptions;
import io.temporal.workflow.*;
import java.time.Duration;
import java.util.List;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;

public class NexusOperationTest {

  private final MockTracer mockTracer =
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
          .setWorkflowTypes(WorkflowImpl.class, OtherWorkflowImpl.class)
          .setNexusServiceImplementation(new TestNexusServiceImpl())
          .build();

  @After
  public void tearDown() {
    mockTracer.reset();
  }

  @Service
  public interface TestNexusService {
    @Operation
    String operation(String input);
  }

  @ServiceImpl(service = TestNexusService.class)
  public class TestNexusServiceImpl {
    @OperationImpl
    public OperationHandler<String, String> operation() {
      return WorkflowRunOperation.fromWorkflowMethod(
          (context, details, input) ->
              Nexus.getOperationContext()
                      .getWorkflowClient()
                      .newWorkflowStub(
                          TestOtherWorkflow.class,
                          WorkflowOptions.newBuilder()
                              .setWorkflowId(details.getRequestId())
                              .build())
                  ::workflow);
    }
  }

  @WorkflowInterface
  public interface TestWorkflow {
    @WorkflowMethod
    String workflow(String input);
  }

  @WorkflowInterface
  public interface TestOtherWorkflow {
    @WorkflowMethod
    String workflow(String input);
  }

  public static class OtherWorkflowImpl implements TestOtherWorkflow {
    @Override
    public String workflow(String input) {
      Workflow.sleep(Duration.ofSeconds(1));
      return "Hello, " + input + "!";
    }
  }

  public static class WorkflowImpl implements TestWorkflow {
    private final TestNexusService nexusService =
        Workflow.newNexusServiceStub(
            TestNexusService.class,
            NexusServiceOptions.newBuilder()
                .setOperationOptions(
                    NexusOperationOptions.newBuilder()
                        .setScheduleToCloseTimeout(Duration.ofSeconds(10))
                        .build())
                .build());

    @Override
    public String workflow(String input) {
      return nexusService.operation(input);
    }
  }

  /*
   * We are checking that spans structure looks like this:
   * ClientFunction
   *       |
   *     child
   *       v
   * StartWorkflow:TestWorkflow  -follow>  RunWorkflow:TestWorkflow
   *                                                  |
   *                                                child
   *                                                  v
   *                                       StartNexusOperation:TestNexusService/operation -follow> RunNexusOperationHandler:TestNexusService/operation
   *                                                                                                                             |
   *                                                                                                                           child
   *                                                                                                                             v
   *                                                                                                                StartWorkflow:TestOtherWorkflow  -follow>  RunWorkflow:TestOtherWorkflow
   */
  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testNexusOperation() {
    MockSpan span = mockTracer.buildSpan("ClientFunction").start();

    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    try (Scope scope = mockTracer.scopeManager().activate(span)) {
      TestWorkflow workflow =
          client.newWorkflowStub(
              TestWorkflow.class,
              WorkflowOptions.newBuilder()
                  .setTaskQueue(testWorkflowRule.getTaskQueue())
                  .validateBuildWithDefaults());
      assertEquals("Hello, input!", workflow.workflow("input"));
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

    MockSpan executeNexusOperationSpan = spansHelper.getByParentSpan(workflowRunSpan).get(0);
    assertEquals(workflowRunSpan.context().spanId(), executeNexusOperationSpan.parentId());
    assertEquals(
        "StartNexusOperation:TestNexusService/operation",
        executeNexusOperationSpan.operationName());

    List<MockSpan> startNexusOperationSpans =
        spansHelper.getByParentSpan(executeNexusOperationSpan);

    MockSpan startNexusOperationSpan = startNexusOperationSpans.get(0);
    assertEquals(executeNexusOperationSpan.context().spanId(), startNexusOperationSpan.parentId());
    assertEquals(
        "RunStartNexusOperationHandler:TestNexusService/operation",
        startNexusOperationSpan.operationName());

    MockSpan startOtherWorkflowSpan = spansHelper.getByParentSpan(startNexusOperationSpan).get(0);
    assertEquals(startNexusOperationSpan.context().spanId(), startOtherWorkflowSpan.parentId());
    assertEquals("StartWorkflow:TestOtherWorkflow", startOtherWorkflowSpan.operationName());

    MockSpan otherWorkflowRunSpan = spansHelper.getByParentSpan(startOtherWorkflowSpan).get(0);
    assertEquals(startOtherWorkflowSpan.context().spanId(), otherWorkflowRunSpan.parentId());
    assertEquals("RunWorkflow:TestOtherWorkflow", otherWorkflowRunSpan.operationName());
  }

  public static class HistoryReplayFactory
      implements io.temporal.testing.internal.history.ReplayFactory.WithNexusEndpoint {
    @Override public Session create(String endpoint) {
      io.opentracing.Tracer replayTracer = new io.opentracing.mock.MockTracer(
          new io.opentracing.util.ThreadLocalScopeManager(), io.opentracing.mock.MockTracer.Propagator.TEXT_MAP);
      io.temporal.workflow.NexusServiceOptions nexusOptions =
          io.temporal.workflow.NexusServiceOptions.newBuilder().setEndpoint(endpoint).build();
      io.temporal.opentracing.OpenTracingOptions replayOptions =
          io.temporal.opentracing.OpenTracingOptions.newBuilder().setTracer(replayTracer).build();
      return io.temporal.testing.internal.history.ReplaySessions.withConfiguration(
          io.temporal.client.WorkflowClientOptions.newBuilder().setNamespace("UnitTest")
              .setInterceptors(new io.temporal.opentracing.OpenTracingClientInterceptor(replayOptions))
              .validateAndBuildWithDefaults(),
          io.temporal.worker.WorkerFactoryOptions.newBuilder()
              .setWorkerInterceptors(new io.temporal.opentracing.OpenTracingWorkerInterceptor(replayOptions))
              .validateAndBuildWithDefaults(),
          io.temporal.worker.WorkerOptions.getDefaultInstance(),
          io.temporal.worker.WorkflowImplementationOptions.newBuilder()
              .setDefaultNexusServiceOptions(nexusOptions)
              .setNexusServiceOptions(java.util.Collections.singletonMap("TestNexusService", nexusOptions)).build(), WorkflowImpl.class, OtherWorkflowImpl.class);
    }
  }
}
