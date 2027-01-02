package io.temporal.worker;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.base.Strings;
import com.uber.m3.tally.Scope;
import com.uber.m3.util.ImmutableMap;
import io.temporal.api.deployment.v1.WorkerDeploymentVersion;
import io.temporal.api.enums.v1.TaskQueueType;
import io.temporal.api.enums.v1.WorkerStatus;
import io.temporal.api.worker.v1.EnvironmentInfo;
import io.temporal.api.worker.v1.PluginInfo;
import io.temporal.api.worker.v1.StorageDriverInfo;
import io.temporal.api.worker.v1.WorkerHeartbeat;
import io.temporal.api.worker.v1.WorkerHostInfo;
import io.temporal.api.worker.v1.WorkerPollerInfo;
import io.temporal.api.worker.v1.WorkerSlotsInfo;
import io.temporal.api.workflowservice.v1.ShutdownWorkerRequest;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.common.Experimental;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.common.context.ContextPropagator;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.EncodedValues;
import io.temporal.failure.TemporalFailure;
import io.temporal.internal.client.WorkflowClientInternal;
import io.temporal.internal.logging.PrefixedMdc;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.sync.WorkflowInternal;
import io.temporal.internal.sync.WorkflowThreadExecutor;
import io.temporal.internal.worker.*;
import io.temporal.internal.worker.TaskCounter;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.payload.storage.StorageDriver;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.serviceclient.Version;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.worker.tuning.*;
import io.temporal.workflow.Functions;
import io.temporal.workflow.Functions.Func;
import io.temporal.workflow.WorkflowMethod;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hosts activity, nexus and workflow implementations. Uses long poll to receive workflow, activity
 * and nexus tasks and processes them in a correspondent thread pool.
 */
public final class Worker {
  private static final Logger log = LoggerFactory.getLogger(Worker.class);
  private final WorkerOptions options;
  private final String taskQueue;
  private final String workerInstanceKey = UUID.randomUUID().toString();
  private final List<WorkerPlugin> plugins;
  private final List<StorageDriverInfo> storageDrivers;
  private final WorkflowServiceStubs service;
  private final String namespace;
  private final String identity;
  private final String stickyTaskQueueName;
  final SyncWorkflowWorker workflowWorker;
  final SyncActivityWorker activityWorker;
  final SyncNexusWorker nexusWorker;
  private final AtomicBoolean started = new AtomicBoolean();
  private volatile boolean shuttingDown = false;
  private volatile Instant startTime;
  private final WorkflowClientOptions clientOptions;
  private final @Nonnull WorkflowExecutorCache cache;
  private final Map<String, TaskSnapshot> previousHeartbeatSnapshots = new ConcurrentHashMap<>();
  private volatile Supplier<WorkerHeartbeat> heartbeatSupplier;
  // Reported in every heartbeat (including the one embedded in ShutdownWorkerRequest) until the
  // server accepts one, then cleared so it is sent only once per worker.
  private final AtomicReference<EnvironmentInfo> pendingEnvironmentInfo = new AtomicReference<>();
  private final AtomicReference<Class<?>> kotlinImplementationClass = new AtomicReference<>();

  private static final class TaskSnapshot {
    final int processed;
    final int failed;

    TaskSnapshot(int processed, int failed) {
      this.processed = processed;
      this.failed = failed;
    }
  }

