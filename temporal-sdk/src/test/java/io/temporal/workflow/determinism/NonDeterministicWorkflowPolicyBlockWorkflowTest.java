package io.temporal.workflow.determinism;

import static org.junit.Assert.*;

import com.google.common.collect.ImmutableMap;
import com.uber.m3.tally.RootScopeBuilder;
import com.uber.m3.tally.Scope;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.enums.v1.WorkflowTaskFailedCause;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.history.v1.WorkflowTaskFailedEventAttributes;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.reporter.TestStatsReporter;
import io.temporal.failure.TimeoutFailure;
import io.temporal.internal.sync.WorkflowMethodThreadNameStrategy;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.MetricsType;
import io.temporal.worker.NonDeterministicException;
import io.temporal.worker.WorkerOptions;
import io.temporal.workflow.shared.TestActivities.TestActivitiesImpl;
import io.temporal.workflow.shared.TestWorkflows.TestWorkflowStringArg;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.time.Duration;
import org.junit.Rule;
import org.junit.Test;

public class NonDeterministicWorkflowPolicyBlockWorkflowTest {
  private final TestStatsReporter reporter = new TestStatsReporter();
  Scope metricsScope =
      new RootScopeBuilder().reporter(reporter).reportEvery(com.uber.m3.util.Duration.ofMillis(1));

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(DeterminismFailingWorkflowImpl.class)
          .setActivityImplementations(new TestActivitiesImpl())
          // Forcing a replay. Full history arrived from a normal queue causing a replay.
          .setWorkerOptions(
              WorkerOptions.newBuilder()
                  .setStickyQueueScheduleToStartTimeout(Duration.ZERO)
                  .build())
          .setMetricsScope(metricsScope)
          .build();

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testNonDeterministicWorkflowPolicyBlockWorkflow() {
    WorkflowOptions options =
        WorkflowOptions.newBuilder()
            .setWorkflowRunTimeout(Duration.ofSeconds(5))
            .setWorkflowTaskTimeout(Duration.ofSeconds(1))
            .setTaskQueue(testWorkflowRule.getTaskQueue())
            .build();
    TestWorkflowStringArg workflowStub =
        testWorkflowRule.getWorkflowClient().newWorkflowStub(TestWorkflowStringArg.class, options);
    try {
      workflowStub.execute(testWorkflowRule.getTaskQueue());
      fail("unreachable");
    } catch (WorkflowFailedException e) {
      // expected to timeout as workflow is going get blocked.
      assertTrue(e.getCause() instanceof TimeoutFailure);
    }

    // these should be only first one failed WFT with non-deterministic error,
    // other WFTs after it should end with WORKFLOW_TASK_TIMED_OUT
    HistoryEvent nonDeterministicExceptionHistoryEvent =
        testWorkflowRule.getHistoryEvent(
            WorkflowStub.fromTyped(workflowStub).getExecution().getWorkflowId(),
            EventType.EVENT_TYPE_WORKFLOW_TASK_FAILED);
    WorkflowTaskFailedEventAttributes failedWFTEventAttributes =
        nonDeterministicExceptionHistoryEvent.getWorkflowTaskFailedEventAttributes();
    assertEquals(
        "A correct explicit non deterministic cause should be reported",
        WorkflowTaskFailedCause.WORKFLOW_TASK_FAILED_CAUSE_NON_DETERMINISTIC_ERROR,
        failedWFTEventAttributes.getCause());
    assertEquals(
        NonDeterministicException.class.getName(),
        failedWFTEventAttributes.getFailure().getApplicationFailureInfo().getType());
    // Verify that the non-deterministic workflow task failure is reported for all the workflow
    // tasks
    reporter.assertCounter(
        MetricsType.WORKFLOW_TASK_EXECUTION_FAILURE_COUNTER,
        ImmutableMap.of(
            "task_queue",
            testWorkflowRule.getTaskQueue(),
            "namespace",
            testWorkflowRule.getWorkflowClient().getOptions().getNamespace(),
            "workflow_type",
            "TestWorkflowStringArg",
            "worker_type",
            "WorkflowWorker",
            MetricsTag.TASK_FAILURE_TYPE,
            MetricsTag.TASK_FAILURE_VALUE_NON_DETERMINISM_ERROR),
        (i) -> i >= 2);
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void noThreadLeaks() {
    WorkflowOptions options =
        WorkflowOptions.newBuilder()
            .setWorkflowRunTimeout(Duration.ofSeconds(7))
            .setWorkflowTaskTimeout(Duration.ofMillis(100))
            .setTaskQueue(testWorkflowRule.getTaskQueue())
            .build();
    TestWorkflowStringArg workflowStub =
        testWorkflowRule.getWorkflowClient().newWorkflowStub(TestWorkflowStringArg.class, options);
    try {
      workflowStub.execute(testWorkflowRule.getTaskQueue());
      fail("unreachable");
    } catch (WorkflowFailedException e) {
      // expected to timeout as workflow is going get blocked.
      assertTrue(e.getCause() instanceof TimeoutFailure);
    }

    int workflowMethodThreads = 0;
    ThreadInfo[] threads = ManagementFactory.getThreadMXBean().dumpAllThreads(false, false);
    for (ThreadInfo thread : threads) {
      if (thread
          .getThreadName()
          .contains(WorkflowMethodThreadNameStrategy.WORKFLOW_MAIN_THREAD_PREFIX)) {
        workflowMethodThreads++;
      }
    }

    assertTrue("workflow threads might leak", workflowMethodThreads < 3);
  }


  public static class HistoryReplayFactory implements io.temporal.testing.internal.history.ReplayFactory {
    @Override public Session create() {
      return io.temporal.testing.internal.history.ReplaySessions.withConfiguration(
          io.temporal.client.WorkflowClientOptions.newBuilder().setNamespace("UnitTest").build(),
          io.temporal.worker.WorkerFactoryOptions.getDefaultInstance(),
          WorkerOptions.newBuilder().setStickyQueueScheduleToStartTimeout(Duration.ZERO).build(), io.temporal.worker.WorkflowImplementationOptions.getDefaultInstance(), DeterminismFailingWorkflowImpl.class);
    }
  }
}
