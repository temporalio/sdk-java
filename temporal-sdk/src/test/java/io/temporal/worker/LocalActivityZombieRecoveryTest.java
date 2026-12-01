package io.temporal.worker;

import static org.junit.Assert.*;

import io.temporal.activity.Activity;
import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import io.temporal.activity.LocalActivityOptions;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryRequest;
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryResponse;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.RetryOptions;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.failure.TimeoutFailure;
import io.temporal.internal.history.LocalActivityMarkerUtils;
import io.temporal.testUtils.CountingSlotSupplier;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.tuning.*;
import io.temporal.workflow.Async;
import io.temporal.workflow.Promise;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;

/**
 * Coverage for abandoned Local Activity executor permit recovery ({@code
 * setLocalActivityAbandonTimedOutExecutions} + {@code setLocalActivityMaxAbandonedExecutions}).
 * With one normal slot and one abandoned-execution allowance, a timed-out attempt whose user code
 * stays blocked releases its permit so another Local Activity can execute on a spare executor
 * thread. Timed-out user code keeps running but no longer counts towards the concurrency limit;
 * this does not interrupt or terminate user code.
 */
public class LocalActivityZombieRecoveryTest {

  private final CountDownLatch firstBlockStarted = new CountDownLatch(1);
  private final CountDownLatch firstBlockReturn = new CountDownLatch(1);
  private final CountDownLatch secondBlockStarted = new CountDownLatch(1);
  private final CountDownLatch secondBlockReturn = new CountDownLatch(1);
  private final CountDownLatch thirdBlockStarted = new CountDownLatch(1);
  private final Map<String, String> threadByInput = new ConcurrentHashMap<>();
  private final AtomicInteger retryBlockInvocations = new AtomicInteger();
  private final CountingSlotSupplier<LocalActivitySlotInfo> slotSupplier =
      new CountingSlotSupplier<>(1);

  // Fixtures for the duplicate-execution test. Two slots are required so that the redispatched
  // execution can run user code while the orphaned original execution is still blocked.
  private final CountingSlotSupplier<LocalActivitySlotInfo> dupSlotSupplier =
      new CountingSlotSupplier<>(2);
  private final CountDownLatch dupFirstStarted = new CountDownLatch(1);
  private final CountDownLatch dupBothStarted = new CountDownLatch(2);
  private final CountDownLatch dupRelease = new CountDownLatch(1);
  private final AtomicInteger dupInvocations = new AtomicInteger();
  private final AtomicBoolean dupFailOnce = new AtomicBoolean(true);
  private final Map<Integer, String> dupThreadByInvocation = new ConcurrentHashMap<>();
  private final Map<Integer, String> dupActivityIdByInvocation = new ConcurrentHashMap<>();

  private WorkerOptions workerOptions(boolean abandonEnabled) {
    // A positive allowance must not expand executor capacity when abandonment is disabled.
    return workerOptions(abandonEnabled, abandonEnabled ? 1 : 5);
  }

  private WorkerOptions workerOptions(boolean abandonEnabled, int maxAbandonedExecutions) {
    WorkerOptions.Builder builder =
        WorkerOptions.newBuilder()
            .setWorkerTuner(
                new CompositeTuner(
                    new FixedSizeSlotSupplier<WorkflowSlotInfo>(10),
                    new FixedSizeSlotSupplier<ActivitySlotInfo>(10),
                    slotSupplier,
                    new FixedSizeSlotSupplier<NexusSlotInfo>(10)))
            .setLocalActivityAbandonTimedOutExecutions(abandonEnabled)
            .setLocalActivityMaxAbandonedExecutions(maxAbandonedExecutions);
    return builder.build();
  }

  @Rule
  public SDKTestWorkflowRule ruleAbandon =
      SDKTestWorkflowRule.newBuilder()
          .setWorkerOptions(workerOptions(true))
          .setActivityImplementations(
              new TestActivityImpl(
                  firstBlockStarted,
                  firstBlockReturn,
                  secondBlockStarted,
                  secondBlockReturn,
                  thirdBlockStarted,
                  threadByInput,
                  retryBlockInvocations))
          .setWorkflowTypes(TestWorkflowImpl.class)
          .setUseTimeskipping(false)
          .build();