  /**
   * Creates worker that connects to an instance of the Temporal Service.
   *
   * @param client client to the Temporal Service endpoint.
   * @param taskQueue task queue name worker uses to poll. It uses this name for both workflow and
   *     activity task queue polls.
   * @param options Options (like {@link DataConverter} override) for configuring worker.
   * @param useStickyTaskQueue if sticky task queue should be used
   * @param workflowThreadExecutor workflow methods thread executor
   */
  Worker(
      WorkflowClient client,
      String taskQueue,
      WorkerFactoryOptions factoryOptions,
      WorkerOptions options,
      Scope metricsScope,
      @Nonnull WorkflowRunLockManager runLocks,
      @Nonnull WorkflowExecutorCache cache,
      boolean useStickyTaskQueue,
      WorkflowThreadExecutor workflowThreadExecutor,
      List<ContextPropagator> contextPropagators,
      @Nonnull List<WorkerPlugin> plugins,
      @Nonnull String workerGroupingKey,
      @Nonnull NamespaceCapabilities namespaceCapabilities) {

    Objects.requireNonNull(client, "client should not be null");
    Objects.requireNonNull(namespaceCapabilities, "namespaceCapabilities should not be null");
    this.plugins = Objects.requireNonNull(plugins, "plugins should not be null");
    Preconditions.checkArgument(
        !Strings.isNullOrEmpty(taskQueue), "taskQueue should not be an empty string");
    this.taskQueue = taskQueue;
    this.service = client.getWorkflowServiceStubs();
    this.options = WorkerOptions.newBuilder(options).validateAndBuildWithDefaults();
    WorkflowClientInternal clientInternal = (WorkflowClientInternal) client.getInternal();
    this.clientOptions =
        WorkflowClientOptions.newBuilder(client.getOptions())
            .setDataConverter(clientInternal.getInternalDataConverter())
            .build();
    this.cache = cache;
    this.storageDrivers = storageDriverInfos(clientOptions.getExternalStorage());
    factoryOptions = WorkerFactoryOptions.newBuilder(factoryOptions).validateAndBuildWithDefaults();
    String namespace = clientOptions.getNamespace();
    this.namespace = namespace;
    String workerControlTaskQueue =
        WorkerCommandTaskHandler.workerControlTaskQueue(namespace, workerGroupingKey);
    Map<String, String> tags =
        new ImmutableMap.Builder<String, String>(1).put(MetricsTag.TASK_QUEUE, taskQueue).build();
    Scope taggedScope = metricsScope.tagged(tags);
    ExternalStorageRunner externalStorageRunner =
        clientOptions.getExternalStorage() == null
            ? null
            : ExternalStorageRunner.create(
                clientOptions.getExternalStorage(),
                namespace,
                clientOptions.getPayloadCache(),
                taggedScope);

    // Poller types the user left at their default are auto-enrolled into poller autoscaling at
    // start() when the namespace advertises the PollerAutoscalingAutoEnroll capability. Eligibility
    // tracks whether the user called a poller setter (recorded on WorkerOptions.Builder), not the
    // resolved value, so a defaulted count of 5 is not mistaken for an explicit choice.
    boolean workflowTaskAutoEnrollEligible = this.options.isWorkflowTaskPollerAutoEnrollEligible();
    boolean activityTaskAutoEnrollEligible = this.options.isActivityTaskPollerAutoEnrollEligible();
    boolean nexusTaskAutoEnrollEligible = this.options.isNexusTaskPollerAutoEnrollEligible();

    SingleWorkerOptions activityOptions =
        toActivityOptions(
            factoryOptions,
            this.options,
            clientOptions,
            contextPropagators,
            taggedScope,
            workerInstanceKey,
            workerControlTaskQueue,
            externalStorageRunner,
            activityTaskAutoEnrollEligible);
    if (this.options.isLocalActivityWorkerOnly()) {
      activityWorker = null;
    } else {
      SlotSupplier<ActivitySlotInfo> activitySlotSupplier =
          this.options.getWorkerTuner() == null
              ? new FixedSizeSlotSupplier<>(this.options.getMaxConcurrentActivityExecutionSize())
              : this.options.getWorkerTuner().getActivityTaskSlotSupplier();
      attachMetricsToResourceController(taggedScope, activitySlotSupplier);

      activityWorker =
          new SyncActivityWorker(
              client,
              namespace,
              taskQueue,
              this.options.getMaxTaskQueueActivitiesPerSecond(),
              activityOptions,
              activitySlotSupplier,
              namespaceCapabilities);
    }

    EagerActivityDispatcher eagerActivityDispatcher =
        (activityWorker != null && !this.options.isEagerExecutionDisabled())
            ? activityWorker.getEagerActivityDispatcher()
            : new EagerActivityDispatcher.NoopEagerActivityDispatcher();

    SingleWorkerOptions nexusOptions =
        toNexusOptions(
            factoryOptions,
            this.options,
            clientOptions,
            contextPropagators,
            taggedScope,
            workerInstanceKey,
            workerControlTaskQueue,
            externalStorageRunner,
            nexusTaskAutoEnrollEligible);
    SlotSupplier<NexusSlotInfo> nexusSlotSupplier =
        this.options.getWorkerTuner() == null
            ? new FixedSizeSlotSupplier<>(this.options.getMaxConcurrentNexusExecutionSize())
            : this.options.getWorkerTuner().getNexusSlotSupplier();
    attachMetricsToResourceController(taggedScope, nexusSlotSupplier);

    nexusWorker =
        new SyncNexusWorker(
            client, namespace, taskQueue, nexusOptions, nexusSlotSupplier, namespaceCapabilities);

    SingleWorkerOptions singleWorkerOptions =
        toWorkflowWorkerOptions(
            factoryOptions,
            this.options,
            clientOptions,
            taskQueue,
            contextPropagators,
            taggedScope,
            workerInstanceKey,
            workerControlTaskQueue,
            externalStorageRunner,
            workflowTaskAutoEnrollEligible);
    SingleWorkerOptions localActivityOptions =
        toLocalActivityOptions(
            factoryOptions,
            this.options,
            clientOptions,
            contextPropagators,
            taggedScope,
            workerInstanceKey,
            workerControlTaskQueue,
            externalStorageRunner);

    SlotSupplier<WorkflowSlotInfo> workflowSlotSupplier =
        this.options.getWorkerTuner() == null
            ? new FixedSizeSlotSupplier<>(this.options.getMaxConcurrentWorkflowTaskExecutionSize())
            : this.options.getWorkerTuner().getWorkflowTaskSlotSupplier();
    attachMetricsToResourceController(taggedScope, workflowSlotSupplier);
    SlotSupplier<LocalActivitySlotInfo> localActivitySlotSupplier =
        this.options.getWorkerTuner() == null
            ? new FixedSizeSlotSupplier<>(this.options.getMaxConcurrentLocalActivityExecutionSize())
            : this.options.getWorkerTuner().getLocalActivitySlotSupplier();
    attachMetricsToResourceController(taggedScope, localActivitySlotSupplier);

    this.identity = singleWorkerOptions.getIdentity();
    this.stickyTaskQueueName =
        useStickyTaskQueue ? getStickyTaskQueueName(client.getOptions().getIdentity()) : null;

    workflowWorker =
        new SyncWorkflowWorker(
            client,
            namespace,
            taskQueue,
            singleWorkerOptions,
            localActivityOptions,
            runLocks,
            cache,
            stickyTaskQueueName,
            workflowThreadExecutor,
            eagerActivityDispatcher,
            this.options.getMaxEagerActivityReservationsPerWorkflowTask(),
            workflowSlotSupplier,
            localActivitySlotSupplier,
            namespaceCapabilities);
  }

  /**
   * Registers workflow implementation classes with a worker. Can be called multiple times to add
   * more types. A workflow implementation class must implement at least one interface with a method
   * annotated with {@link WorkflowMethod}. By default, the short name of the interface is used as a
   * workflow type that this worker supports.
   *
   * <p>Implementations that share a worker must implement different interfaces as a workflow type
   * is identified by the workflow interface, not by the implementation.
   *
   * <p>Use {@link io.temporal.workflow.DynamicWorkflow} implementation to implement many workflow
   * types dynamically. It can be useful for implementing DSL based workflows. Only a single type
   * that implements DynamicWorkflow can be registered per worker.
   *
   * @throws TypeAlreadyRegisteredException if one of the workflow types is already registered
   */
  public void registerWorkflowImplementationTypes(Class<?>... workflowImplementationClasses) {
    Preconditions.checkState(
        !started.get(),
        "registerWorkflowImplementationTypes is not allowed after worker has started");

    workflowWorker.registerWorkflowImplementationTypes(
        WorkflowImplementationOptions.newBuilder().build(), workflowImplementationClasses);
    recordKotlinImplementations(workflowImplementationClasses);
  }

  /**
   * Registers workflow implementation classes with a worker. Can be called multiple times to add
   * more types. A workflow implementation class must implement at least one interface with a method
   * annotated with {@link WorkflowMethod}. By default, the short name of the interface is used as a
   * workflow type that this worker supports.
   *
   * <p>Implementations that share a worker must implement different interfaces as a workflow type
   * is identified by the workflow interface, not by the implementation.
   *
   * <p>Use {@link io.temporal.workflow.DynamicWorkflow} implementation to implement many workflow
   * types dynamically. It can be useful for implementing DSL based workflows. Only a single type
   * that implements DynamicWorkflow can be registered per worker.
   *
   * @throws TypeAlreadyRegisteredException if one of the workflow types is already registered
   */
  public void registerWorkflowImplementationTypes(
      WorkflowImplementationOptions options, Class<?>... workflowImplementationClasses) {
    Preconditions.checkState(
        !started.get(),
        "registerWorkflowImplementationTypes is not allowed after worker has started");

    workflowWorker.registerWorkflowImplementationTypes(options, workflowImplementationClasses);
    recordKotlinImplementations(workflowImplementationClasses);
  }

