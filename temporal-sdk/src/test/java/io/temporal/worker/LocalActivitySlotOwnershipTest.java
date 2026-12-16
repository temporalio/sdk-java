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
import io.temporal.testUtils.Eventually;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.tuning.*;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;

/**
 * A Local Activity slot is owned by the attempt whose user code is physically running. Timeouts
 * make the workflow observe a result, but never release the slot of code that is still executing.
 */
public class LocalActivitySlotOwnershipTest {

  private final CountDownLatch blockerStarted = new CountDownLatch(1);
  private final CountDownLatch releaseBlocker = new CountDownLatch(1);

  private final CountingSlotSupplier<LocalActivitySlotInfo> slotSupplier =
      new CountingSlotSupplier<>(2);

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkerOptions(
              WorkerOptions.newBuilder()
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

  @Test(timeout = 90_000)
  public void scheduleToStartTimeoutIsObservableAndBlockedSlotsStayOccupied() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    // Both slots are held by blocked user code.
    start(client, taskQueue, "blocker-1", "block");
    start(client, taskQueue, "blocker-2", "block");
    assertTrue(blockerStarted.await(10, TimeUnit.SECONDS));
    await(() -> slotSupplier.usedCount.get() == 2);

    WorkflowStub victim = start(client, taskQueue, "victim", "sts-victim");
    try {
      victim.getResult(30, TimeUnit.SECONDS, String.class);
      fail("victim should fail with a scheduleToStart timeout");
    } catch (WorkflowFailedException e) {
      assertTrue(e.toString(), hasTimeoutType(e, TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_START));
    }

    // The timeout does not make capacity appear: nothing was released and the victim never ran.
    assertEquals(0, slotSupplier.releasedCount.get());
    assertEquals(2, slotSupplier.usedCount.get());

    releaseBlocker.countDown();
    await(() -> slotSupplier.releasedCount.get() == 2);

    // The pool is usable again and the stale victim reservation was not left behind.
    assertEquals(
        "quick",
        start(client, taskQueue, "after", "quick").getResult(30, TimeUnit.SECONDS, String.class));
    await(() -> slotSupplier.releasedCount.get() == slotSupplier.reservedCount.get());
    assertTrue(slotSupplier.currentUsedSet.isEmpty());
  }

  @Test(timeout = 90_000)
  public void retryDoesNotReleaseTheSlotOfAStillRunningPreviousAttempt() throws Exception {
    WorkflowClient client = testWorkflowRule.getWorkflowClient();
    String taskQueue = testWorkflowRule.getTaskQueue();

    WorkflowStub workflow = start(client, taskQueue, "retry", "retry");
    // Attempt 1 hits startToClose while blocked, attempt 2 runs on the second slot.
    assertEquals("retried", workflow.getResult(30, TimeUnit.SECONDS, String.class));

    // Only attempt 2 finished; attempt 1 still physically holds its slot.
    await(() -> slotSupplier.releasedCount.get() == 1);
    assertEquals(2, slotSupplier.usedCount.get());
    assertEquals(1, slotSupplier.currentUsedSet.size());

    releaseBlocker.countDown();
    await(() -> slotSupplier.releasedCount.get() == 2);
    assertTrue(slotSupplier.currentUsedSet.isEmpty());
  }

  private static void await(BooleanSupplier condition) {
    Eventually.assertEventually(Duration.ofSeconds(10), () -> assertTrue(condition.getAsBoolean()));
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
    private final AtomicInteger retryCalls = new AtomicInteger();

    TestActivityImpl(CountDownLatch blockerStarted, CountDownLatch releaseBlocker) {
      this.blockerStarted = blockerStarted;
      this.releaseBlocker = releaseBlocker;
    }

    @Override
    public String execute(String input) {
      boolean block = "block".equals(input);
      if ("retry".equals(input)) {
        block = retryCalls.incrementAndGet() == 1;
        if (!block) {
          return "retried";
        }
      }
      if (block) {
        blockerStarted.countDown();
        try {
          // Bounded so a failing test can never leave a blocked activity behind.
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
      if ("sts-victim".equals(input)) {
        options.setScheduleToStartTimeout(Duration.ofSeconds(2));
      } else if ("retry".equals(input)) {
        options
            .setStartToCloseTimeout(Duration.ofSeconds(1))
            .setRetryOptions(
                RetryOptions.newBuilder()
                    .setMaximumAttempts(3)
                    .setInitialInterval(Duration.ofMillis(100))
                    .build());
      }
      return Workflow.newLocalActivityStub(TestActivity.class, options.build()).execute(input);
    }
  }
}
