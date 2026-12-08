package io.temporal.worker;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;

import io.temporal.worker.tuning.*;
import java.time.Duration;
import org.junit.Test;

public class WorkerOptionsTest {
  @Test
  public void build() {
    WorkerOptions.Builder builder =
        WorkerOptions.newBuilder()
            .setMaxConcurrentActivityExecutionSize(10)
            .setMaxConcurrentLocalActivityExecutionSize(11)
            .setPreferredVersionProvider((input) -> null);

    verifyBuild(builder.build());
    verifyBuild(builder.validateAndBuildWithDefaults());
  }

  private void verifyBuild(WorkerOptions options) {
    assertEquals(10, options.getMaxConcurrentActivityExecutionSize());
    assertEquals(11, options.getMaxConcurrentLocalActivityExecutionSize());
    assertEquals(3, options.getMaxEagerActivityReservationsPerWorkflowTask());
    assertNotNull(options.getPreferredVersionProvider());
  }

  @Test
  public void payloadErrorLimitIsEnforcedByDefaultAndCanBeDisabled() {
    assertFalse(WorkerOptions.newBuilder().build().isPayloadErrorLimitDisabled());

    WorkerOptions disabled = WorkerOptions.newBuilder().setDisablePayloadErrorLimit(true).build();
    assertTrue(disabled.isPayloadErrorLimitDisabled());
    assertTrue(WorkerOptions.newBuilder(disabled).build().isPayloadErrorLimitDisabled());
    assertTrue(
        WorkerOptions.newBuilder(disabled)
            .validateAndBuildWithDefaults()
            .isPayloadErrorLimitDisabled());
    assertNotEquals(WorkerOptions.newBuilder().build(), disabled);
  }

  @Test
  public void verifyWorkerOptionsEquality() {
    WorkerOptions w1 = WorkerOptions.newBuilder().build();
    WorkerOptions w2 = WorkerOptions.newBuilder().build();
    assertEquals(w1, w2);
  }

  @Test
  public void verifyNewBuilderFromExistingWorkerOptions() {
    PreferredVersionProvider preferredVersionProvider = mock(PreferredVersionProvider.class);
    @SuppressWarnings("deprecation")
    WorkerOptions w1 =
        WorkerOptions.newBuilder()
            .setMaxWorkerActivitiesPerSecond(100)
            .setMaxConcurrentActivityExecutionSize(1000)
            .setMaxConcurrentWorkflowTaskExecutionSize(500)
            .setMaxConcurrentLocalActivityExecutionSize(200)
            .setMaxConcurrentNexusExecutionSize(300)
            .setWorkerTuner(mock(WorkerTuner.class))
            .setMaxTaskQueueActivitiesPerSecond(50)
            .setMaxConcurrentWorkflowTaskPollers(4)
            .setMaxConcurrentActivityTaskPollers(3)
            .setMaxConcurrentNexusTaskPollers(6)
            .setLocalActivityWorkerOnly(false)
            .setDefaultDeadlockDetectionTimeout(2)
            .setMaxHeartbeatThrottleInterval(Duration.ofSeconds(10))
            .setDefaultHeartbeatThrottleInterval(Duration.ofSeconds(7))
            .setStickyQueueScheduleToStartTimeout(Duration.ofSeconds(60))
            .setDisableEagerExecution(false)
            .setMaxEagerActivityReservationsPerWorkflowTask(17)
            .setUseBuildIdForVersioning(false)
            .setBuildId("build-id")
            .setStickyTaskQueueDrainTimeout(Duration.ofSeconds(15))
            .setIdentity("worker-identity")
            .setAllowActivityHeartbeatDuringShutdown(true)
            .setPreferredVersionProvider(preferredVersionProvider)
            .build();

    WorkerOptions w2 = WorkerOptions.newBuilder(w1).build();

    assertEquals(w1.getMaxWorkerActivitiesPerSecond(), w2.getMaxWorkerActivitiesPerSecond(), 0);
    assertEquals(
        w1.getMaxConcurrentActivityExecutionSize(), w2.getMaxConcurrentActivityExecutionSize());
    assertEquals(
        w1.getMaxConcurrentWorkflowTaskExecutionSize(),
        w2.getMaxConcurrentWorkflowTaskExecutionSize());
    assertEquals(
        w1.getMaxConcurrentLocalActivityExecutionSize(),
        w2.getMaxConcurrentLocalActivityExecutionSize());
    assertEquals(w1.getMaxConcurrentNexusExecutionSize(), w2.getMaxConcurrentNexusExecutionSize());
    assertSame(w1.getWorkerTuner(), w2.getWorkerTuner());
    assertEquals(
        w1.getMaxTaskQueueActivitiesPerSecond(), w2.getMaxTaskQueueActivitiesPerSecond(), 0);
    assertEquals(
        w1.getMaxConcurrentWorkflowTaskPollers(), w2.getMaxConcurrentWorkflowTaskPollers());
    assertEquals(
        w1.getMaxConcurrentActivityTaskPollers(), w2.getMaxConcurrentActivityTaskPollers());
    assertEquals(w1.getMaxConcurrentNexusTaskPollers(), w2.getMaxConcurrentNexusTaskPollers());
    assertEquals(w1.isLocalActivityWorkerOnly(), w2.isLocalActivityWorkerOnly());
    assertEquals(w1.getMaxHeartbeatThrottleInterval(), w2.getMaxHeartbeatThrottleInterval());
    assertEquals(
        w1.getDefaultHeartbeatThrottleInterval(), w2.getDefaultHeartbeatThrottleInterval());
    assertEquals(
        w1.getStickyQueueScheduleToStartTimeout(), w2.getStickyQueueScheduleToStartTimeout());
    assertEquals(w1.isEagerExecutionDisabled(), w2.isEagerExecutionDisabled());
    assertEquals(
        w1.getMaxEagerActivityReservationsPerWorkflowTask(),
        w2.getMaxEagerActivityReservationsPerWorkflowTask());
    assertEquals(w1.isUsingBuildIdForVersioning(), w2.isUsingBuildIdForVersioning());
    assertEquals(w1.getBuildId(), w2.getBuildId());
    assertEquals(w1.getStickyTaskQueueDrainTimeout(), w2.getStickyTaskQueueDrainTimeout());
    assertEquals(w1.getIdentity(), w2.getIdentity());
    assertEquals(
        w1.getAllowActivityHeartbeatDuringShutdown(), w2.getAllowActivityHeartbeatDuringShutdown());
    assertSame(w1.getPreferredVersionProvider(), w2.getPreferredVersionProvider());
  }