  /**
   * Configures a factory to use when an instance of a workflow implementation is created.
   * !IMPORTANT to provide newly created instances, each time factory is applied.
   *
   * <p>Unless mocking a workflow execution use {@link
   * #registerWorkflowImplementationTypes(Class[])}.
   *
   * @param workflowInterface Workflow interface that this factory implements
   * @param factory factory that when called creates a new instance of the workflow implementation
   *     object.
   * @param <R> type of the workflow object to create
   * @throws TypeAlreadyRegisteredException if one of the workflow types is already registered
   * @deprecated use {@link #registerWorkflowImplementationFactory(Class, Func,
   *     WorkflowImplementationOptions)} instead
   */
  @VisibleForTesting
  @Deprecated
  public <R> void addWorkflowImplementationFactory(
      WorkflowImplementationOptions options, Class<R> workflowInterface, Func<R> factory) {
    registerWorkflowImplementationFactory(workflowInterface, factory, options);
  }

  /**
   * <font color="red"> This method may behave differently from your expectations! This method makes
   * any {@link Throwable} thrown from a Workflow code to fail the Workflow Execution.
   *
   * <p>By default, only throwing {@link TemporalFailure} or an exception of class explicitly
   * specified on {@link WorkflowImplementationOptions.Builder#setFailWorkflowExceptionTypes} fails
   * Workflow Execution. Other exceptions fail Workflow Task instead of the whole Workflow
   * Execution. It is designed so that an exception which is not expected by the user, doesn't fail
   * the Workflow Execution. Which allows the user to fix Workflow implementation and then continue
   * the execution from the point it got stuck.
   *
   * <p>This method is misaligned with other workflow implementation registration methods in this
   * aspect.
   *
   * @deprecated Use {@link #registerWorkflowImplementationFactory(Class, Func,
   *     WorkflowImplementationOptions)} with {@code
   *     WorkflowImplementationOptions.newBuilder().setFailWorkflowExceptionTypes(Throwable.class).build()}
   *     as a 3rd parameter to preserve the unexpected behavior of this method. <br>
   *     Or use {@link #registerWorkflowImplementationFactory(Class, Func)} with an expected
   *     behavior - Workflow Execution is failed only when a {@link TemporalFailure} subtype is
   *     thrown.
   */
  @VisibleForTesting
  @Deprecated
  public <R> void addWorkflowImplementationFactory(Class<R> workflowInterface, Func<R> factory) {
    WorkflowImplementationOptions unitTestingOptions =
        WorkflowImplementationOptions.newBuilder()
            .setFailWorkflowExceptionTypes(Throwable.class)
            .build();
    registerWorkflowImplementationFactory(workflowInterface, factory, unitTestingOptions);
  }

  /**
   * Configures a factory to use when an instance of a workflow implementation is created.
   *
   * <p>The only valid use for this method is unit testing and mocking. <br>
   * An example of mocking a child workflow:
   *
   * <pre><code>
   *   worker.addWorkflowImplementationFactory(ChildWorkflow.class, () -&gt; {
   *     ChildWorkflow child = mock(ChildWorkflow.class);
   *     when(child.workflow(anyString(), anyString())).thenReturn("result1");
   *     return child;
   *   });
   * </code></pre>
   *
   * <p>Unless mocking a workflow execution use {@link
   * #registerWorkflowImplementationTypes(Class[])}.
   *
   * <h1><font color="red">Workflow instantiation and Dependency Injection</font></h1>
   *
   * <font color="red"> This method may look convenient to integrate with dependency injection
   * frameworks and inject into workflow instances. Please note that Dependency Injection into
   * Workflow instances is strongly discouraged. Dependency Injection into Workflow Instances is a
   * direct way to cause changes that are incompatible with the persisted histories and cause
   * NonDeterministicException.
   *
   * <p>To provide an external configuration to a workflow in a deterministic way, use a Local
   * Activity that returns configuration to the workflow. Dependency Injection into Activity
   * instances is allowed. This way, the configuration is persisted into the history and maintained
   * same during replay.
   *
   * @param workflowInterface Workflow interface that this factory implements
   * @param factory should create a new instance of the workflow implementation object every time
   *     it's called
   * @param options custom workflow implementation options for a worker
   * @param <R> type of the workflow object to create
   * @throws TypeAlreadyRegisteredException if one of the workflow types is already registered
   */
  @VisibleForTesting
  public <R> void registerWorkflowImplementationFactory(
      Class<R> workflowInterface, Func<R> factory, WorkflowImplementationOptions options) {
    workflowWorker.registerWorkflowImplementationFactory(options, workflowInterface, factory);
  }

  @VisibleForTesting
  public <R> void registerWorkflowImplementationFactory(
      Class<R> workflowInterface,
      Functions.Func1<EncodedValues, R> factory,
      WorkflowImplementationOptions options) {
    workflowWorker.registerWorkflowImplementationFactory(options, workflowInterface, factory);
  }

  /**
   * Registers a workflow factory with its implementation class for worker environment reporting.
   *
   * <p>The implementation class is used only for metadata detection. The factory remains
   * responsible for creating workflow instances and is not invoked during registration.
   *
   * @param workflowInterface workflow interface implemented by the factory's instances
   * @param implementationClass implementation class created by the factory
   * @param factory factory that creates a new workflow instance each time it is called
   * @param options custom workflow implementation options for a worker
   * @see #registerWorkflowImplementationFactory(Class, Func, WorkflowImplementationOptions)
   */
  public <R> void registerWorkflowImplementationFactory(
      Class<R> workflowInterface,
      Class<? extends R> implementationClass,
      Func<R> factory,
      WorkflowImplementationOptions options) {
    Objects.requireNonNull(implementationClass, "implementationClass");
    registerWorkflowImplementationFactory(workflowInterface, factory, options);
    recordKotlinImplementations(implementationClass);
  }

  /**
   * Registers a workflow factory accepting workflow arguments with its implementation class for
   * worker environment reporting.
   *
   * <p>The implementation class is used only for metadata detection. The factory remains
   * responsible for creating workflow instances and is not invoked during registration.
   *
   * @param workflowInterface workflow interface implemented by the factory's instances
   * @param implementationClass implementation class created by the factory
   * @param factory factory that creates a new workflow instance from workflow arguments each time
   *     it is called
   * @param options custom workflow implementation options for a worker
   * @see #registerWorkflowImplementationFactory(Class, Functions.Func1,
   *     WorkflowImplementationOptions)
   */
  public <R> void registerWorkflowImplementationFactory(
      Class<R> workflowInterface,
      Class<? extends R> implementationClass,
      Functions.Func1<EncodedValues, R> factory,
      WorkflowImplementationOptions options) {
    Objects.requireNonNull(implementationClass, "implementationClass");
    registerWorkflowImplementationFactory(workflowInterface, factory, options);
    recordKotlinImplementations(implementationClass);
  }