  @Rule
  public SDKTestWorkflowRule ruleNoAbandon =
      SDKTestWorkflowRule.newBuilder()
          .setWorkerOptions(workerOptions(false))
          .setActivityImplementations(
              new TestActivityImpl(
                  firstBlockStarted,
                  firstBlockReturn,
                  secondBlockStarted,
                  secondBlockReturn,
                  thirdBlockStarted,
                  threadByInput,
                  retryBlockInvocations))
          .setWorkflowTypes(TestWorkflowImpl.class)
          .setUseTimeskipping(false)
          .build();

  @Rule
  public SDKTestWorkflowRule ruleZeroAbandon =
      SDKTestWorkflowRule.newBuilder()
          .setWorkerOptions(workerOptions(true, 0))
          .setActivityImplementations(
              new TestActivityImpl(
                  firstBlockStarted,
                  firstBlockReturn,
                  secondBlockStarted,
                  secondBlockReturn,
                  thirdBlockStarted,
                  threadByInput,
                  retryBlockInvocations))
          .setWorkflowTypes(TestWorkflowImpl.class)
          .setUseTimeskipping(false)
          .build();

  @Rule
  public SDKTestWorkflowRule ruleDup =
      SDKTestWorkflowRule.newBuilder()
          .setWorkerOptions(
              WorkerOptions.newBuilder()
                  .setWorkerTuner(
                      new CompositeTuner(
                          new FixedSizeSlotSupplier<WorkflowSlotInfo>(10),
                          new FixedSizeSlotSupplier<ActivitySlotInfo>(10),
                          dupSlotSupplier,
                          new FixedSizeSlotSupplier<NexusSlotInfo>(10)))
                  .setLocalActivityAbandonTimedOutExecutions(true)
                  .setLocalActivityMaxAbandonedExecutions(1)
                  .build())
          .setActivityImplementations(
              new DupActivityImpl(
                  dupFirstStarted,
                  dupBothStarted,
                  dupRelease,
                  dupInvocations,
                  dupFailOnce,
                  dupThreadByInvocation,
                  dupActivityIdByInvocation))
          .setWorkflowTypes(DupWorkflowImpl.class)
          .setUseTimeskipping(false)
          .build();

  @After
  public void releaseBlockedActivities() {
    firstBlockReturn.countDown();
    secondBlockReturn.countDown();
    dupRelease.countDown();
  }

  /**
   * The first activity times out while blocked, its permit is abandoned, and the second activity
   * executes on a spare executor thread while the first thread remains blocked. When the first
   * activity finally returns, no permit is released a second time.
   */
  @Test(timeout = 90_000)
  public void timedOutActivityAbandonsPermitAndSecondActivityExecutes() throws Exception {
    WorkflowClient client = ruleAbandon.getWorkflowClient();
    String taskQueue = ruleAbandon.getTaskQueue();

    // "tout-block" times out (startToClose=2s) while blocked on its latch and gets abandoned.
    WorkflowStub blocked = startWorkflow(client, taskQueue, "zombie-workflow", "tout-block");
    assertTrue(firstBlockStarted.await(10, TimeUnit.SECONDS));

    try {
      blocked.getResult(30, TimeUnit.SECONDS, String.class);
      fail("blocked workflow should have failed with a timeout");
    } catch (WorkflowFailedException e) {
      assertTrue("expected timeout but got: " + e, hasTimeoutFailure(e));
    }

    // The slot was abandoned; the second activity must dispatch on a *spare* thread while the
    // first user thread is still blocked.
    WorkflowStub victim = startWorkflow(client, taskQueue, "victim-workflow", "quick");
    assertEquals("quick", victim.getResult(30, TimeUnit.SECONDS, String.class));
    assertNotSame(
        "second activity must run on a different executor thread than the blocked first one",
        threadByInput.get("block"),
        threadByInput.get("quick"));
    assertNull("first activity must still be blocked", threadByInput.get("block-done"));

    // Release the blocked first activity; its late return must not release another permit.
    int releasesBefore = slotSupplier.releasedCount.get();
    firstBlockReturn.countDown();
    Thread.sleep(2_000);
    assertEquals(
        "late-returning abandoned activity released a permit again",
        releasesBefore,
        slotSupplier.releasedCount.get());
    assertEquals(slotSupplier.reservedCount.get(), slotSupplier.releasedCount.get());
  }

