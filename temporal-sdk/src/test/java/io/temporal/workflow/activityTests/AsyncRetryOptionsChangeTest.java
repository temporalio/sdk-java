package io.temporal.workflow.activityTests;

import io.temporal.client.WorkflowException;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ApplicationFailure;
import io.temporal.internal.sync.DeterministicRunnerTest;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.WorkflowImplementationOptions;
import io.temporal.workflow.Async;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.shared.TestWorkflows.TestTraceWorkflow;
import io.temporal.workflow.unsafe.WorkflowUnsafe;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;

public class AsyncRetryOptionsChangeTest {

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(
              WorkflowImplementationOptions.newBuilder()
                  .setFailWorkflowExceptionTypes(IllegalThreadStateException.class)
                  .build(),
              TestAsyncRetryOptionsChangeWorkflow.class)
          .build();

  /**
   * @see DeterministicRunnerTest#testRetry()
   */
  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testAsyncRetryOptionsChange() {
    TestTraceWorkflow client =
        testWorkflowRule.newWorkflowStubTimeoutOptions(TestTraceWorkflow.class);
    String result = null;
    try {
      result = client.execute();
      Assert.fail("unreachable");
    } catch (WorkflowException e) {
      Assert.assertTrue(e.getCause() instanceof ApplicationFailure);
      Assert.assertEquals(
          IllegalThreadStateException.class.getName(),
          ((ApplicationFailure) e.getCause()).getType());
      Assert.assertEquals(
          "message='simulated', type='java.lang.IllegalThreadStateException', nonRetryable=false",
          e.getCause().getMessage());
    }
    Assert.assertNull(result);
    List<String> trace = client.getTrace();
    Assert.assertEquals(trace.toString(), 3, trace.size());
    Assert.assertEquals("started", trace.get(0));
    Assert.assertTrue(trace.get(1).startsWith("retry at "));
    Assert.assertTrue(trace.get(2).startsWith("retry at "));
  }

  public static class TestAsyncRetryOptionsChangeWorkflow implements TestTraceWorkflow {

    private final List<String> trace = new ArrayList<>();

    @Override
    public String execute() {
      RetryOptions retryOptions;
      if (WorkflowUnsafe.isReplaying()) {
        retryOptions =
            RetryOptions.newBuilder()
                .setMaximumInterval(Duration.ofSeconds(1))
                .setInitialInterval(Duration.ofSeconds(1))
                .setMaximumAttempts(3)
                .build();
      } else {
        retryOptions =
            RetryOptions.newBuilder()
                .setMaximumInterval(Duration.ofSeconds(1))
                .setInitialInterval(Duration.ofSeconds(1))
                .setMaximumAttempts(2)
                .build();
      }

      trace.clear(); // clear because of replay
      trace.add("started");
      Async.retry(
              retryOptions,
              Optional.of(Duration.ofSeconds(2)),
              () -> {
                trace.add("retry at " + Workflow.currentTimeMillis());
                return Workflow.newFailedPromise(new IllegalThreadStateException("simulated"));
              })
          .get();
      trace.add("beforeSleep");
      Workflow.sleep(60000);
      trace.add("done");
      return "";
    }

    @Override
    public List<String> getTrace() {
      return trace;
    }
  }


  public static class HistoryReplayFactory implements io.temporal.testing.internal.history.ReplayFactory {
    @Override public Session create() {
      
      return io.temporal.testing.internal.history.ReplaySessions.withConfiguration(
          io.temporal.client.WorkflowClientOptions.newBuilder().setNamespace("UnitTest").build(),
          io.temporal.worker.WorkerFactoryOptions.getDefaultInstance(), io.temporal.worker.WorkerOptions.getDefaultInstance(), WorkflowImplementationOptions.newBuilder().setFailWorkflowExceptionTypes(IllegalThreadStateException.class).build(), TestAsyncRetryOptionsChangeWorkflow.class);
    }
  }
}
