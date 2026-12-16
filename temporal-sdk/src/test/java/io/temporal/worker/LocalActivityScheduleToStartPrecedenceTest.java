package io.temporal.worker;

import static org.junit.Assert.*;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import io.temporal.activity.LocalActivityOptions;
import io.temporal.api.enums.v1.TimeoutType;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.RetryOptions;
import io.temporal.failure.TimeoutFailure;
import io.temporal.testUtils.CountingSlotSupplier;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.tuning.*;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;

/**
 * An explicit activity-level scheduleToStartTimeout takes precedence over the worker-level default:
 * the worker default must not shorten or replace the activity's own slot-wait bound.
 */
public class LocalActivityScheduleToStartPrecedenceTest {

  private static final Duration WORKER_DEFAULT_SLOT_WAIT = Duration.ofSeconds(60);

  private final CountDownLatch blockerStarted = new CountDownLatch(1);
  private final CountDownLatch releaseBlocker = new CountDownLatch(1);

  private final CountingSlotSupplier<LocalActivitySlotInfo> slotSupplier =
      new CountingSlotSupplier<>(1);

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkerOptions(
              WorkerOptions.newBuilder()
                  .setDefaultLocalActivityScheduleToStartTimeout(WORKER_DEFAULT_SLOT_WAIT)
                  .setWorkerTuner(
                      new CompositeTuner(
                          new FixedSizeSlotSupplier<WorkflowSlotInfo>(10),
                          new FixedSizeSlotSupplier<ActivitySlotInfo>(10),
                          slotSupplier,
                          new FixedSizeSlotSupplier<NexusSlotInfo>(10)))
                  .build())
          .setActivityImplementations(new TestActivityImpl(blockerStarted, releaseBlocker))
          .setWorkflowTypes(TestWorkflowImpl.class)
          .setUseTimeskipping(false)
          .build();

  @After
  public void releaseBlockingActivity() {
    releaseBlocker.countDown();
  }

  @Test(timeout = 60_000)
  public void activityScheduleToStartBeatsWorkerDefault() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    start(client, taskQueue, "blocker", "block");
    assertTrue(blockerStarted.await(10, TimeUnit.SECONDS));

    // The activity's own 2s scheduleToStart must win over the worker default of 60s. If the worker
    // default took precedence the slot wait would run to 60s and this wait would time out first.
    WorkflowStub victim = start(client, taskQueue, "victim", "sts-2s");
    long start = System.currentTimeMillis();
    try {
      victim.getResult(30, TimeUnit.SECONDS, String.class);
      fail("victim should fail with a scheduleToStart timeout");
    } catch (WorkflowFailedException e) {
      assertTrue(e.toString(), hasTimeoutType(e, TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_START));
      assertTrue(
          "activity scheduleToStart (2s) should fire well before the worker default (60s), elapsed="
              + (System.currentTimeMillis() - start),
          System.currentTimeMillis() - start < 30_000);
    }
  }

  private static WorkflowStub start(
      WorkflowClient client, String taskQueue, String workflowId, String input) {
    WorkflowStub workflow =
        client.newUntypedWorkflowStub(
            "TestWorkflow",
            WorkflowOptions.newBuilder().setTaskQueue(taskQueue).setWorkflowId(workflowId).build());
    workflow.start(input);
    return workflow;
  }

  private static boolean hasTimeoutType(Throwable e, TimeoutType expected) {
    while (e != null) {
      if (e instanceof TimeoutFailure && ((TimeoutFailure) e).getTimeoutType() == expected) {
        return true;
      }
      e = e.getCause();
    }
    return false;
  }

  @ActivityInterface
  public interface TestActivity {
    @ActivityMethod
    String execute(String input);
  }

  public static class TestActivityImpl implements TestActivity {
    private final CountDownLatch blockerStarted;
    private final CountDownLatch releaseBlocker;

    TestActivityImpl(CountDownLatch blockerStarted, CountDownLatch releaseBlocker) {
      this.blockerStarted = blockerStarted;
      this.releaseBlocker = releaseBlocker;
    }

    @Override
    public String execute(String input) {
      if ("block".equals(input)) {
        blockerStarted.countDown();
        try {
          releaseBlocker.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return input;
    }
  }

  @WorkflowInterface
  public interface TestWorkflow {
    @WorkflowMethod
    String testWorkflow(String input);
  }

  public static class TestWorkflowImpl implements TestWorkflow {
    @Override
    public String testWorkflow(String input) {
      LocalActivityOptions.Builder options =
          LocalActivityOptions.newBuilder()
              .setStartToCloseTimeout(Duration.ofSeconds(30))
              .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(1).build());
      if ("sts-2s".equals(input)) {
        options.setScheduleToStartTimeout(Duration.ofSeconds(2));
      }
      return Workflow.newLocalActivityStub(TestActivity.class, options.build()).execute(input);
    }
  }
}
