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
 * Covers the worker-level default schedule-to-start slot-wait bound configured via {@link
 * WorkerOptions.Builder#setDefaultLocalActivityScheduleToStartTimeout}. The worker default is an
 * operator-defined queue-wait limit: it applies when the activity has no explicit scheduleToStart
 * and may intentionally preempt a longer scheduleToClose deadline.
 */
public class LocalActivityWorkerDefaultSlotWaitTimeoutTest {

  private static final Duration WORKER_DEFAULT_SLOT_WAIT = Duration.ofSeconds(2);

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
  public void workerDefaultBoundsSlotWait() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    start(client, taskQueue, "blocker", "block");
    assertTrue(blockerStarted.await(10, TimeUnit.SECONDS));

    // No activity-level timeouts at all: the worker default (2s) bounds the slot wait long
    // before the implicit SDK default (30s) would.
    WorkflowStub victim = start(client, taskQueue, "victim", "no-timeouts");
    long start = System.currentTimeMillis();
    try {
      victim.getResult(30, TimeUnit.SECONDS, String.class);
      fail("victim should fail with a scheduleToStart timeout");
    } catch (WorkflowFailedException e) {
      assertTrue(e.toString(), hasTimeoutType(e, TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_START));
      assertTrue(
          "worker default (2s) should fire well before the implicit default (30s), elapsed="
              + (System.currentTimeMillis() - start),
          System.currentTimeMillis() - start < 20_000);
    }
  }

  @Test(timeout = 60_000)
  public void workerDefaultAppliesDespiteScheduleToClose() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    start(client, taskQueue, "blocker", "block");
    assertTrue(blockerStarted.await(10, TimeUnit.SECONDS));

    // The worker default is an independent queue-wait limit: it preempts the activity's longer
    // scheduleToClose (10s) and records a scheduleToStart failure.
    WorkflowStub victim = start(client, taskQueue, "victim-s2c", "s2c");
    try {
      victim.getResult(30, TimeUnit.SECONDS, String.class);
      fail("victim should fail with a scheduleToStart timeout");
    } catch (WorkflowFailedException e) {
      assertTrue(e.toString(), hasTimeoutType(e, TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_START));
    }
  }

  @Test(timeout = 60_000)
  public void slotFreeBeforeTimeoutExecutes() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    // The blocker holds the slot briefly; releasing it before the worker default lets the victim
    // execute normally.
    start(client, taskQueue, "blocker", "block");
    assertTrue(blockerStarted.await(10, TimeUnit.SECONDS));
    Thread.sleep(500);
    releaseBlocker.countDown();

    WorkflowStub victim = start(client, taskQueue, "victim", "quick");
    assertEquals("quick", victim.getResult(30, TimeUnit.SECONDS, String.class));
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
          releaseBlocker.await(30, TimeUnit.SECONDS);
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
      if ("s2c".equals(input)) {
        options.setScheduleToCloseTimeout(Duration.ofSeconds(10));
      }
      return Workflow.newLocalActivityStub(TestActivity.class, options.build()).execute(input);
    }
  }
}