  /** With both the slot and the abandoned-execution allowance consumed, waiting is bounded. */
  @Test(timeout = 90_000)
  public void zombieCapacityIsBounded() throws Exception {
    WorkflowClient client = ruleAbandon.getWorkflowClient();
    String taskQueue = ruleAbandon.getTaskQueue();

    // Wedges thread 1, gets abandoned.
    startWorkflow(client, taskQueue, "z1", "tout-block");
    assertTrue(firstBlockStarted.await(10, TimeUnit.SECONDS));

    // Takes the freed slot on the spare thread and wedges it too.
    WorkflowStub second = startWorkflow(client, taskQueue, "z2", "tout-block2");
    assertTrue(secondBlockStarted.await(10, TimeUnit.SECONDS));
    try {
      second.getResult(30, TimeUnit.SECONDS, String.class);
      fail("second workflow should have failed with a timeout");
    } catch (WorkflowFailedException e) {
      assertTrue("expected timeout but got: " + e, hasTimeoutFailure(e));
    }

    // Normal slot + one abandoned thread are both consumed: the next activity reserves a freed
    // permit but cannot obtain an execution thread, so it fails with a scheduleToStart timeout
    // instead of waiting for a zombie to return.
    WorkflowStub queued = startWorkflow(client, taskQueue, "z3", "quick2");
    try {
      queued.getResult(30, TimeUnit.SECONDS, String.class);
      fail("queued activity should have failed with a scheduleToStart timeout");
    } catch (WorkflowFailedException e) {
      assertTrue("expected timeout but got: " + e, hasTimeoutFailure(e));
    }
  }

  /** With abandonment disabled, a timed-out blocked activity holds its permit as before. */
  @Test(timeout = 90_000)
  public void abandonedDisabledPreservesExistingBehaviour() throws Exception {
    WorkflowClient client = ruleNoAbandon.getWorkflowClient();
    String taskQueue = ruleNoAbandon.getTaskQueue();

    WorkflowStub blocked = startWorkflow(client, taskQueue, "noab-block", "tout-block");
    assertTrue(firstBlockStarted.await(10, TimeUnit.SECONDS));
    try {
      blocked.getResult(30, TimeUnit.SECONDS, String.class);
      fail("blocked workflow should have failed with a timeout");
    } catch (WorkflowFailedException e) {
      assertTrue("expected timeout but got: " + e, hasTimeoutFailure(e));
    }

    // No abandonment: the permit stays held by the blocked thread, the next activity waits.
    // A configured maxAbandonedExecutions=5 must not expand executor capacity when disabled.
    WorkflowStub queued = startWorkflow(client, taskQueue, "noab-queue", "quick");
    try {
      queued.getResult(5, TimeUnit.SECONDS, String.class);
      fail("queued activity executed while permit was still held");
    } catch (TimeoutException expected) {
    }
  }