  @Test
  public void canBuildMixedSlotSupplierTuner() {
    ResourceBasedController resourceController =
        ResourceBasedController.newSystemInfoController(
            ResourceBasedControllerOptions.newBuilder(0.5, 0.5).build());

    SlotSupplier<WorkflowSlotInfo> workflowTaskSlotSupplier = new FixedSizeSlotSupplier<>(10);
    SlotSupplier<ActivitySlotInfo> activityTaskSlotSupplier =
        ResourceBasedSlotSupplier.createForActivity(
            resourceController, ResourceBasedTuner.DEFAULT_ACTIVITY_SLOT_OPTIONS);
    SlotSupplier<LocalActivitySlotInfo> localActivitySlotSupplier =
        ResourceBasedSlotSupplier.createForLocalActivity(
            resourceController, ResourceBasedTuner.DEFAULT_ACTIVITY_SLOT_OPTIONS);
    SlotSupplier<NexusSlotInfo> nexusSlotSupplier = new FixedSizeSlotSupplier<>(10);

    WorkerOptions.newBuilder()
        .setWorkerTuner(
            new CompositeTuner(
                workflowTaskSlotSupplier,
                activityTaskSlotSupplier,
                localActivitySlotSupplier,
                nexusSlotSupplier))
        .build();
  }

