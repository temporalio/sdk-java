package io.temporal.worker.shutdown;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import io.temporal.activity.Activity;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.workflow.v1.PendingActivityInfo;
import io.temporal.client.ActivityWorkerShutdownException;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowStub;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.testUtils.Eventually;
import io.temporal.testing.internal.SDKTestOptions;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.shared.TestActivities.NoArgsReturnsStringActivity;
import io.temporal.workflow.shared.TestWorkflows.TestWorkflowReturnString;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;

/**
 * Tests that a heartbeat that is held back by heartbeat throttling neither delays a graceful worker
 * shutdown nor gets lost by it. The activity has no heartbeat timeout, so its second heartbeat is
 * held back for the 30 second default throttle interval.
 */
public class CleanWorkerShutdownThrottledHeartbeatTest {

  /**
   * Shorter than the 5 second graceful shutdown timeout of the heartbeat executor, which a pending
   * throttled heartbeat used to run into.
   */
  private static final Duration SHUTDOWN_LIMIT = Duration.ofSeconds(4);

  private final CompletableFuture<Void> heartbeatsRecorded = new CompletableFuture<>();
  private final CompletableFuture<Void> releaseActivity = new CompletableFuture<>();

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(TestWorkflowImpl.class)
          .setActivityImplementations(
              new ThrottledHeartbeatActivityImpl(heartbeatsRecorded, releaseActivity))
          .build();

  @Test
  public void throttledHeartbeatDoesNotDelayShutdown() throws Exception {
    TestWorkflowReturnString workflow =
        testWorkflowRule.newWorkflowStub(TestWorkflowReturnString.class);
    WorkflowClient.start(workflow::execute);
    heartbeatsRecorded.get(30, TimeUnit.SECONDS);

    testWorkflowRule.getTestEnvironment().shutdown();
    releaseActivity.complete(null);
    testWorkflowRule
        .getTestEnvironment()
        .awaitTermination(SHUTDOWN_LIMIT.toMillis(), TimeUnit.MILLISECONDS);

    assertTrue(
        "Worker did not terminate within " + SHUTDOWN_LIMIT,
        testWorkflowRule.getTestEnvironment().getWorkerFactory().isTerminated());
  }

  @Test
  public void throttledHeartbeatIsSentOnShutdown() throws Exception {
    TestWorkflowReturnString workflow =
        testWorkflowRule.newWorkflowStub(TestWorkflowReturnString.class);
    WorkflowExecution execution = WorkflowClient.start(workflow::execute);
    heartbeatsRecorded.get(30, TimeUnit.SECONDS);
    assertEquals("1", lastHeartbeatDetails(execution));

    testWorkflowRule.getTestEnvironment().shutdown();

    // The activity is still running, so the throttled heartbeat can only reach the server through
    // the shutdown, long before its throttle interval ends.
    Eventually.assertEventually(
        Duration.ofSeconds(3), () -> assertEquals("2", lastHeartbeatDetails(execution)));

    releaseActivity.complete(null);
    testWorkflowRule.getTestEnvironment().awaitTermination(30, TimeUnit.SECONDS);
  }

  private String lastHeartbeatDetails(WorkflowExecution execution) {
    List<PendingActivityInfo> pendingActivities =
        WorkflowStub.fromTyped(
                testWorkflowRule
                    .getWorkflowClient()
                    .newWorkflowStub(TestWorkflowReturnString.class, execution.getWorkflowId()))
            .describe()
            .getRawDescription()
            .getPendingActivitiesList();
    assertEquals(1, pendingActivities.size());
    Payloads details = pendingActivities.get(0).getHeartbeatDetails();
    return DefaultDataConverter.STANDARD_INSTANCE.fromPayloads(
        0, Optional.of(details), String.class, String.class);
  }

  public static class TestWorkflowImpl implements TestWorkflowReturnString {

    private final NoArgsReturnsStringActivity activities =
        Workflow.newActivityStub(
            NoArgsReturnsStringActivity.class,
            SDKTestOptions.newActivityOptions20sScheduleToClose());

    @Override
    public String execute() {
      return activities.execute();
    }
  }

  public static class ThrottledHeartbeatActivityImpl implements NoArgsReturnsStringActivity {
    private final CompletableFuture<Void> heartbeatsRecorded;
    private final CompletableFuture<Void> releaseActivity;

    public ThrottledHeartbeatActivityImpl(
        CompletableFuture<Void> heartbeatsRecorded, CompletableFuture<Void> releaseActivity) {
      this.heartbeatsRecorded = heartbeatsRecorded;
      this.releaseActivity = releaseActivity;
    }

    @Override
    public String execute() {
      Activity.getExecutionContext().heartbeat("1");
      // Held back by throttling.
      Activity.getExecutionContext().heartbeat("2");
      heartbeatsRecorded.complete(null);
      try {
        releaseActivity.get(30, TimeUnit.SECONDS);
        // Keeps heartbeating until the shutdown of the worker rejects the heartbeats.
        for (int i = 3; i < 300; i++) {
          Activity.getExecutionContext().heartbeat(String.valueOf(i));
          Thread.sleep(100);
        }
      } catch (ActivityWorkerShutdownException e) {
        return "worker shutdown";
      } catch (Exception e) {
        throw Activity.wrap(e);
      }
      return "done";
    }
  }
}