  /**
   * When a running attempt times out and is retried, the timed-out attempt's permit is abandoned
   * after scheduling the retry so the retry attempt can execute on a spare executor thread. The
   * stale first attempt then returns while attempt 2 still runs: it must not release attempt 2's
   * permit.
   */
  @Test(timeout = 90_000)
  public void retryPathAbandonsTimedOutAttemptPermit() throws Exception {
    WorkflowClient client = ruleAbandon.getWorkflowClient();
    String taskQueue = ruleAbandon.getTaskQueue();

    // "retryblock" attempt 1 blocks on the first latch, times out, and is retried. Attempt 2 gets
    // the abandoned permit's slot on a spare thread and blocks on the second latch.
    WorkflowStub workflow = startWorkflow(client, taskQueue, "retry-wf", "retryblock");
    assertTrue("retry attempt never started", secondBlockStarted.await(20, TimeUnit.SECONDS));
    assertEquals(2, retryBlockInvocations.get());

    // Let the abandoned first attempt return while attempt 2 is still running. Its stale permit
    // take must not release attempt 2's permit.
    int releasesBefore = slotSupplier.releasedCount.get();
    firstBlockReturn.countDown();
    Thread.sleep(800);
    assertEquals(
        "stale first attempt released the retry attempt's permit",
        releasesBefore,
        slotSupplier.releasedCount.get());

    // Attempt 2 completes; the retry succeeds and the workflow returns its result.
    secondBlockReturn.countDown();
    assertEquals("retryblock", workflow.getResult(30, TimeUnit.SECONDS, String.class));
    assertEquals(slotSupplier.reservedCount.get(), slotSupplier.releasedCount.get());
  }

  /**
   * Worker shutdown cannot terminate abandoned user code: a timed-out blocked activity's permit is
   * abandoned, the worker factory shuts down without hanging, and the abandoned thread keeps
   * running (its latch is never released).
   */
  @Test(timeout = 60_000)
  public void workerShutdownLeavesAbandonedThreadRunning() throws Exception {
    WorkflowClient client = ruleAbandon.getWorkflowClient();
    String taskQueue = ruleAbandon.getTaskQueue();

    WorkflowStub blocked = startWorkflow(client, taskQueue, "shutdown-zombie", "tout-block");
    assertTrue(firstBlockStarted.await(10, TimeUnit.SECONDS));
    try {
      blocked.getResult(30, TimeUnit.SECONDS, String.class);
      fail("blocked workflow should have failed with a timeout");
    } catch (WorkflowFailedException e) {
      assertTrue("expected timeout but got: " + e, hasTimeoutFailure(e));
    }

    // The permit was abandoned; shutdown must not block on the still-running abandoned thread.
    ruleAbandon.getTestEnvironment().getWorkerFactory().shutdownNow();
    assertEquals(
        "abandoned thread must still be running blocked user code", 1, firstBlockReturn.getCount());
  }

  /**
   * With zero abandoned-execution headroom the timed-out attempt still abandons its permit so
   * capacity flows, but its abandoned thread keeps the only executor worker busy. A subsequent
   * Local Activity reserves the freed permit, cannot obtain an execution thread within the bounded
   * offer, and fails with a terminal scheduleToStart timeout instead of waiting for the blocked
   * thread.
   */
  @Test(timeout = 60_000)
  public void abandonedPermitWithZeroHeadroomFailsAttemptWithScheduleToStart() throws Exception {
    WorkflowClient client = ruleZeroAbandon.getWorkflowClient();
    String taskQueue = ruleZeroAbandon.getTaskQueue();

    WorkflowStub blocked = startWorkflow(client, taskQueue, "zero-block", "tout-block");
    assertTrue(firstBlockStarted.await(10, TimeUnit.SECONDS));
    try {
      blocked.getResult(30, TimeUnit.SECONDS, String.class);
      fail("blocked workflow should have failed with a timeout");
    } catch (WorkflowFailedException e) {
      assertTrue("expected timeout but got: " + e, hasTimeoutFailure(e));
    }
    // The timed-out attempt abandoned its permit even though its thread is still blocked.
    awaitReleasedCount(1, 15);

    // The recovery activity reserves the freed permit but cannot get an execution thread: the
    // abandoned attempt still occupies the only worker. Its dispatch fails fast with a terminal
    // scheduleToStart timeout rather than hanging.
    WorkflowStub recovery = startWorkflow(client, taskQueue, "zero-second", "done");
    try {
      recovery.getResult(30, TimeUnit.SECONDS, String.class);
      fail("recovery activity should have failed with a scheduleToStart timeout");
    } catch (WorkflowFailedException e) {
      assertTrue("expected timeout but got: " + e, hasTimeoutFailure(e));
    }
    firstBlockReturn.countDown();
    assertEquals(slotSupplier.reservedCount.get(), slotSupplier.releasedCount.get());
  }