  @Test
  public void throwsIfResourceControllerIsNotSame() {
    ResourceBasedController resourceController1 =
        ResourceBasedController.newSystemInfoController(
            ResourceBasedControllerOptions.newBuilder(0.5, 0.5).build());
    ResourceBasedController resourceController2 =
        ResourceBasedController.newSystemInfoController(
            ResourceBasedControllerOptions.newBuilder(0.2, 0.3).build());

    SlotSupplier<WorkflowSlotInfo> workflowTaskSlotSupplier = new FixedSizeSlotSupplier<>(10);
    SlotSupplier<ActivitySlotInfo> activityTaskSlotSupplier =
        ResourceBasedSlotSupplier.createForActivity(
            resourceController1, ResourceBasedTuner.DEFAULT_ACTIVITY_SLOT_OPTIONS);
    SlotSupplier<LocalActivitySlotInfo> localActivitySlotSupplier =
        ResourceBasedSlotSupplier.createForLocalActivity(
            resourceController2, ResourceBasedTuner.DEFAULT_ACTIVITY_SLOT_OPTIONS);
    SlotSupplier<NexusSlotInfo> nexusSlotSupplier = new FixedSizeSlotSupplier<>(10);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CompositeTuner(
                workflowTaskSlotSupplier,
                activityTaskSlotSupplier,
                localActivitySlotSupplier,
                nexusSlotSupplier));
  }

  @Test
  public void validateAndBuildWithDefaultsDoesNotSetPollerDefaultsWhenBehaviorIsSet() {
    WorkerOptions options =
        WorkerOptions.newBuilder()
            .setWorkflowTaskPollersBehavior(new PollerBehaviorAutoscaling())
            .setActivityTaskPollersBehavior(new PollerBehaviorAutoscaling())
            .setNexusTaskPollersBehavior(new PollerBehaviorAutoscaling())
            .validateAndBuildWithDefaults();

    assertEquals(0, options.getMaxConcurrentWorkflowTaskPollers());
    assertEquals(0, options.getMaxConcurrentActivityTaskPollers());
    assertEquals(0, options.getMaxConcurrentNexusTaskPollers());
    assertNotNull(options.getWorkflowTaskPollersBehavior());
    assertNotNull(options.getActivityTaskPollersBehavior());
    assertNotNull(options.getNexusTaskPollersBehavior());
  }

  @Test
  public void validateAndBuildWithDefaultsIsIdempotentWithPollerBehavior() {
    WorkerOptions first =
        WorkerOptions.newBuilder()
            .setWorkflowTaskPollersBehavior(new PollerBehaviorAutoscaling())
            .validateAndBuildWithDefaults();
    WorkerOptions second = WorkerOptions.newBuilder(first).validateAndBuildWithDefaults();

    assertEquals(0, second.getMaxConcurrentWorkflowTaskPollers());
    assertNotNull(second.getWorkflowTaskPollersBehavior());
  }

  @Test
  public void setUsingVirtualThreadsEnablesAllWorkers() {
    WorkerOptions options = WorkerOptions.newBuilder().setUsingVirtualThreads(true).build();
    assertTrue(options.isUsingVirtualThreadsOnWorkflowWorker());
    assertTrue(options.isUsingVirtualThreadsOnActivityWorker());
    assertTrue(options.isUsingVirtualThreadsOnLocalActivityWorker());
    assertTrue(options.isUsingVirtualThreadsOnNexusWorker());
  }

  @Test
  public void perWorkerVirtualThreadOptionsAreIndependent() {
    WorkerOptions workflowOnly =
        WorkerOptions.newBuilder().setUsingVirtualThreadsOnWorkflowWorker(true).build();
    assertTrue(workflowOnly.isUsingVirtualThreadsOnWorkflowWorker());
    assertFalse(workflowOnly.isUsingVirtualThreadsOnActivityWorker());
    assertFalse(workflowOnly.isUsingVirtualThreadsOnLocalActivityWorker());
    assertFalse(workflowOnly.isUsingVirtualThreadsOnNexusWorker());

    WorkerOptions activityOnly =
        WorkerOptions.newBuilder().setUsingVirtualThreadsOnActivityWorker(true).build();
    assertFalse(activityOnly.isUsingVirtualThreadsOnWorkflowWorker());
    assertTrue(activityOnly.isUsingVirtualThreadsOnActivityWorker());
    assertFalse(activityOnly.isUsingVirtualThreadsOnLocalActivityWorker());
    assertFalse(activityOnly.isUsingVirtualThreadsOnNexusWorker());

    WorkerOptions localActivityOnly =
        WorkerOptions.newBuilder().setUsingVirtualThreadsOnLocalActivityWorker(true).build();
    assertFalse(localActivityOnly.isUsingVirtualThreadsOnWorkflowWorker());
    assertFalse(localActivityOnly.isUsingVirtualThreadsOnActivityWorker());
    assertTrue(localActivityOnly.isUsingVirtualThreadsOnLocalActivityWorker());
    assertFalse(localActivityOnly.isUsingVirtualThreadsOnNexusWorker());

    WorkerOptions nexusOnly =
        WorkerOptions.newBuilder().setUsingVirtualThreadsOnNexusWorker(true).build();
    assertFalse(nexusOnly.isUsingVirtualThreadsOnWorkflowWorker());
    assertFalse(nexusOnly.isUsingVirtualThreadsOnActivityWorker());
    assertFalse(nexusOnly.isUsingVirtualThreadsOnLocalActivityWorker());
    assertTrue(nexusOnly.isUsingVirtualThreadsOnNexusWorker());
  }

  @Test
  public void verifyMaxTaskQueuePerSecondsDisablesEagerExecution() {
    // Verify that by default eager execution is enabled
    WorkerOptions w1 = WorkerOptions.newBuilder().build();
    assertFalse(w1.isEagerExecutionDisabled());
    // Verify that setting maxTaskQueueActivitiesPerSecond disables eager
    WorkerOptions w2 = WorkerOptions.newBuilder().setMaxTaskQueueActivitiesPerSecond(2.0).build();
    assertTrue(w2.isEagerExecutionDisabled());
  }

  @Test
  public void rejectsNegativeLocalActivityMaxAbandonedExecutions() {
    IllegalStateException exception =
        assertThrows(
            IllegalStateException.class,
            () ->
                WorkerOptions.newBuilder()
                    .setLocalActivityMaxAbandonedExecutions(-1)
                    .validateAndBuildWithDefaults());
    assertEquals("negative localActivityMaxAbandonedExecutions", exception.getMessage());
  }

  @Test
  public void acceptsZeroLocalActivityMaxAbandonedExecutions() {
    WorkerOptions options =
        WorkerOptions.newBuilder()
            .setLocalActivityAbandonTimedOutExecutions(true)
            .setLocalActivityMaxAbandonedExecutions(0)
            .validateAndBuildWithDefaults();
    assertTrue(options.getLocalActivityAbandonTimedOutExecutions());
    assertEquals(0, options.getLocalActivityMaxAbandonedExecutions());
  }

  private static void assertDefaultLocalActivityScheduleToStartTimeoutRejected(Duration timeout) {
    IllegalStateException exception =
        assertThrows(
            IllegalStateException.class,
            () ->
                WorkerOptions.newBuilder()
                    .setDefaultLocalActivityScheduleToStartTimeout(timeout)
                    .validateAndBuildWithDefaults());
    assertEquals(
        "defaultLocalActivityScheduleToStartTimeout must be at least one millisecond",
        exception.getMessage());
  }

  @Test
  public void rejectsNegativeDefaultLocalActivityScheduleToStartTimeout() {
    assertDefaultLocalActivityScheduleToStartTimeoutRejected(Duration.ofMillis(-1));
  }

  @Test
  public void rejectsZeroDefaultLocalActivityScheduleToStartTimeout() {
    assertDefaultLocalActivityScheduleToStartTimeoutRejected(Duration.ZERO);
  }

  /** The runtime timer uses {@code toMillis()}, which turns a sub-millisecond duration into 0. */
  @Test
  public void rejectsSubMillisecondDefaultLocalActivityScheduleToStartTimeout() {
    assertDefaultLocalActivityScheduleToStartTimeoutRejected(Duration.ofNanos(1));
    assertDefaultLocalActivityScheduleToStartTimeoutRejected(Duration.ofNanos(999_999));
  }

  @Test
  public void acceptsUnsetAndPositiveDefaultLocalActivityScheduleToStartTimeout() {
    assertNull(
        WorkerOptions.newBuilder()
            .validateAndBuildWithDefaults()
            .getDefaultLocalActivityScheduleToStartTimeout());
    assertNull(
        WorkerOptions.newBuilder()
            .setDefaultLocalActivityScheduleToStartTimeout(null)
            .validateAndBuildWithDefaults()
            .getDefaultLocalActivityScheduleToStartTimeout());
    for (Duration timeout : new Duration[] {Duration.ofMillis(1), Duration.ofSeconds(5)}) {
      assertEquals(
          timeout,
          WorkerOptions.newBuilder()
              .setDefaultLocalActivityScheduleToStartTimeout(timeout)
              .validateAndBuildWithDefaults()
              .getDefaultLocalActivityScheduleToStartTimeout());
    }
  }

  @Test
  public void rejectsNonPositiveMaxEagerActivityReservationsPerWorkflowTask() {
    for (int value : new int[] {0, -1}) {
      IllegalStateException exception =
          assertThrows(
              IllegalStateException.class,
              () ->
                  WorkerOptions.newBuilder()
                      .setMaxEagerActivityReservationsPerWorkflowTask(value)
                      .validateAndBuildWithDefaults());
      assertEquals(
          "maxEagerActivityReservationsPerWorkflowTask must be positive; use "
              + "setDisableEagerExecution(true) to disable eager activity execution",
          exception.getMessage());
    }
  }
}