  /**
   * Configures a factory to use when an instance of a workflow implementation is created.
   *
   * <p>The only valid use for this method is unit testing and mocking. <br>
   * An example of mocking a child workflow:
   *
   * <pre><code>
   *   worker.addWorkflowImplementationFactory(ChildWorkflow.class, () -&gt; {
   *     ChildWorkflow child = mock(ChildWorkflow.class);
   *     when(child.workflow(anyString(), anyString())).thenReturn("result1");
   *     return child;
   *   });
   * </code></pre>
   *
   * <p>Unless mocking a workflow execution use {@link
   * #registerWorkflowImplementationTypes(Class[])}.
   *
   * <h1><font color="red">Workflow instantiation and Dependency Injection</font></h1>
   *
   * <font color="red"> This method may look convenient to integrate with dependency injection
   * frameworks and inject into workflow instances. Please note that Dependency Injection into
   * Workflow instances is strongly discouraged. Dependency Injection into Workflow Instances is a
   * direct way to cause changes that are incompatible with the persisted histories and cause
   * NonDeterministicException.
   *
   * <p>To provide an external configuration to a workflow in a deterministic way, use a Local
   * Activity that returns configuration to the workflow. Dependency Injection into Activity
   * instances is allowed. This way, the configuration is persisted into the history and maintained
   * same during replay. </font>
   *
   * @param workflowInterface Workflow interface that this factory implements
   * @param factory should create a new instance of the workflow implementation object every time
   *     it's called
   * @param <R> type of the workflow object to create
   * @throws TypeAlreadyRegisteredException if one of the workflow types is already registered
   */
  @VisibleForTesting
  public <R> void registerWorkflowImplementationFactory(
      Class<R> workflowInterface, Func<R> factory) {
    workflowWorker.registerWorkflowImplementationFactory(
        WorkflowImplementationOptions.getDefaultInstance(), workflowInterface, factory);
  }

  /**
   * Register activity implementation objects with a worker. An implementation object can implement
   * one or more activity types.
   *
   * <p>An activity implementation object must implement at least one interface annotated with
   * {@link io.temporal.activity.ActivityInterface}. Each method of the annotated interface becomes
   * an activity type.
   *
   * <p>Implementations that share a worker must implement different interfaces as an activity type
   * is identified by the activity interface, not by the implementation.
   *
   * <p>Use an implementation of {@link io.temporal.activity.DynamicActivity} to register an object
   * that can implement activity types dynamically. A single registration of DynamicActivity
   * implementation per worker is allowed.
   *
   * @throws TypeAlreadyRegisteredException if one of the activity types is already registered
   */
  public void registerActivitiesImplementations(Object... activityImplementations) {
    Preconditions.checkState(
        !started.get(),
        "registerActivitiesImplementations is not allowed after worker has started");

    if (activityWorker != null) {
      activityWorker.registerActivityImplementations(activityImplementations);
    }
    workflowWorker.registerLocalActivityImplementations(activityImplementations);
    for (Object implementation : activityImplementations) {
      recordKotlinImplementations(implementation.getClass());
    }
  }

  private void recordKotlinImplementations(Class<?>... implementationClasses) {
    if (clientOptions.isWorkerEnvironmentInfoDisabled()
        || kotlinImplementationClass.get() != null) {
      return;
    }
    for (Class<?> implementationClass : implementationClasses) {
      if (WorkerEnvironmentInfo.isKotlinImplementation(implementationClass)) {
        kotlinImplementationClass.compareAndSet(null, implementationClass);
        return;
      }
    }
  }

  /**
   * Register Nexus service implementation objects with a worker.
   *
   * <p>A Nexus service object must be annotated with {@link io.nexusrpc.handler.ServiceImpl}.
   *
   * @throws TypeAlreadyRegisteredException if one of the services is already registered
   */
  @Experimental
  public void registerNexusServiceImplementation(Object... nexusServiceImplementations) {
    Preconditions.checkState(
        !started.get(),
        "registerNexusServiceImplementation is not allowed after worker has started");
    nexusWorker.registerNexusServiceImplementation(nexusServiceImplementations);
  }

  void start() {
    if (!started.compareAndSet(false, true)) {
      return;
    }
    startTime = Instant.now();
    workflowWorker.start();
    nexusWorker.start();
    if (activityWorker != null) {
      activityWorker.start();
    }
  }

  CompletableFuture<Void> shutdown(ShutdownManager shutdownManager, boolean interruptUserTasks) {
    shuttingDown = true;
    ShutdownWorkerRequest.Builder requestBuilder =
        ShutdownWorkerRequest.newBuilder()
            .setNamespace(namespace)
            .setIdentity(identity)
            .setWorkerInstanceKey(workerInstanceKey)
            .setTaskQueue(taskQueue)
            .setReason("graceful shutdown")
            .addAllTaskQueueTypes(getActiveTaskQueueTypes());
    if (stickyTaskQueueName != null) {
      requestBuilder.setStickyTaskQueue(stickyTaskQueueName);
    }
    if (heartbeatSupplier != null) {
      requestBuilder.setWorkerHeartbeat(
          heartbeatSupplier.get().toBuilder()
              .setStatus(WorkerStatus.WORKER_STATUS_SHUTTING_DOWN)
              .build());
    }
    CompletableFuture<Void> shutdownWorkerRpc =
        shutdownManager.waitOnWorkerShutdownRequest(
            service.futureStub().shutdownWorker(requestBuilder.build()));

    // When interrupting tasks (shutdownNow), fire the RPC but don't block on it — proceed to
    // shut down pollers immediately. For graceful shutdown, wait for the RPC so the server can
    // complete outstanding polls with empty responses before we start waiting on them.
    CompletableFuture<Void> preShutdown =
        interruptUserTasks ? CompletableFuture.completedFuture(null) : shutdownWorkerRpc;

    return preShutdown.thenCompose(
        ignore -> {
          CompletableFuture<Void> workflowWorkerShutdownFuture =
              workflowWorker.shutdown(shutdownManager, interruptUserTasks);
          CompletableFuture<Void> nexusWorkerShutdownFuture =
              nexusWorker.shutdown(shutdownManager, interruptUserTasks);
          if (activityWorker != null) {
            return CompletableFuture.allOf(
                activityWorker.shutdown(shutdownManager, interruptUserTasks),
                workflowWorkerShutdownFuture,
                nexusWorkerShutdownFuture);
          } else {
            return CompletableFuture.allOf(workflowWorkerShutdownFuture, nexusWorkerShutdownFuture);
          }
        });
  }