  private void awaitReleasedCount(int expected, int timeoutSeconds) throws InterruptedException {
    long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
    while (slotSupplier.releasedCount.get() < expected && System.currentTimeMillis() < deadline) {
      Thread.sleep(50);
    }
    assertEquals(expected, slotSupplier.releasedCount.get());
  }

  /**
   * Two consecutive attempts time out while blocked: each abandonment releases only that attempt's
   * permit, and late returns from attempts A and B must not release attempt C's permit. With both
   * executor threads occupied by zombies, attempt C's dispatch is rejected and the execution fails
   * with a terminal scheduleToStart timeout instead of waiting for a zombie to return.
   */
  @Test(timeout = 60_000)
  public void consecutiveRetryAbandonmentsDoNotReleaseNewerPermit() throws Exception {
    WorkflowClient client = ruleAbandon.getWorkflowClient();
    String taskQueue = ruleAbandon.getTaskQueue();

    WorkflowStub workflow = startWorkflow(client, taskQueue, "retrythree-wf", "retrythree");
    assertTrue(firstBlockStarted.await(10, TimeUnit.SECONDS));
    assertTrue(secondBlockStarted.await(15, TimeUnit.SECONDS));
    assertEquals(
        "attempts A and B must each hold and abandon their own permit",
        2,
        retryBlockInvocations.get());
    // Both attempts abandon their own permits: each is released exactly once.
    long deadline = System.currentTimeMillis() + 15_000;
    while (slotSupplier.releasedCount.get() < 2 && System.currentTimeMillis() < deadline) {
      Thread.sleep(50);
    }
    assertEquals(
        "attempts A and B must each abandon and release their own permit",
        2,
        slotSupplier.releasedCount.get());

    // Attempt C reserves a freed permit but no executor thread is available: both workers are
    // abandoned zombies. The bounded offer exhausts and the execution fails as a terminal
    // scheduleToStart timeout; C never enters user code.
    try {
      workflow.getResult(30, TimeUnit.SECONDS, String.class);
      fail("workflow should have failed with a scheduleToStart timeout");
    } catch (WorkflowFailedException e) {
      assertTrue("expected timeout but got: " + e, hasTimeoutFailure(e));
    }
    assertFalse(
        "attempt C must never enter user code while all threads are abandoned",
        thirdBlockStarted.await(3, TimeUnit.SECONDS));
    assertEquals(2, retryBlockInvocations.get());
    assertEquals(
        "every reserved permit must be released exactly once",
        slotSupplier.reservedCount.get(),
        slotSupplier.releasedCount.get());
  }

  /**
   * With abandonment disabled, a retry waits for the timed-out attempt's permit: the retry's slot
   * reservation blocks until the first attempt returns, and the stale attempt still releases its
   * own permit exactly once even though a newer attempt owns the shared context state.
   */
  @Test(timeout = 60_000)
  public void disabledAbandonmentStaleAttemptStillReleasesOwnPermit() throws Exception {
    WorkflowClient client = ruleNoAbandon.getWorkflowClient();
    String taskQueue = ruleNoAbandon.getTaskQueue();

    WorkflowStub workflow = startWorkflow(client, taskQueue, "noab-retry", "retryblock");
    assertTrue(firstBlockStarted.await(10, TimeUnit.SECONDS));

    // Attempt 1 times out while blocked; with abandonment disabled the retry's reservation waits
    // for the single slot until attempt 1's blocked user code returns.
    Thread.sleep(3500);
    assertEquals(
        "retry must not have started while the permit is still held",
        1,
        retryBlockInvocations.get());

    firstBlockReturn.countDown();
    assertTrue(secondBlockStarted.await(15, TimeUnit.SECONDS));
    secondBlockReturn.countDown();
    assertEquals("retryblock", workflow.getResult(30, TimeUnit.SECONDS, String.class));
    assertEquals(
        "every reserved permit must be released exactly once",
        slotSupplier.reservedCount.get(),
        slotSupplier.releasedCount.get());
    assertEquals(2, retryBlockInvocations.get());
  }

