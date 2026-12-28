package io.temporal.workflow;

import static org.junit.Assert.assertEquals;
import static org.junit.Assume.assumeTrue;

import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.WorkerOptions;
import io.temporal.workflow.PayloadLimitsTest.ActivityFailureTypeWorkflow;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

/**
 * With enforcement disabled, the worker sends oversized completions and the server rejects them.
 */
public class PayloadLimitsDisabledTest {

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(PayloadLimitsTest.ActivityFailureTypeWorkflowImpl.class)
          .setActivityImplementations(new PayloadLimitsTest.OversizedActivitiesImpl())
          .setWorkerOptions(WorkerOptions.newBuilder().setDisablePayloadErrorLimit(true).build())
          .build();

  @Before
  public void requireRealServer() {
    assumeTrue(
        "Needs a server that reports payload error limits", SDKTestWorkflowRule.useExternalService);
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void anOversizedActivityResultIsLeftToTheServer() {
    ActivityFailureTypeWorkflow workflow =
        testWorkflowRule.newWorkflowStubTimeoutOptions(ActivityFailureTypeWorkflow.class);
    // The server fails the activity itself, with a non-retryable ServerFailure instead of the
    // worker's retryable PayloadsTooLarge.
    assertEquals("ServerFailure", workflow.execute(false));
  }


  public static class HistoryReplayFactory implements io.temporal.testing.internal.history.ReplayFactory {
    @Override public Session create() {
      
      return io.temporal.testing.internal.history.ReplaySessions.withConfiguration(
          io.temporal.client.WorkflowClientOptions.newBuilder().setNamespace("UnitTest").build(),
          io.temporal.worker.WorkerFactoryOptions.getDefaultInstance(), WorkerOptions.newBuilder().setDisablePayloadErrorLimit(true).build(), io.temporal.worker.WorkflowImplementationOptions.getDefaultInstance(), PayloadLimitsTest.ActivityFailureTypeWorkflowImpl.class);
    }
  }
}