  boolean isTerminated() {
    boolean isTerminated = workflowWorker.isTerminated();
    isTerminated &= nexusWorker.isTerminated();
    if (activityWorker != null) {
      isTerminated &= activityWorker.isTerminated();
    }
    return isTerminated;
  }

  void awaitTermination(long timeout, TimeUnit unit) {
    long timeoutMillis = unit.toMillis(timeout);
    if (activityWorker != null) {
      timeoutMillis = ShutdownManager.awaitTermination(activityWorker, timeoutMillis);
    }
    timeoutMillis = ShutdownManager.awaitTermination(nexusWorker, timeoutMillis);
    ShutdownManager.awaitTermination(workflowWorker, timeoutMillis);
  }

  String getWorkerInstanceKey() {
    return workerInstanceKey;
  }

  void setHeartbeatSupplier(Supplier<WorkerHeartbeat> supplier) {
    this.heartbeatSupplier = supplier;
  }

  List<TaskQueueType> getActiveTaskQueueTypes() {
    List<TaskQueueType> types = new ArrayList<>();
    if (workflowWorker.isAnyTypeSupported()) {
      types.add(TaskQueueType.TASK_QUEUE_TYPE_WORKFLOW);
    }
    if (activityWorker != null && activityWorker.isAnyTypeSupported()) {
      types.add(TaskQueueType.TASK_QUEUE_TYPE_ACTIVITY);
    }
    if (nexusWorker.isAnyTypeSupported()) {
      types.add(TaskQueueType.TASK_QUEUE_TYPE_NEXUS);
    }
    return types;
  }

  /** Called by the heartbeat manager once a heartbeat produced by this worker was accepted. */
  void onHeartbeatAccepted() {
    pendingEnvironmentInfo.set(null);
  }

  Supplier<WorkerHeartbeat> buildHeartbeatCallback(
      String workerGroupingKey, @Nullable EnvironmentInfo environmentInfo) {
    pendingEnvironmentInfo.set(
        WorkerEnvironmentInfo.withKotlinRuntime(environmentInfo, kotlinImplementationClass.get()));
    // The callback can be invoked concurrently from the heartbeat scheduler and the shutdown path
    final Object callbackLock = new Object();
    final AtomicReference<Instant> lastHeartbeatTime = new AtomicReference<>(null);
    return () -> {
      synchronized (callbackLock) {
        Instant now = Instant.now();
        WorkerHeartbeat.Builder hb =
            WorkerHeartbeat.newBuilder()
                .setWorkerInstanceKey(workerInstanceKey)
                .setWorkerIdentity(
                    options.getIdentity() != null
                        ? options.getIdentity()
                        : clientOptions.getIdentity())
                .setTaskQueue(taskQueue)
                .setSdkName(Version.SDK_NAME)
                .setSdkVersion(Version.LIBRARY_VERSION)
                .setStatus(
                    shuttingDown
                        ? WorkerStatus.WORKER_STATUS_SHUTTING_DOWN
                        : WorkerStatus.WORKER_STATUS_RUNNING)
                .setStartTime(toProtoTimestamp(startTime))
                .setHeartbeatTime(toProtoTimestamp(now));

        Instant previousHeartbeat = lastHeartbeatTime.get();
        if (previousHeartbeat != null) {
          Duration elapsed = Duration.between(previousHeartbeat, now);
          hb.setElapsedSinceLastHeartbeat(
              com.google.protobuf.Duration.newBuilder()
                  .setSeconds(elapsed.getSeconds())
                  .setNanos(elapsed.getNano())
                  .build());
        }
        lastHeartbeatTime.set(now);

        EnvironmentInfo pendingEnvironment = pendingEnvironmentInfo.get();
        if (pendingEnvironment != null) {
          hb.setEnvironment(pendingEnvironment);
        }

        // Deployment version
        if (options.getDeploymentOptions() != null
            && options.getDeploymentOptions().getVersion() != null) {
          hb.setDeploymentVersion(
              WorkerDeploymentVersion.newBuilder()
                  .setDeploymentName(
                      options.getDeploymentOptions().getVersion().getDeploymentName())
                  .setBuildId(options.getDeploymentOptions().getVersion().getBuildId())
                  .build());
        }

        hb.setHostInfo(buildHostInfo(workerGroupingKey));

        // Slot info with task counters
        hb.setWorkflowTaskSlotsInfo(
            buildSlotsInfo(
                "workflow",
                workflowWorker.getWorkflowSlotSupplier(),
                workflowWorker.getWorkflowTaskCounter()));

        if (activityWorker != null) {
          hb.setActivityTaskSlotsInfo(
              buildSlotsInfo(
                  "activity", activityWorker.getSlotSupplier(), activityWorker.getTaskCounter()));
        }

        hb.setLocalActivitySlotsInfo(
            buildSlotsInfo(
                "local-activity",
                workflowWorker.getLocalActivitySlotSupplier(),
                workflowWorker.getLocalActivityTaskCounter()));

        hb.setNexusTaskSlotsInfo(
            buildSlotsInfo("nexus", nexusWorker.getSlotSupplier(), nexusWorker.getTaskCounter()));

        // Poller info
        hb.setWorkflowPollerInfo(
            buildPollerInfo(
                workflowWorker.getWorkflowPollerOptions(),
                workflowWorker.getWorkflowPollerTracker()));
        if (workflowWorker.getStickyTaskQueueName() != null) {
          hb.setWorkflowStickyPollerInfo(
              buildPollerInfo(
                  workflowWorker.getWorkflowPollerOptions(),
                  workflowWorker.getStickyPollerTracker()));
        }
        if (activityWorker != null) {
          hb.setActivityPollerInfo(
              buildPollerInfo(
                  activityWorker.getPollerOptions(), activityWorker.getPollerTracker()));
        }
        hb.setNexusPollerInfo(
            buildPollerInfo(nexusWorker.getPollerOptions(), nexusWorker.getPollerTracker()));

        // Sticky cache stats
        hb.setTotalStickyCacheHit(cache.getCacheHits());
        hb.setTotalStickyCacheMiss(cache.getCacheMisses());
        hb.setCurrentStickyCacheSize(cache.getCurrentCacheSize());

        hb.addAllPlugins(heartbeatPluginInfos());
        hb.addAllDrivers(storageDrivers);

        return hb.build();
      }
    };
  }