  /**
   * A timeout that loses the terminal-completion race must not release a permit: an activity that
   * completes normally before scheduleToClose fires leaves accounting untouched.
   */
  @Test(timeout = 90_000)
  public void losingTimeoutCallbackDoesNotAbandon() throws Exception {
    WorkflowClient client = ruleAbandon.getWorkflowClient();
    String taskQueue = ruleAbandon.getTaskQueue();

    // "stc-quick" completes immediately; its 2s scheduleToClose timeout then fires but loses the
    // callback race and must not release anything.
    WorkflowStub workflow = startWorkflow(client, taskQueue, "stc-quick-wf", "stc-quick");
    assertEquals("stc-quick", workflow.getResult(30, TimeUnit.SECONDS, String.class));

    // Wait past the scheduleToClose deadline so the losing handler ran.
    Thread.sleep(3_000);
    assertEquals(1, slotSupplier.reservedCount.get());
    assertEquals(
        "a timeout that lost the completion released a permit",
        1,
        slotSupplier.releasedCount.get());
  }

  /**
   * A workflow task that fails while a local activity is still running discards the run handler and
   * its completion queue without cancelling the in-flight local activity. On retry, replay
   * redispatches the same logical local activity: the second execution (E2) enters user code while
   * the orphaned first execution (E1) is still blocked. The recorded marker must contain E2's
   * result; E1's late result lands in the closed handler's queue and is dropped.
   */
  @Test(timeout = 90_000)
  public void workflowTaskFailureCausesConcurrentDuplicateLocalActivityExecution()
      throws Exception {
    WorkflowClient client = ruleDup.getWorkflowClient();
    String taskQueue = ruleDup.getTaskQueue();

    try {
      WorkflowStub workflow =
          client.newUntypedWorkflowStub(
              "TestWorkflow",
              WorkflowOptions.newBuilder().setTaskQueue(taskQueue).setWorkflowId("dup-wf").build());
      workflow.start("dup");

      // E1 entered user code and blocked; the killer activity then fails the workflow task.
      assertTrue(dupFirstStarted.await(15, TimeUnit.SECONDS));

      // The retried workflow task replayed and redispatched the local activity. Both physical
      // executions must be inside user code while the release latch is still closed.
      assertTrue(
          "second local activity execution did not start while the first was still blocked",
          dupBothStarted.await(30, TimeUnit.SECONDS));
      assertEquals("release latch must still be closed", 1, dupRelease.getCount());
      assertEquals(2, dupInvocations.get());

      // Same logical local activity, distinct physical executions.
      assertEquals(
          "both invocations must share the same logical activity id",
          dupActivityIdByInvocation.get(1),
          dupActivityIdByInvocation.get(2));
      assertNotEquals(
          "concurrent invocations must run on different executor threads",
          dupThreadByInvocation.get(1),
          dupThreadByInvocation.get(2));

      dupRelease.countDown();
      assertEquals(
          "the redispatched execution's result must reach the workflow",
          "block-2/kill",
          workflow.getResult(30, TimeUnit.SECONDS, String.class));

      // The workflow task failure is observable in history, and the marker for the local
      // activity id records E2's result. Other local activity markers (LA-kill) may exist.
      String activityId = dupActivityIdByInvocation.get(2);
      int wftFailures = 0;
      int blockMarkers = 0;
      String markerResult = null;
      GetWorkflowExecutionHistoryResponse history =
          client
              .getWorkflowServiceStubs()
              .blockingStub()
              .getWorkflowExecutionHistory(
                  GetWorkflowExecutionHistoryRequest.newBuilder()
                      .setNamespace(client.getOptions().getNamespace())
                      .setExecution(WorkflowExecution.newBuilder().setWorkflowId("dup-wf").build())
                      .build());
      for (HistoryEvent event : history.getHistory().getEventsList()) {
        if (EventType.EVENT_TYPE_WORKFLOW_TASK_FAILED.equals(event.getEventType())) {
          wftFailures++;
        }
        if (LocalActivityMarkerUtils.hasLocalActivityStructure(event)) {
          String markerActivityId =
              LocalActivityMarkerUtils.getActivityId(event.getMarkerRecordedEventAttributes());
          if (activityId.equals(markerActivityId)) {
            blockMarkers++;
            Payloads resultPayloads =
                LocalActivityMarkerUtils.getResult(event.getMarkerRecordedEventAttributes());
            markerResult =
                DefaultDataConverter.STANDARD_INSTANCE.fromPayloads(
                    0, java.util.Optional.of(resultPayloads), String.class, String.class);
          }
        }
      }
      assertTrue("expected at least one workflow task failure", wftFailures >= 1);
      assertEquals(1, blockMarkers);
      assertEquals(
          "the recorded marker must contain the redispatched execution's result",
          "block-2",
          markerResult);

      // Two grants for LA-block + two for LA-kill, each released exactly once.
      long deadline = System.currentTimeMillis() + 10_000;
      while (dupSlotSupplier.releasedCount.get() != dupSlotSupplier.reservedCount.get()
          && System.currentTimeMillis() < deadline) {
        Thread.sleep(50);
      }
      assertEquals(
          "every reserved permit must be released exactly once",
          dupSlotSupplier.reservedCount.get(),
          dupSlotSupplier.releasedCount.get());
      assertEquals(4, dupSlotSupplier.reservedCount.get());
    } finally {
      // Bounded activity waits already protect this, but release early so a failed assertion
      // cannot leave blocked non-daemon executor threads behind.
      dupRelease.countDown();
    }
  }

