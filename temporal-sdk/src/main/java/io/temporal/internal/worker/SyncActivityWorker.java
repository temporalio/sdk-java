package io.temporal.internal.worker;

import io.temporal.client.WorkflowClient;
import io.temporal.internal.activity.ActivityExecutionContextFactoryImpl;
import io.temporal.internal.activity.ActivityTaskHandlerImpl;
import io.temporal.worker.tuning.ActivitySlotInfo;
import io.temporal.worker.tuning.SlotSupplier;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nonnull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Activity worker that supports POJO activity implementations. */
public class SyncActivityWorker implements SuspendableWorker {
  private static final Logger log = LoggerFactory.getLogger(SyncActivityWorker.class);
  private static final Duration HEARTBEAT_EXECUTOR_SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);

  private final String identity;
  private final String namespace;
  private final String taskQueue;

  private final ScheduledThreadPoolExecutor heartbeatExecutor;
  private final ActivityExecutionContextFactoryImpl activityExecutionContextFactory;
  private final ActivityTaskHandlerImpl taskHandler;
  private final ActivityWorker worker;
  private final boolean allowActivityHeartbeatDuringShutdown;

  public SyncActivityWorker(
      WorkflowClient client,
      String namespace,
      String taskQueue,
      double taskQueueActivitiesPerSecond,
      SingleWorkerOptions options,
      SlotSupplier<ActivitySlotInfo> slotSupplier,
      @Nonnull NamespaceCapabilities namespaceCapabilities) {
    this.identity = options.getIdentity();
    this.namespace = namespace;
    this.taskQueue = taskQueue;
    this.allowActivityHeartbeatDuringShutdown = options.getAllowActivityHeartbeatDuringShutdown();

    this.heartbeatExecutor =
        new ScheduledThreadPoolExecutor(
            4,
            new ExecutorThreadFactory(
                WorkerThreadsNameHelper.getActivityHeartbeatThreadPrefix(namespace, taskQueue),
                // TODO we currently don't have an uncaught exception handler to pass here on
                // options,
                // the closest thing is options.getPollerOptions().getUncaughtExceptionHandler(),
                // but it's pollerOptions, not heartbeat.
                null));
    // A scheduled heartbeat must not hold up the termination of the executor. A graceful shutdown
    // sends the heartbeats held back by throttling before it shuts the executor down.
    heartbeatExecutor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    this.activityExecutionContextFactory =
        new ActivityExecutionContextFactoryImpl(
            client,
            identity,
            namespace,
            options.getMaxHeartbeatThrottleInterval(),
            options.getDefaultHeartbeatThrottleInterval(),
            options.getDataConverter(),
            heartbeatExecutor,
            options.getExternalStorageRunner(),
            () -> options.payloadErrorLimits(namespaceCapabilities));
    this.taskHandler =
        new ActivityTaskHandlerImpl(
            namespace,
            taskQueue,
            options.getDataConverter(),
            activityExecutionContextFactory,
            options.getWorkerInterceptors(),
            options.getContextPropagators());
    this.worker =
        new ActivityWorker(
            client.getWorkflowServiceStubs(),
            namespace,
            taskQueue,
            taskQueueActivitiesPerSecond,
            options,
            taskHandler,
            slotSupplier,
            namespaceCapabilities);
  }

  public void registerActivityImplementations(Object... activitiesImplementation) {
    taskHandler.registerActivityImplementations(activitiesImplementation);
  }

  @Override
  public boolean start() {
    return worker.start();
  }

  @Override
  public CompletableFuture<Void> shutdown(ShutdownManager shutdownManager, boolean interruptTasks) {
    CompletableFuture<Void> shutdownFuture;
    if (allowActivityHeartbeatDuringShutdown && !interruptTasks) {
      // we want to shut down heartbeatExecutor only after all outstanding activity tasks have
      // finished executing, so in-flight activities can keep heartbeating during the shutdown
      shutdownFuture =
          worker
              .shutdown(shutdownManager, interruptTasks)
              .thenCompose(r -> shutdownHeartbeatExecutor(shutdownManager, interruptTasks));
    } else {
      // we want to shut down heartbeatExecutor before activity worker, so in-flight activities
      // could get an ActivityWorkerShutdownException from their heartbeat
      shutdownFuture =
          shutdownHeartbeatExecutor(shutdownManager, interruptTasks)
              .thenCompose(r -> worker.shutdown(shutdownManager, interruptTasks));
    }
    return shutdownFuture.exceptionally(
        e -> {
          log.error("[BUG] Unexpected exception during shutdown", e);
          return null;
        });
  }

  private CompletableFuture<Void> shutdownHeartbeatExecutor(
      ShutdownManager shutdownManager, boolean interruptTasks) {
    String executorName = this + "#heartbeatExecutor";
    if (interruptTasks) {
      return shutdownManager.shutdownExecutor(
          heartbeatExecutor, executorName, HEARTBEAT_EXECUTOR_SHUTDOWN_TIMEOUT);
    }
    // The heartbeats held back by throttling are sent before the shutdown, which would cancel them.
    return shutdownManager.shutdownExecutorAfter(
        activityExecutionContextFactory.flushHeartbeatsForShutdown(),
        heartbeatExecutor,
        executorName,
        HEARTBEAT_EXECUTOR_SHUTDOWN_TIMEOUT);
  }

  @Override
  public void awaitTermination(long timeout, TimeUnit unit) {
    long timeoutMillis = unit.toMillis(timeout);
    timeoutMillis = ShutdownManager.awaitTermination(worker, timeoutMillis);
    ShutdownManager.awaitTermination(heartbeatExecutor, timeoutMillis);
  }

  @Override
  public void suspendPolling() {
    worker.suspendPolling();
  }

  @Override
  public void resumePolling() {
    worker.resumePolling();
  }

  @Override
  public boolean isSuspended() {
    return worker.isSuspended();
  }

  @Override
  public boolean isShutdown() {
    return worker.isShutdown();
  }

  @Override
  public boolean isTerminated() {
    return worker.isTerminated() && heartbeatExecutor.isTerminated();
  }

  @Override
  public WorkerLifecycleState getLifecycleState() {
    WorkerLifecycleState lifecycleState = worker.getLifecycleState();
    if (WorkerLifecycleState.TERMINATED.equals(lifecycleState)) {
      // return TERMINATED only if both worker and heartbeatExecutor are terminated
      return heartbeatExecutor.isTerminated()
          ? WorkerLifecycleState.TERMINATED
          : WorkerLifecycleState.SHUTDOWN;
    } else {
      return lifecycleState;
    }
  }

  public EagerActivityDispatcher getEagerActivityDispatcher() {
    return this.worker.getEagerActivityDispatcher();
  }

  public boolean isAnyTypeSupported() {
    return taskHandler.isAnyTypeSupported();
  }

  public boolean requestCancelActivity(byte[] taskToken) {
    return taskHandler.requestCancel(taskToken);
  }

  public TrackingSlotSupplier<ActivitySlotInfo> getSlotSupplier() {
    return worker.getSlotSupplier();
  }

  public TaskCounter getTaskCounter() {
    return worker.getTaskCounter();
  }

  public PollerOptions getPollerOptions() {
    return worker.getPollerOptions();
  }

  public PollerTracker getPollerTracker() {
    return worker.getPollerTracker();
  }

  @Override
  public String toString() {
    return String.format(
        "SyncActivityWorker{namespace=%s, taskQueue=%s, identity=%s}",
        namespace, taskQueue, identity);
  }
}