  private List<PluginInfo> heartbeatPluginInfos() {
    List<PluginInfo> infos = new ArrayList<>();
    Set<String> names = new HashSet<>();
    // Report each name once. Plugins propagated from the client come before factory plugins.
    for (WorkerPlugin plugin : plugins) {
      String name = plugin.getName();
      if (names.add(name)) {
        infos.add(PluginInfo.newBuilder().setName(name).setVersion(plugin.getVersion()).build());
      }
    }
    return infos;
  }

  // Several drivers can share an implementation, so each type is reported once.
  private static List<StorageDriverInfo> storageDriverInfos(
      @Nullable ExternalStorage externalStorage) {
    if (externalStorage == null) {
      return Collections.emptyList();
    }
    return externalStorage.getDrivers().stream()
        .map(StorageDriver::getType)
        .distinct()
        .map(type -> StorageDriverInfo.newBuilder().setType(type).build())
        .collect(Collectors.toList());
  }

  boolean requestCancelActivity(byte[] taskToken) {
    return activityWorker != null && activityWorker.requestCancelActivity(taskToken);
  }

  private WorkerSlotsInfo buildSlotsInfo(
      String key, TrackingSlotSupplier<?> tracker, TaskCounter taskCounter) {
    int maxSlots = tracker.maximumSlots().orElse(-1);
    int usedSlots = tracker.getUsedSlotCount();
    int currentProcessed = taskCounter.getTotalProcessed();
    int currentFailed = taskCounter.getTotalFailed();
    TaskSnapshot previous =
        previousHeartbeatSnapshots.put(key, new TaskSnapshot(currentProcessed, currentFailed));
    int intervalProcessed = previous != null ? currentProcessed - previous.processed : 0;
    int intervalFailed = previous != null ? currentFailed - previous.failed : 0;
    return WorkerSlotsInfo.newBuilder()
        .setCurrentAvailableSlots(maxSlots >= 0 ? Math.max(0, maxSlots - usedSlots) : -1)
        .setCurrentUsedSlots(usedSlots)
        .setSlotSupplierKind(tracker.getSupplierKind())
        .setTotalProcessedTasks(currentProcessed)
        .setTotalFailedTasks(currentFailed)
        .setLastIntervalProcessedTasks(intervalProcessed)
        .setLastIntervalFailureTasks(intervalFailed)
        .build();
  }

  private static WorkerPollerInfo buildPollerInfo(
      PollerOptions pollerOptions, PollerTracker tracker) {
    WorkerPollerInfo.Builder builder = WorkerPollerInfo.newBuilder();
    PollerBehavior behavior = pollerOptions.getPollerBehavior();
    if (behavior instanceof PollerBehaviorAutoscaling) {
      builder.setIsAutoscaling(true);
    }
    builder.setTargetPollers(tracker.getTargetPollers());
    builder.setCurrentPollers(tracker.getInFlightPolls());
    Instant lastPoll = tracker.getLastSuccessfulPollTime();
    if (lastPoll != null) {
      builder.setLastSuccessfulPollTime(toProtoTimestamp(lastPoll));
    }
    return builder.build();
  }

  private static final JVMSystemResourceInfo systemResourceInfo = new JVMSystemResourceInfo();

  private static final String CACHED_HOSTNAME;
  private static final String CACHED_PID;

  static {
    String h;
    try {
      h = InetAddress.getLocalHost().getHostName();
    } catch (Exception e) {
      h = "unknown";
    }
    CACHED_HOSTNAME = h;

    String name = ManagementFactory.getRuntimeMXBean().getName();
    int atIndex = name.indexOf('@');
    CACHED_PID = atIndex > 0 ? name.substring(0, atIndex) : "unknown";
  }

  private static WorkerHostInfo buildHostInfo(String workerGroupingKey) {
    return WorkerHostInfo.newBuilder()
        .setHostName(CACHED_HOSTNAME)
        .setWorkerGroupingKey(workerGroupingKey)
        .setProcessId(CACHED_PID)
        .setCurrentHostCpuUsage((float) systemResourceInfo.getCPUUsagePercent())
        .setCurrentHostMemUsage((float) systemResourceInfo.getMemoryUsagePercent())
        .build();
  }

  private static com.google.protobuf.Timestamp toProtoTimestamp(Instant instant) {
    return com.google.protobuf.Timestamp.newBuilder()
        .setSeconds(instant.getEpochSecond())
        .setNanos(instant.getNano())
        .build();
  }

  @Override
  public String toString() {
    return "Worker{" + "options=" + options + '}';
  }

  /**
   * This is a utility method to replay a workflow execution using this particular instance of a
   * worker. This method is useful for troubleshooting workflows by running them in a debugger. The
   * workflow implementation type must be already registered with this worker for this method to
   * work.
   *
   * <p>There is no need to call {@link #start()} to be able to call this method <br>
   * The worker doesn't have to be registered on the same task queue as the execution in the
   * history. <br>
   * This method shouldn't be a part of normal production usage. It's intended for testing and
   * debugging only.
   *
   * <p>The replay uses the payload cache of this worker's client, if one is configured.
   *
   * @param history workflow execution history to replay
   * @throws Exception if replay failed for any reason
   */
  @VisibleForTesting
  @SuppressWarnings("deprecation")
  public void replayWorkflowExecution(io.temporal.internal.common.WorkflowExecutionHistory history)
      throws Exception {
    // Convert to public history type and delegate
    WorkflowExecutionHistory publicHistory =
        new WorkflowExecutionHistory(
            history.getHistory(), history.getWorkflowExecution().getWorkflowId());
    replayWorkflowExecution(publicHistory);
  }