  private WorkflowStub startWorkflow(
      WorkflowClient client, String taskQueue, String workflowId, String input) {
    WorkflowStub workflow =
        client.newUntypedWorkflowStub(
            "TestWorkflow",
            WorkflowOptions.newBuilder().setTaskQueue(taskQueue).setWorkflowId(workflowId).build());
    workflow.start(input);
    return workflow;
  }

  private static boolean hasTimeoutFailure(Throwable e) {
    while (e != null) {
      if (e instanceof TimeoutFailure) {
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
    private final CountDownLatch firstStarted;
    private final CountDownLatch firstReturn;
    private final CountDownLatch secondStarted;
    private final CountDownLatch secondReturn;
    private final CountDownLatch thirdStarted;
    private final Map<String, String> threadByInput;
    private final AtomicInteger retryBlockInvocations;

    public TestActivityImpl(
        CountDownLatch firstStarted,
        CountDownLatch firstReturn,
        CountDownLatch secondStarted,
        CountDownLatch secondReturn,
        CountDownLatch thirdStarted,
        Map<String, String> threadByInput,
        AtomicInteger retryBlockInvocations) {
      this.firstStarted = firstStarted;
      this.firstReturn = firstReturn;
      this.secondStarted = secondStarted;
      this.secondReturn = secondReturn;
      this.thirdStarted = thirdStarted;
      this.threadByInput = threadByInput;
      this.retryBlockInvocations = retryBlockInvocations;
    }

    @Override
    public String execute(String input) {
      threadByInput.put(input, Thread.currentThread().getName());
      if ("block".equals(input)) {
        firstStarted.countDown();
        await(firstReturn);
        threadByInput.put("block-done", Thread.currentThread().getName());
      } else if ("block2".equals(input)) {
        secondStarted.countDown();
        await(secondReturn);
      } else if ("retryblock".equals(input) || "retrythree".equals(input)) {
        int invocation = retryBlockInvocations.incrementAndGet();
        if (invocation == 1) {
          firstStarted.countDown();
          await(firstReturn);
        } else if (invocation == 2) {
          secondStarted.countDown();
          await(secondReturn);
        } else {
          thirdStarted.countDown();
        }
      }
      return input;
    }

    private void await(CountDownLatch latch) {
      try {
        // Bounded so the test can never leave a blocked activity behind on failure.
        latch.await(30, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  @ActivityInterface
  public interface DupActivity {
    @ActivityMethod
    String block(String input);

    @ActivityMethod
    String kill(String input);
  }

  public static class DupActivityImpl implements DupActivity {
    private final CountDownLatch firstStarted;
    private final CountDownLatch bothStarted;
    private final CountDownLatch release;
    private final AtomicInteger invocations;
    private final AtomicBoolean failOnce;
    private final Map<Integer, String> threadByInvocation;
    private final Map<Integer, String> activityIdByInvocation;

    public DupActivityImpl(
        CountDownLatch firstStarted,
        CountDownLatch bothStarted,
        CountDownLatch release,
        AtomicInteger invocations,
        AtomicBoolean failOnce,
        Map<Integer, String> threadByInvocation,
        Map<Integer, String> activityIdByInvocation) {
      this.firstStarted = firstStarted;
      this.bothStarted = bothStarted;
      this.release = release;
      this.invocations = invocations;
      this.failOnce = failOnce;
      this.threadByInvocation = threadByInvocation;
      this.activityIdByInvocation = activityIdByInvocation;
    }

    @Override
    public String block(String input) {
      int invocation = invocations.incrementAndGet();
      threadByInvocation.put(invocation, Thread.currentThread().getName());
      activityIdByInvocation.put(
          invocation, Activity.getExecutionContext().getInfo().getActivityId());
      firstStarted.countDown();
      bothStarted.countDown();
      await(release);
      return input + "-" + invocation;
    }

    @Override
    public String kill(String input) {
      // Fail the workflow task only after the first block execution entered user code.
      await(firstStarted);
      if (failOnce.compareAndSet(true, false)) {
        throw new Error("Simulated local activity processing failure");
      }
      return input;
    }

    private void await(CountDownLatch latch) {
      try {
        // Bounded so the test can never leave a blocked activity behind on failure.
        latch.await(30, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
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
              .setStartToCloseTimeout(
                  input.startsWith("tout-")
                          || "retryblock".equals(input)
                          || "retrythree".equals(input)
                      ? Duration.ofSeconds(2)
                      : Duration.ofSeconds(30))
              .setRetryOptions(
                  "retryblock".equals(input)
                      ? RetryOptions.newBuilder()
                          .setMaximumAttempts(2)
                          .setInitialInterval(Duration.ofMillis(100))
                          .build()
                      : "retrythree".equals(input)
                          ? RetryOptions.newBuilder()
                              .setMaximumAttempts(3)
                              .setInitialInterval(Duration.ofMillis(100))
                              .build()
                          : RetryOptions.newBuilder().setMaximumAttempts(1).build());
      if ("stc-quick".equals(input)) {
        options.setScheduleToCloseTimeout(Duration.ofSeconds(2));
      }
      TestActivity activity = Workflow.newLocalActivityStub(TestActivity.class, options.build());
      return activity.execute(input.startsWith("tout-") ? input.substring(5) : input);
    }
  }

  /**
   * Schedules two local activities in parallel. {@code block} runs the blocking activity whose
   * execution is orphaned by a workflow task failure; {@code kill} produces that failure.
   */
  public static class DupWorkflowImpl implements TestWorkflow {
    @Override
    public String testWorkflow(String input) {
      DupActivity activities =
          Workflow.newLocalActivityStub(
              DupActivity.class,
              LocalActivityOptions.newBuilder()
                  .setStartToCloseTimeout(Duration.ofSeconds(30))
                  .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(1).build())
                  .build());
      Promise<String> block = Async.function(() -> activities.block("block"));
      Promise<String> kill = Async.function(() -> activities.kill("kill"));
      return block.get() + "/" + kill.get();
    }
  }
}