  /**
   * This is a utility method to replay a workflow execution using this particular instance of a
   * worker. This method is useful for troubleshooting workflows by running them in a debugger. The
   * workflow implementation type must be already registered with this worker for this method to
   * work.
   *
   * <p>There is no need to call {@link #start()} to be able to call this method <br>
   * The worker doesn't have to be registered on the same task queue as the execution in the
   * history. <br>
   * This method shouldn't be a part of normal production usage. It's intended for testing and
   * debugging only.
   *
   * <p>The replay uses the payload cache of this worker's client, if one is configured.
   *
   * @param history workflow execution history to replay
   * @throws Exception if replay failed for any reason
   */
  public void replayWorkflowExecution(WorkflowExecutionHistory history) throws Exception {
    // Build plugin chain in reverse order (first plugin wraps all others)
    // Note: public WorkflowExecutionHistory extends internal WorkflowExecutionHistory,
    // so we can pass it directly to workflowWorker.queryWorkflowExecution
    WorkerPlugin.ReplayCallback chain =
        (w, h) -> {
          workflowWorker.queryWorkflowExecution(
              h,
              WorkflowClient.QUERY_TYPE_REPLAY_ONLY,
              String.class,
              String.class,
              new Object[] {});
        };

    for (int i = plugins.size() - 1; i >= 0; i--) {
      WorkerPlugin plugin = plugins.get(i);
      WorkerPlugin.ReplayCallback next = chain;
      chain = (w, h) -> plugin.replayWorkflowExecution(w, h, next);
    }

    chain.replay(this, history);
  }

  /**
   * This is a utility method to replay a workflow execution using this particular instance of a
   * worker. This method is useful to troubleshoot workflows by running them in a debugger. To work
   * the workflow implementation type must be registered with this worker. There is no need to call
   * {@link #start()} to be able to call this method.
   *
   * <p>The replay uses the payload cache of this worker's client, if one is configured.
   *
   * @param jsonSerializedHistory workflow execution history in JSON format to replay
   * @throws Exception if replay failed for any reason
   */
  public void replayWorkflowExecution(String jsonSerializedHistory) throws Exception {
    WorkflowExecutionHistory history = WorkflowExecutionHistory.fromJson(jsonSerializedHistory);
    replayWorkflowExecution(history);
  }

  public String getTaskQueue() {
    return taskQueue;
  }

  public void suspendPolling() {
    workflowWorker.suspendPolling();
    nexusWorker.suspendPolling();
    if (activityWorker != null) {
      activityWorker.suspendPolling();
    }
  }

  public void resumePolling() {
    workflowWorker.resumePolling();
    nexusWorker.resumePolling();
    if (activityWorker != null) {
      activityWorker.resumePolling();
    }
  }

  public boolean isSuspended() {
    return workflowWorker.isSuspended()
        && nexusWorker.isSuspended()
        && (activityWorker == null || activityWorker.isSuspended());
  }

  /**
   * @return The options used to create this worker.
   */
  public WorkerOptions getWorkerOptions() {
    return options;
  }

  @Nullable
  public WorkflowTaskDispatchHandle reserveWorkflowExecutor() {
    return workflowWorker.reserveWorkflowExecutor();
  }

  private static String getStickyTaskQueueName(String workerIdentity) {
    // Unique id is needed to avoid collisions with other workers that may be created for the same
    // task queue and with the same identity.
    // We don't include normal task queue name here because it's typically clear which task queue a
    // sticky queue is for from the workflow execution histories.
    UUID uniqueId = UUID.randomUUID();
    return String.format("%s:%s", workerIdentity, uniqueId);
  }

  /**
   * Name of the workflow type the interface defines. It is either the interface short name or value
   * of {@link WorkflowMethod#name()} parameter.
   *
   * @param workflowInterfaceClass interface annotated with @WorkflowInterface
   */
  public static String getWorkflowType(Class<?> workflowInterfaceClass) {
    return WorkflowInternal.getWorkflowType(workflowInterfaceClass);
  }

  private static SingleWorkerOptions toActivityOptions(
      WorkerFactoryOptions factoryOptions,
      WorkerOptions options,
      WorkflowClientOptions clientOptions,
      List<ContextPropagator> contextPropagators,
      Scope metricsScope,
      String workerInstanceKey,
      String workerControlTaskQueue,
      @Nullable ExternalStorageRunner externalStorageRunner,
      boolean autoEnrollEligible) {
    return toSingleWorkerOptions(
            factoryOptions,
            options,
            clientOptions,
            contextPropagators,
            workerInstanceKey,
            workerControlTaskQueue,
            externalStorageRunner)
        .setUsingVirtualThreads(options.isUsingVirtualThreadsOnActivityWorker())
        .setAllowActivityHeartbeatDuringShutdown(options.getAllowActivityHeartbeatDuringShutdown())
        .setPollerOptions(
            PollerOptions.newBuilder()
                .setMaximumPollRatePerSecond(options.getMaxWorkerActivitiesPerSecond())
                .setPollerBehavior(
                    options.getActivityTaskPollersBehavior() != null
                        ? options.getActivityTaskPollersBehavior()
                        : new PollerBehaviorSimpleMaximum(
                            options.getMaxConcurrentActivityTaskPollers()))
                .setUsingVirtualThreads(options.isUsingVirtualThreadsOnActivityWorker())
                .setAutoscalingAutoEnrollEligible(autoEnrollEligible)
                .build())
        .setMetricsScope(metricsScope)
        .build();
  }

  private static SingleWorkerOptions toNexusOptions(
      WorkerFactoryOptions factoryOptions,
      WorkerOptions options,
      WorkflowClientOptions clientOptions,
      List<ContextPropagator> contextPropagators,
      Scope metricsScope,
      String workerInstanceKey,
      String workerControlTaskQueue,
      @Nullable ExternalStorageRunner externalStorageRunner,
      boolean autoEnrollEligible) {
    return toSingleWorkerOptions(
            factoryOptions,
            options,
            clientOptions,
            contextPropagators,
            workerInstanceKey,
            workerControlTaskQueue,
            externalStorageRunner)
        .setPollerOptions(
            PollerOptions.newBuilder()
                .setPollerBehavior(
                    options.getNexusTaskPollersBehavior() != null
                        ? options.getNexusTaskPollersBehavior()
                        : new PollerBehaviorSimpleMaximum(
                            options.getMaxConcurrentNexusTaskPollers()))
                .setUsingVirtualThreads(options.isUsingVirtualThreadsOnNexusWorker())
                .setAutoscalingAutoEnrollEligible(autoEnrollEligible)
                .build())
        .setMetricsScope(metricsScope)
        .setUsingVirtualThreads(options.isUsingVirtualThreadsOnNexusWorker())
        .build();
  }

  private static SingleWorkerOptions toWorkflowWorkerOptions(
      WorkerFactoryOptions factoryOptions,
      WorkerOptions options,
      WorkflowClientOptions clientOptions,
      String taskQueue,
      List<ContextPropagator> contextPropagators,
      Scope metricsScope,
      String workerInstanceKey,
      String workerControlTaskQueue,
      @Nullable ExternalStorageRunner externalStorageRunner,
      boolean autoEnrollEligible) {
    Map<String, String> tags =
        new ImmutableMap.Builder<String, String>(1).put(MetricsTag.TASK_QUEUE, taskQueue).build();

    Duration stickyQueueScheduleToStartTimeout = options.getStickyQueueScheduleToStartTimeout();
    if (WorkerOptions.DEFAULT_STICKY_SCHEDULE_TO_START_TIMEOUT.equals(
            stickyQueueScheduleToStartTimeout)
        && factoryOptions.getWorkflowHostLocalTaskQueueScheduleToStartTimeout() != null) {
      stickyQueueScheduleToStartTimeout =
          factoryOptions.getWorkflowHostLocalTaskQueueScheduleToStartTimeout();
    }

    int maxConcurrentWorkflowTaskPollers = options.getMaxConcurrentWorkflowTaskPollers();
    if (maxConcurrentWorkflowTaskPollers == 1) {
      log.warn(
          "WorkerOptions.Builder#setMaxConcurrentWorkflowTaskPollers was set to 1. This is an illegal value. The number of Workflow Task Pollers is forced to 2. See documentation on WorkerOptions.Builder#setMaxConcurrentWorkflowTaskPollers");
      maxConcurrentWorkflowTaskPollers = 2;
    }

    PollerBehavior pollerBehavior = options.getWorkflowTaskPollersBehavior();
    if (pollerBehavior instanceof PollerBehaviorSimpleMaximum) {
      if (((PollerBehaviorSimpleMaximum) pollerBehavior).getMaxConcurrentTaskPollers() == 1) {
        log.warn(
            "WorkerOptions.Builder#setWorkflowTaskPollersBehavior was set to {}. This is an illegal value. The number of Workflow Task Pollers is forced to 2. See documentation on WorkerOptions.Builder#setWorkflowTaskPollersBehavior",
            pollerBehavior);
        pollerBehavior = new PollerBehaviorSimpleMaximum(2);
      }
    }

    return toSingleWorkerOptions(
            factoryOptions,
            options,
            clientOptions,
            contextPropagators,
            workerInstanceKey,
            workerControlTaskQueue,
            externalStorageRunner)
        .setPollerOptions(
            PollerOptions.newBuilder()
                .setPollerBehavior(
                    pollerBehavior != null
                        ? pollerBehavior
                        : new PollerBehaviorSimpleMaximum(maxConcurrentWorkflowTaskPollers))
                .setUsingVirtualThreads(options.isUsingVirtualThreadsOnWorkflowWorker())
                .setAutoscalingAutoEnrollEligible(autoEnrollEligible)
                .build())
        .setStickyQueueScheduleToStartTimeout(stickyQueueScheduleToStartTimeout)
        .setStickyTaskQueueDrainTimeout(options.getStickyTaskQueueDrainTimeout())
        .setUsingVirtualThreads(options.isUsingVirtualThreadsOnWorkflowWorker())
        .setDefaultDeadlockDetectionTimeout(options.getDefaultDeadlockDetectionTimeout())
        .setMetricsScope(metricsScope.tagged(tags))
        .build();
  }

  private static SingleWorkerOptions toLocalActivityOptions(
      WorkerFactoryOptions factoryOptions,
      WorkerOptions options,
      WorkflowClientOptions clientOptions,
      List<ContextPropagator> contextPropagators,
      Scope metricsScope,
      String workerInstanceKey,
      String workerControlTaskQueue,
      @Nullable ExternalStorageRunner externalStorageRunner) {
    return toSingleWorkerOptions(
            factoryOptions,
            options,
            clientOptions,
            contextPropagators,
            workerInstanceKey,
            workerControlTaskQueue,
            externalStorageRunner)
        .setPollerOptions(
            PollerOptions.newBuilder()
                .setPollerBehavior(new PollerBehaviorSimpleMaximum(1))
                .setPollerTaskExecutorOverride(
                    factoryOptions.getOverrideLocalActivityTaskExecutor())
                .build())
        .setMetricsScope(metricsScope)
        .setUsingVirtualThreads(options.isUsingVirtualThreadsOnLocalActivityWorker())
        .setDefaultLocalActivityScheduleToStartTimeout(
            options.getDefaultLocalActivityScheduleToStartTimeout())
        .build();
  }

  @SuppressWarnings("deprecation")
  private static SingleWorkerOptions.Builder toSingleWorkerOptions(
      WorkerFactoryOptions factoryOptions,
      WorkerOptions options,
      WorkflowClientOptions clientOptions,
      List<ContextPropagator> contextPropagators,
      String workerInstanceKey,
      String workerControlTaskQueue,
      @Nullable ExternalStorageRunner externalStorageRunner) {
    String buildId = null;
    if (options.getBuildId() != null) {
      buildId = options.getBuildId();
    } else if (clientOptions.getBinaryChecksum() != null) {
      buildId = clientOptions.getBinaryChecksum();
    }

    String identity = clientOptions.getIdentity();
    if (options.getIdentity() != null) {
      identity = options.getIdentity();
    }

    return SingleWorkerOptions.newBuilder()
        .setDataConverter(clientOptions.getDataConverter())
        .setExternalStorageRunner(externalStorageRunner)
        .setIdentity(identity)
        .setBuildId(buildId)
        .setUseBuildIdForVersioning(options.isUsingBuildIdForVersioning())
        .setEnableLoggingInReplay(factoryOptions.isEnableLoggingInReplay())
        .setContextPropagators(contextPropagators)
        .setWorkerInterceptors(factoryOptions.getWorkerInterceptors())
        .setMaxHeartbeatThrottleInterval(options.getMaxHeartbeatThrottleInterval())
        .setDefaultHeartbeatThrottleInterval(options.getDefaultHeartbeatThrottleInterval())
        .setDeploymentOptions(options.getDeploymentOptions())
        .setWorkerInstanceKey(workerInstanceKey)
        .setWorkerControlTaskQueue(workerControlTaskQueue)
        .setPreferredVersionProvider(options.getPreferredVersionProvider())
        .setPayloadErrorLimitDisabled(options.isPayloadErrorLimitDisabled())
        .setLoggerMdc(new PrefixedMdc(factoryOptions.getLoggerTagPrefix()));
  }

  /**
   * If any slot supplier is resource-based, we want to attach a metrics scope to the controller
   * (before it's labelled with the worker type).
   */
  private static void attachMetricsToResourceController(
      Scope metricsScope, SlotSupplier<?> supplier) {
    if (supplier instanceof ResourceBasedSlotSupplier) {
      ((ResourceBasedSlotSupplier<?>) supplier)
          .getResourceController()
          .setMetricsScope(metricsScope);
    }
  }
}
