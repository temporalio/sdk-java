package io.temporal.workflow;

import com.uber.m3.tally.Scope;
import io.temporal.activity.ActivityOptions;
import io.temporal.activity.LocalActivityOptions;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.common.Experimental;
import io.temporal.common.RetryOptions;
import io.temporal.common.SearchAttributeUpdate;
import io.temporal.common.SearchAttributes;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.interceptors.WorkflowOutboundCallsInterceptor;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.CanceledFailure;
import io.temporal.failure.ChildWorkflowFailure;
import io.temporal.internal.sync.WorkflowInternal;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.worker.WorkerFactoryOptions;
import io.temporal.worker.WorkflowImplementationOptions;
import io.temporal.workflow.Functions.Func;
import io.temporal.workflow.unsafe.WorkflowUnsafe;
import java.lang.reflect.Type;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.slf4j.Logger;

/**
 * This class contains methods exposing Temporal API for Workflows, like
 *
 * <ul>
 *   <li>Creation and scheduling of activities, child workflows, external workflows, continue-as-new
 *       runs
 *   <li>Operations over workflow elements, like Side Effects, Timers, Versions, {@link
 *       CancellationScope}
 *   <li>Accessing and updating of the workflow data, like {@link WorkflowInfo}, Memos and Search
 *       Attributes
 *   <li>Deterministic implementation of popular non-deterministic API working with time, logging
 *       and generation of random values
 * </ul>
 *
 * Methods of this class are intended to be called from a workflow method only until explicitly
 * stated otherwise on the specific method's javadoc.
 *
 * <p>For an overview of Temporal JavaSDK Workflows, see {@link io.temporal.workflow}
 *
 * <p>For methods providing Temporal Workflow alternatives to threading and asynchronous
 * invocations, see {@link Async}
 *
 * @see io.temporal.workflow
 */
public final class Workflow {
  public static final int DEFAULT_VERSION = WorkflowInternal.DEFAULT_VERSION;

  /** Creates a typed stub whose workflow and signal calls can be captured by signalWithStart. */
  @Experimental
  public static <T> T newSignalWithStartWorkflowStub(
      Class<T> workflowInterface, SignalWithStartWorkflowOptions options) {
    return io.temporal.internal.sync.SignalWithStartWorkflowInvocationHandler.newStub(
        workflowInterface, options);
  }

  /** Creates an untyped stub for signaling a workflow and starting it if necessary. */
  @Experimental
  public static SignalWithStartWorkflowStub newUntypedSignalWithStartWorkflowStub(
      String workflowType, SignalWithStartWorkflowOptions options) {
    return new io.temporal.internal.sync.SignalWithStartWorkflowStubImpl(workflowType, options);
  }

  /**
   * Captures a workflow call and signal call on target, then sends one atomic system Nexus
   * operation. Returns an external stub after signal delivery/start completes. Use Async.function
   * for a Promise.
   */
  @Experimental
  public static <T> T signalWithStart(
      T target, Functions.Proc workflowCall, Functions.Proc signalCall) {
    return io.temporal.internal.sync.SignalWithStartWorkflowInvocationHandler.signalWithStart(
        target, workflowCall, signalCall);
  }

  /**
   * Creates client stub to activities that implement given interface. `
   *
   * @param activityInterface interface type implemented by activities
   */
  public static <T> T newActivityStub(Class<T> activityInterface) {
    return WorkflowInternal.newActivityStub(activityInterface, null, null);
  }

  /**
   * Creates client stub to activities that implement given interface
   *
   * @param activityInterface interface type implemented by activities.
   * @param options options that together with the properties of {@link
   *     io.temporal.activity.ActivityMethod} specify the activity invocation parameters
   */
  public static <T> T newActivityStub(Class<T> activityInterface, ActivityOptions options) {
    return WorkflowInternal.newActivityStub(activityInterface, options, null);
  }

  /**
   * Creates client stub to activities that implement given interface.
   *
   * @param activityInterface interface type implemented by activities
   * @param options options that together with the properties of {@link
   *     io.temporal.activity.ActivityMethod} specify the activity invocation parameters
   * @param activityMethodOptions activity method-specific invocation parameters
   */
  public static <T> T newActivityStub(
      Class<T> activityInterface,
      ActivityOptions options,
      Map<String, ActivityOptions> activityMethodOptions) {
    return WorkflowInternal.newActivityStub(activityInterface, options, activityMethodOptions);
  }

  /**
   * Creates non typed client stub to activities. Allows executing activities by their string name.
   *
   * @param options specify the activity invocation parameters.
   */
  public static ActivityStub newUntypedActivityStub(ActivityOptions options) {
    return WorkflowInternal.newUntypedActivityStub(options);
  }

  /** Executes an Activity with options that apply only to this invocation. */
  @Experimental
  public static <R> R executeActivity(
      Functions.Func<R> activity, ActivityInvocationOptions options) {
    return WorkflowInternal.executeActivity(options, activity::apply);
  }

  /** Executes an Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, R> R executeActivity(
      Functions.Func1<A1, R> activity, ActivityInvocationOptions options, A1 arg1) {
    return WorkflowInternal.executeActivity(options, () -> activity.apply(arg1));
  }

  /** Executes an Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, R> R executeActivity(
      Functions.Func2<A1, A2, R> activity, ActivityInvocationOptions options, A1 arg1, A2 arg2) {
    return WorkflowInternal.executeActivity(options, () -> activity.apply(arg1, arg2));
  }

  /** Executes an Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3, R> R executeActivity(
      Functions.Func3<A1, A2, A3, R> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3) {
    return WorkflowInternal.executeActivity(options, () -> activity.apply(arg1, arg2, arg3));
  }

  /** Executes an Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3, A4, R> R executeActivity(
      Functions.Func4<A1, A2, A3, A4, R> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4) {
    return WorkflowInternal.executeActivity(options, () -> activity.apply(arg1, arg2, arg3, arg4));
  }

  /** Executes an Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3, A4, A5, R> R executeActivity(
      Functions.Func5<A1, A2, A3, A4, A5, R> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5) {
    return WorkflowInternal.executeActivity(
        options, () -> activity.apply(arg1, arg2, arg3, arg4, arg5));
  }

  /** Executes an Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3, A4, A5, A6, R> R executeActivity(
      Functions.Func6<A1, A2, A3, A4, A5, A6, R> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      A6 arg6) {
    return WorkflowInternal.executeActivity(
        options, () -> activity.apply(arg1, arg2, arg3, arg4, arg5, arg6));
  }

  /** Executes a void Activity with options that apply only to this invocation. */
  @Experimental
  public static void executeActivity(Functions.Proc activity, ActivityInvocationOptions options) {
    WorkflowInternal.executeActivity(options, activity);
  }

  /** Executes a void Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1> void executeActivity(
      Functions.Proc1<A1> activity, ActivityInvocationOptions options, A1 arg1) {
    WorkflowInternal.executeActivity(options, () -> activity.apply(arg1));
  }

  /** Executes a void Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2> void executeActivity(
      Functions.Proc2<A1, A2> activity, ActivityInvocationOptions options, A1 arg1, A2 arg2) {
    WorkflowInternal.executeActivity(options, () -> activity.apply(arg1, arg2));
  }

  /** Executes a void Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3> void executeActivity(
      Functions.Proc3<A1, A2, A3> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3) {
    WorkflowInternal.executeActivity(options, () -> activity.apply(arg1, arg2, arg3));
  }

  /** Executes a void Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3, A4> void executeActivity(
      Functions.Proc4<A1, A2, A3, A4> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4) {
    WorkflowInternal.executeActivity(options, () -> activity.apply(arg1, arg2, arg3, arg4));
  }

  /** Executes a void Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3, A4, A5> void executeActivity(
      Functions.Proc5<A1, A2, A3, A4, A5> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5) {
    WorkflowInternal.executeActivity(options, () -> activity.apply(arg1, arg2, arg3, arg4, arg5));
  }

  /** Executes a void Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3, A4, A5, A6> void executeActivity(
      Functions.Proc6<A1, A2, A3, A4, A5, A6> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      A6 arg6) {
    WorkflowInternal.executeActivity(
        options, () -> activity.apply(arg1, arg2, arg3, arg4, arg5, arg6));
  }

  /** Starts an Activity with options that apply only to this invocation. */
  @Experimental
  public static <R> Promise<R> executeActivityAsync(
      Functions.Func<R> activity, ActivityInvocationOptions options) {
    return WorkflowInternal.executeActivityAsync(options, activity::apply);
  }

  /** Starts an Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, R> Promise<R> executeActivityAsync(
      Functions.Func1<A1, R> activity, ActivityInvocationOptions options, A1 arg1) {
    return WorkflowInternal.executeActivityAsync(options, () -> activity.apply(arg1));
  }

  /** Starts an Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, R> Promise<R> executeActivityAsync(
      Functions.Func2<A1, A2, R> activity, ActivityInvocationOptions options, A1 arg1, A2 arg2) {
    return WorkflowInternal.executeActivityAsync(options, () -> activity.apply(arg1, arg2));
  }

  /** Starts an Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3, R> Promise<R> executeActivityAsync(
      Functions.Func3<A1, A2, A3, R> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3) {
    return WorkflowInternal.executeActivityAsync(options, () -> activity.apply(arg1, arg2, arg3));
  }

  /** Starts an Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3, A4, R> Promise<R> executeActivityAsync(
      Functions.Func4<A1, A2, A3, A4, R> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4) {
    return WorkflowInternal.executeActivityAsync(
        options, () -> activity.apply(arg1, arg2, arg3, arg4));
  }

  /** Starts an Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3, A4, A5, R> Promise<R> executeActivityAsync(
      Functions.Func5<A1, A2, A3, A4, A5, R> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5) {
    return WorkflowInternal.executeActivityAsync(
        options, () -> activity.apply(arg1, arg2, arg3, arg4, arg5));
  }

  /** Starts an Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3, A4, A5, A6, R> Promise<R> executeActivityAsync(
      Functions.Func6<A1, A2, A3, A4, A5, A6, R> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      A6 arg6) {
    return WorkflowInternal.executeActivityAsync(
        options, () -> activity.apply(arg1, arg2, arg3, arg4, arg5, arg6));
  }

  /** Starts a void Activity with options that apply only to this invocation. */
  @Experimental
  public static Promise<Void> executeActivityAsync(
      Functions.Proc activity, ActivityInvocationOptions options) {
    return WorkflowInternal.executeActivityAsync(options, activity);
  }

  /** Starts a void Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1> Promise<Void> executeActivityAsync(
      Functions.Proc1<A1> activity, ActivityInvocationOptions options, A1 arg1) {
    return WorkflowInternal.executeActivityAsync(options, () -> activity.apply(arg1));
  }

  /** Starts a void Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2> Promise<Void> executeActivityAsync(
      Functions.Proc2<A1, A2> activity, ActivityInvocationOptions options, A1 arg1, A2 arg2) {
    return WorkflowInternal.executeActivityAsync(options, () -> activity.apply(arg1, arg2));
  }

  /** Starts a void Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3> Promise<Void> executeActivityAsync(
      Functions.Proc3<A1, A2, A3> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3) {
    return WorkflowInternal.executeActivityAsync(options, () -> activity.apply(arg1, arg2, arg3));
  }

  /** Starts a void Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3, A4> Promise<Void> executeActivityAsync(
      Functions.Proc4<A1, A2, A3, A4> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4) {
    return WorkflowInternal.executeActivityAsync(
        options, () -> activity.apply(arg1, arg2, arg3, arg4));
  }

  /** Starts a void Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3, A4, A5> Promise<Void> executeActivityAsync(
      Functions.Proc5<A1, A2, A3, A4, A5> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5) {
    return WorkflowInternal.executeActivityAsync(
        options, () -> activity.apply(arg1, arg2, arg3, arg4, arg5));
  }

  /** Starts a void Activity with options that apply only to this invocation. */
  @Experimental
  public static <A1, A2, A3, A4, A5, A6> Promise<Void> executeActivityAsync(
      Functions.Proc6<A1, A2, A3, A4, A5, A6> activity,
      ActivityInvocationOptions options,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      A6 arg6) {
    return WorkflowInternal.executeActivityAsync(
        options, () -> activity.apply(arg1, arg2, arg3, arg4, arg5, arg6));
  }

  /**
   * Creates client stub to local activities that implement given interface.
   *
   * @param activityInterface interface type implemented by activities
   */
  public static <T> T newLocalActivityStub(Class<T> activityInterface) {
    return WorkflowInternal.newLocalActivityStub(activityInterface, null, null);
  }

  /**
   * Creates client stub to local activities that implement given interface. A local activity is
   * similar to a regular activity, but with some key differences: 1. Local activity is scheduled
   * and run by the workflow worker locally. 2. Local activity does not need Temporal server to
   * schedule activity task and does not rely on activity worker. 3. Local activity is for short
   * living activities (usually finishes within seconds). 4. Local activity cannot heartbeat.
   *
   * @param activityInterface interface type implemented by activities
   * @param options options that together with the properties of {@link
   *     io.temporal.activity.ActivityMethod} specify the activity invocation parameters.
   */
  public static <T> T newLocalActivityStub(
      Class<T> activityInterface, LocalActivityOptions options) {
    return WorkflowInternal.newLocalActivityStub(activityInterface, options, null);
  }

  /**
   * Creates client stub to local activities that implement given interface.
   *
   * @param activityInterface interface type implemented by activities
   * @param options options that together with the properties of {@link
   *     io.temporal.activity.ActivityMethod} specify the activity invocation parameters
   * @param activityMethodOptions activity method-specific invocation parameters
   */
  public static <T> T newLocalActivityStub(
      Class<T> activityInterface,
      LocalActivityOptions options,
      Map<String, LocalActivityOptions> activityMethodOptions) {
    return WorkflowInternal.newLocalActivityStub(activityInterface, options, activityMethodOptions);
  }

  /**
   * Creates non typed client stub to local activities. Allows executing activities by their string
   * name.
   *
   * @param options specify the local activity invocation parameters.
   */
  public static ActivityStub newUntypedLocalActivityStub(LocalActivityOptions options) {
    return WorkflowInternal.newUntypedLocalActivityStub(options);
  }

  /**
   * Creates client stub that can be used to start a child workflow that implements the given
   * interface using parent options. Child workflow options predefined through {@link
   * io.temporal.worker.WorkflowImplementationOptions.Builder#setChildWorkflowOptions(Map)} and
   * {@link io.temporal.worker.WorkflowImplementationOptions.Builder#setDefaultChildWorkflowOptions(
   * ChildWorkflowOptions)} are applied. Use {@link #newExternalWorkflowStub(Class, String)} to get
   * a stub to signal a workflow without starting it.
   *
   * @param workflowInterface interface type implemented by activities
   */
  public static <T> T newChildWorkflowStub(Class<T> workflowInterface) {
    return WorkflowInternal.newChildWorkflowStub(workflowInterface, null);
  }

  /**
   * Creates client stub that can be used to start a child workflow that implements given interface.
   * Use {@link #newExternalWorkflowStub(Class, String)} to get a stub to signal a workflow without
   * starting it.
   *
   * @param workflowInterface interface type implemented by activities
   * @param options options passed to the child workflow. Each non-null field overrides the
   *     corresponding field of the child workflow options predefined through {@link
   *     io.temporal.worker.WorkflowImplementationOptions.Builder#setChildWorkflowOptions(Map)} and
   *     {@link
   *     io.temporal.worker.WorkflowImplementationOptions.Builder#setDefaultChildWorkflowOptions(
   *     ChildWorkflowOptions)}.
   */
  public static <T> T newChildWorkflowStub(
      Class<T> workflowInterface, ChildWorkflowOptions options) {
    return WorkflowInternal.newChildWorkflowStub(workflowInterface, options);
  }

  /**
   * Creates client stub that can be used to communicate to an existing workflow execution.
   *
   * @param workflowInterface interface type implemented by activities
   * @param workflowId id of the workflow to communicate with.
   */
  public static <R> R newExternalWorkflowStub(
      Class<? extends R> workflowInterface, String workflowId) {
    WorkflowExecution execution = WorkflowExecution.newBuilder().setWorkflowId(workflowId).build();
    return WorkflowInternal.newExternalWorkflowStub(workflowInterface, execution);
  }

  /**
   * Creates client stub that can be used to communicate to an existing workflow execution.
   *
   * @param workflowInterface interface type implemented by activities
   * @param execution execution of the workflow to communicate with.
   */
  public static <R> R newExternalWorkflowStub(
      Class<? extends R> workflowInterface, WorkflowExecution execution) {
    return WorkflowInternal.newExternalWorkflowStub(workflowInterface, execution);
  }

  /**
   * Extracts workflow execution from a stub created through {@link #newChildWorkflowStub(Class,
   * ChildWorkflowOptions)} or {@link #newExternalWorkflowStub(Class, String)}. Wrapped in a Promise
   * as child workflow start is asynchronous. For an external workflow the returned promise is
   * already completed.
   */
  public static Promise<WorkflowExecution> getWorkflowExecution(Object workflowStub) {
    return WorkflowInternal.getWorkflowExecution(workflowStub);
  }

  /**
   * Creates untyped client stub that can be used to start and signal a child workflow.
   *
   * @param workflowType name of the workflow type to start.
   * @param options options passed to the child workflow. Each non-null field overrides the
   *     corresponding field of the child workflow options predefined through {@link
   *     io.temporal.worker.WorkflowImplementationOptions.Builder#setChildWorkflowOptions(Map)} and
   *     {@link
   *     io.temporal.worker.WorkflowImplementationOptions.Builder#setDefaultChildWorkflowOptions(
   *     ChildWorkflowOptions)}.
   */
  public static ChildWorkflowStub newUntypedChildWorkflowStub(
      String workflowType, ChildWorkflowOptions options) {
    return WorkflowInternal.newUntypedChildWorkflowStub(workflowType, options);
  }

  /**
   * Creates untyped client stub that can be used to start and signal a child workflow. All options
   * are inherited from the parent, except for the child workflow options predefined through {@link
   * io.temporal.worker.WorkflowImplementationOptions.Builder#setChildWorkflowOptions(Map)} and
   * {@link io.temporal.worker.WorkflowImplementationOptions.Builder#setDefaultChildWorkflowOptions(
   * ChildWorkflowOptions)}, which are applied.
   *
   * @param workflowType name of the workflow type to start.
   */
  public static ChildWorkflowStub newUntypedChildWorkflowStub(String workflowType) {
    return WorkflowInternal.newUntypedChildWorkflowStub(workflowType, null);
  }

  /**
   * Creates untyped client stub that can be used to signal or cancel an existing workflow
   * execution.
   *
   * @param execution execution of the workflow to communicate with.
   */
  public static ExternalWorkflowStub newUntypedExternalWorkflowStub(WorkflowExecution execution) {
    return WorkflowInternal.newUntypedExternalWorkflowStub(execution);
  }

  /**
   * Creates untyped client stub that can be used to signal or cancel an existing workflow
   * execution.
   *
   * @param workflowId id of the workflow to communicate with.
   */
  public static ExternalWorkflowStub newUntypedExternalWorkflowStub(String workflowId) {
    WorkflowExecution execution = WorkflowExecution.newBuilder().setWorkflowId(workflowId).build();
    return Workflow.newUntypedExternalWorkflowStub(execution);
  }

  /**
   * Creates a client stub that can be used to continue this workflow as a new run.
   *
   * @param workflowInterface an interface type implemented by the next run of the workflow
   */
  public static <T> T newContinueAsNewStub(
      Class<T> workflowInterface, ContinueAsNewOptions options) {
    return WorkflowInternal.newContinueAsNewStub(workflowInterface, options);
  }

  /**
   * Creates a client stub that can be used to continue this workflow as a new run.
   *
   * @param workflowInterface an interface type implemented by the next run of the workflow
   */
  public static <T> T newContinueAsNewStub(Class<T> workflowInterface) {
    return WorkflowInternal.newContinueAsNewStub(workflowInterface, null);
  }

  /**
   * Continues the current workflow execution as a new run with the same options.
   *
   * @param args arguments of the next run.
   * @see #newContinueAsNewStub(Class)
   */
  public static void continueAsNew(Object... args) {
    Workflow.continueAsNew(null, args);
  }

  /**
   * Continues the current workflow execution as a new run with the same workflowType and overridden
   * {@code options}.
   *
   * @param options option overrides for the next run, can contain null if no overrides are needed
   * @param args arguments of the next run.
   * @see #newContinueAsNewStub(Class, ContinueAsNewOptions)
   */
  public static void continueAsNew(@Nullable ContinueAsNewOptions options, Object... args) {
    Workflow.continueAsNew(null, options, args);
  }

  /**
   * Continues the current workflow execution as a new run possibly overriding the workflow type and
   * options.
   *
   * @param workflowType workflow type override for the next run, can contain null if no override is
   *     needed
   * @param options option overrides for the next run, can contain null if no overrides are needed
   * @param args arguments of the next run.
   * @see #newContinueAsNewStub(Class)
   * @deprecated use {@link #continueAsNew(String, ContinueAsNewOptions, Object...)}
   */
  @Deprecated
  public static void continueAsNew(
      Optional<String> workflowType, Optional<ContinueAsNewOptions> options, Object... args) {
    WorkflowInternal.continueAsNew(workflowType.orElse(null), options.orElse(null), args);
  }

  /**
   * Continues the current workflow execution as a new run possibly overriding the workflow type and
   * options.
   *
   * @param workflowType workflow type override for the next run, can be null of no override is
   *     needed
   * @param options option overrides for the next run, can be null if no overrides are needed
   * @param args arguments of the next run.
   * @see #newContinueAsNewStub(Class)
   */
  public static void continueAsNew(
      @Nullable String workflowType, @Nullable ContinueAsNewOptions options, Object... args) {
    WorkflowInternal.continueAsNew(workflowType, options, args);
  }

  /**
   * Returns information about current workflow execution.
   *
   * <p>Note: Can only be called within the context of a workflow. Will throw an error if called
   * outside a workflow context.
   *
   * @return current workflow info.
   */
  public static WorkflowInfo getInfo() {
    return WorkflowInternal.getWorkflowInfo();
  }

  /**
   * Returns information about current workflow update.
   *
   * <p>Note: Should only be called within the context of an update handler thread in a workflow.
   * Will return an empty Optional if called outside an update handler thread inside a workflow
   * context. Will throw an error if called outside a workflow context.
   *
   * @return current workflow update info.
   */
  public static Optional<UpdateInfo> getCurrentUpdateInfo() {
    return WorkflowInternal.getCurrentUpdateInfo();
  }

  /**
   * Extract deserialized Memo associated with given key
   *
   * @param key memo key
   * @param valueClass Java class to deserialize into
   * @return deserialized Memo or null if the key is not present in the memo
   */
  public static <T> Object getMemo(String key, Class<T> valueClass) {
    return getMemo(key, valueClass, valueClass);
  }

  /**
   * Extract Memo associated with the given key and deserialized into an object of generic type as
   * is done here: {@link DataConverter#fromPayloads(int, java.util.Optional, java.lang.Class,
   * java.lang.reflect.Type)} Ex: To deserialize into {@code HashMap<String, Integer>} {@code
   * Workflow.getMemo(key, Map.class, new TypeToken<HashMap<String, Integer>>() {}.getType())}
   *
   * @param key memo key
   * @param valueClass Java class to deserialize into
   * @param genericType type parameter for the generic class
   * @return deserialized Memo or null if the key is not present in the memo
   */
  public static <T> T getMemo(String key, Class<T> valueClass, Type genericType) {
    return WorkflowInternal.getMemo(key, valueClass, genericType);
  }

  /**
   * Wraps the Runnable method argument in a {@link CancellationScope}. The {@link
   * CancellationScope#run()} calls {@link Runnable#run()} on the wrapped Runnable. The returned
   * CancellationScope can be used to cancel the wrapped code. The cancellation semantic depends on
   * the operation the code is blocked on. For example activity or child workflow is first canceled
   * then throws a {@link CanceledFailure}. The same applies for {@link Workflow#sleep(long)}
   * operation. When an activity or a child workflow is invoked asynchronously then they get
   * canceled and a {@link Promise} that contains their result will throw {@link CanceledFailure}
   * when {@link Promise#get()} is called.
   *
   * <p>The new cancellation scope {@link CancellationScope#current()} is linked to the parent one.
   * If the parent one is canceled then all the children scopes are wrapped within a root
   * cancellation scope which gets canceled when a workflow is canceled through the Temporal
   * CancelWorkflowExecution API. To perform cleanup operations that require blocking after the
   * current scope is canceled use a scope created through {@link
   * #newDetachedCancellationScope(Runnable)}.
   *
   * <p>Example of running activities in parallel and cancelling them after a specified timeout.
   *
   * <pre><code>
   *     List&lt;Promise&lt;String&gt;&gt; results = new ArrayList&lt;&gt;();
   *     CancellationScope scope = Workflow.newDetachedCancellationScope(() -&gt; {
   *        Async.function(activities::a1);
   *        Async.function(activities::a2);
   *     });
   *     scope.run(); // returns immediately as the activities are invoked asynchronously
   *     Workflow.sleep(Duration.ofHours(1));
   *     // Cancels any activity in the scope that is still running
   *     scope.cancel("one hour passed");
   *
   * </code></pre>
   *
   * @param runnable parameter to wrap in a cancellation scope.
   * @return wrapped parameter.
   */
  public static CancellationScope newCancellationScope(Runnable runnable) {
    return WorkflowInternal.newCancellationScope(false, runnable);
  }

  /**
   * Wraps a procedure in a CancellationScope. The procedure receives the wrapping CancellationScope
   * as a parameter. Useful when cancellation is requested from within the wrapped code. The
   * following example cancels the sibling activity on any failure.
   *
   * <pre><code>
   *               Workflow.newCancellationScope(
   *                   (scope) -&gt; {
   *                     Promise<Void> p1 = Async.proc(activities::a1).exceptionally(ex-&gt;
   *                        {
   *                           scope.cancel("a1 failed");
   *                           return null;
   *                        });
   *
   *                     Promise<Void> p2 = Async.proc(activities::a2).exceptionally(ex-&gt;
   *                        {
   *                           scope.cancel("a2 failed");
   *                           return null;
   *                        });
   *                     Promise.allOf(p1, p2).get();
   *                   })
   *               .run();
   * </code></pre>
   *
   * @param proc code to wrap in the cancellation scope
   * @return wrapped proc
   */
  public static CancellationScope newCancellationScope(Functions.Proc1<CancellationScope> proc) {
    return WorkflowInternal.newCancellationScope(false, proc);
  }

  /**
   * Creates a CancellationScope {@link CancellationScope#run()} that is not linked to a parent
   * scope must be called to execute the code the scope wraps. The detached scope is needed to
   * execute cleanup code after a workflow is canceled which cancels the root scope that wraps
   * the @WorkflowMethod invocation. Here is an example usage:
   *
   * <pre><code>
   *  try {
   *     // workflow logic
   *  } catch (CanceledFailure e) {
   *     CancellationScope detached = Workflow.newDetachedCancellationScope(() -&gt; {
   *         // cleanup logic
   *     });
   *     detached.run();
   *  }
   * </code></pre>
   *
   * @param runnable parameter to wrap in a cancellation scope.
   * @return wrapped parameter.
   * @see #newCancellationScope(Runnable)
   */
  public static CancellationScope newDetachedCancellationScope(Runnable runnable) {
    return WorkflowInternal.newCancellationScope(true, runnable);
  }

  /**
   * Create new timer. Note that Temporal service time resolution is in seconds. So all durations
   * are rounded <b>up</b> to the nearest second.
   *
   * @return feature that becomes ready when at least specified number of seconds passes. promise is
   *     failed with {@link CanceledFailure} if enclosing scope is canceled.
   */
  public static Promise<Void> newTimer(Duration delay) {
    return WorkflowInternal.newTimer(delay);
  }

  /**
   * Create new timer with options. Note that Temporal service time resolution is in seconds. So all
   * durations are rounded <b>up</b> to the nearest second.
   *
   * @return feature that becomes ready when at least specified number of seconds passes. promise is
   *     failed with {@link CanceledFailure} if enclosing scope is canceled.
   */
  public static Promise<Void> newTimer(Duration delay, TimerOptions options) {
    return WorkflowInternal.newTimer(delay, options);
  }

  /**
   * @deprecated use {@link #newWorkflowQueue(int)} instead. An implementation returned by this
   *     method has a bug.
   */
  @Deprecated
  public static <E> WorkflowQueue<E> newQueue(int capacity) {
    return WorkflowInternal.newQueue(capacity);
  }

  /**
   * Create a new instance of a {@link WorkflowQueue} implementation that is adapted to be used from
   * a workflow code.
   *
   * @param capacity the maximum size of the queue
   * @return new instance of {@link WorkflowQueue}
   */
  public static <E> WorkflowQueue<E> newWorkflowQueue(int capacity) {
    return WorkflowInternal.newWorkflowQueue(capacity);
  }

  public static <E> CompletablePromise<E> newPromise() {
    return WorkflowInternal.newCompletablePromise();
  }

  public static <E> Promise<E> newPromise(E value) {
    return WorkflowInternal.newPromise(value);
  }

  public static <E> Promise<E> newFailedPromise(Exception failure) {
    return WorkflowInternal.newFailedPromise(failure);
  }

  /**
   * Creates an {@link EventGroup}, which can be used to associate related workflow commands so that
   * their resulting history events can be presented together in UI/CLI.
   *
   * @param id ID of the group. Must not be empty. Commands associated with groups that have the
   *     same ID are presented together, even if they were associated with distinct {@link
   *     EventGroup} instances.
   * @see EventGroup
   */
  @Experimental
  public static EventGroup newEventGroup(String id) {
    return WorkflowInternal.newEventGroup(id, null);
  }

  /**
   * Creates an {@link EventGroup} with options, such as a display label.
   *
   * @param id ID of the group. Must not be empty. Commands associated with groups that have the
   *     same ID are presented together, even if they were associated with distinct {@link
   *     EventGroup} instances, or have different labels.
   * @param options options of the group.
   * @see #newEventGroup(String)
   */
  @Experimental
  public static EventGroup newEventGroup(String id, EventGroupOptions options) {
    return WorkflowInternal.newEventGroup(id, options);
  }

  /**
   * Creates a {@link WorkflowLock} implementation that can be used from workflow code.
   *
   * <p>Note: The lock returned is not reentrant. If a workflow thread tries to acquire a lock that
   * it already holds, the call will block indefinitely.
   *
   * @return new instance of {@link WorkflowLock}
   */
  public static WorkflowLock newWorkflowLock() {
    return WorkflowInternal.newWorkflowLock();
  }

  /**
   * Creates a {@link WorkflowSemaphore} implementation that can be used from workflow code.
   *
   * @param permits the given number of permits for the semaphore.
   * @return new instance of {@link WorkflowSemaphore}
   */
  public static WorkflowSemaphore newWorkflowSemaphore(int permits) {
    return WorkflowInternal.newWorkflowSemaphore(permits);
  }

  /**
   * Registers an implementation object. The object must implement at least one interface annotated
   * with {@link WorkflowInterface}. All its methods annotated with @{@link SignalMethod}
   * and @{@link QueryMethod} are registered.
   *
   * <p>There is no need to register the top level workflow implementation object as it is done
   * implicitly by the framework on object startup.
   *
   * <p>An attempt to register a duplicated query is going to fail with {@link
   * IllegalArgumentException}
   */
  public static void registerListener(Object listener) {
    WorkflowInternal.registerListener(listener);
  }

  /**
   * Must be used to get current time instead of {@link System#currentTimeMillis()} to guarantee
   * determinism.
   */
  public static long currentTimeMillis() {
    return WorkflowInternal.currentTimeMillis();
  }

  /** Must be called instead of {@link Thread#sleep(long)} to guarantee determinism. */
  public static void sleep(Duration duration) {
    WorkflowInternal.sleep(duration);
  }

  /** Must be called instead of {@link Thread#sleep(long)} to guarantee determinism. */
  public static void sleep(long millis) {
    WorkflowInternal.sleep(Duration.ofMillis(millis));
  }

  /**
   * Must be called instead of {@link Thread#sleep(long)} to guarantee determinism.
   *
   * @param duration time to sleep.
   * @param options options for the underlying timer, such as its summary.
   * @see #newTimer(Duration, TimerOptions)
   */
  public static void sleep(Duration duration, TimerOptions options) {
    WorkflowInternal.sleep(duration, options);
  }

  /**
   * Must be called instead of {@link Thread#sleep(long)} to guarantee determinism.
   *
   * @param millis time to sleep, in milliseconds.
   * @param options options for the underlying timer, such as its summary.
   * @see #newTimer(Duration, TimerOptions)
   */
  public static void sleep(long millis, TimerOptions options) {
    WorkflowInternal.sleep(Duration.ofMillis(millis), options);
  }

  /**
   * Block current thread until unblockCondition is evaluated to true.
   *
   * @param unblockCondition condition that should return true to indicate that thread should
   *     unblock. The condition is called on every state transition, so it should never call any
   *     blocking operations or contain code that mutates any workflow state. It should also not
   *     contain any time based conditions. Use {@link #await(Duration, Supplier)} for those
   *     instead.
   * @throws CanceledFailure if thread (or current {@link CancellationScope} was canceled).
   */
  public static void await(Supplier<Boolean> unblockCondition) {
    WorkflowInternal.await(
        "await",
        () -> {
          CancellationScope.throwCanceled();
          return unblockCondition.get();
        });
  }

  /**
   * Block current workflow thread until unblockCondition is evaluated to true or timeoutMillis
   * passes.
   *
   * @param timeout time to unblock even if unblockCondition is not satisfied.
   * @param unblockCondition condition that should return true to indicate that thread should
   *     unblock. The condition is called on every state transition, so it should not contain any
   *     code that mutates any workflow state. It should also not contain any time based conditions.
   *     Use timeout parameter for those.
   * @return false if timed out.
   * @throws CanceledFailure if thread (or current {@link CancellationScope} was canceled).
   */
  public static boolean await(Duration timeout, Supplier<Boolean> unblockCondition) {
    return WorkflowInternal.await(
        timeout,
        "await",
        () -> {
          CancellationScope.throwCanceled();
          return unblockCondition.get();
        });
  }

  /**
   * Block current workflow thread until unblockCondition is evaluated to true or timeout passes.
   *
   * @param timeout time to unblock even if unblockCondition is not satisfied.
   * @param options options for the timer that implements the timeout, such as its summary.
   * @param unblockCondition condition that should return true to indicate that thread should
   *     unblock. The condition is called on every state transition, so it should not contain any
   *     code that mutates any workflow state. It should also not contain any time based conditions.
   *     Use timeout parameter for those.
   * @return false if timed out.
   * @throws CanceledFailure if thread (or current {@link CancellationScope} was canceled).
   * @see #newTimer(Duration, TimerOptions)
   */
  public static boolean await(
      Duration timeout, TimerOptions options, Supplier<Boolean> unblockCondition) {
    return WorkflowInternal.await(
        timeout,
        options,
        "await",
        () -> {
          CancellationScope.throwCanceled();
          return unblockCondition.get();
        });
  }

  /**
   * Invokes function retrying in case of failures according to retry options. Synchronous variant.
   * Use {@link Async#retry(RetryOptions, Optional, Functions.Func)} for asynchronous functions.
   *
   * @param options retry options that specify retry policy
   * @param expiration stop retrying after this interval if provided
   * @param fn function to invoke and retry
   * @return result of the function or the last failure.
   */
  public static <R> R retry(
      RetryOptions options, Optional<Duration> expiration, Functions.Func<R> fn) {
    return WorkflowInternal.retry(options, expiration, fn);
  }

  /**
   * Invokes function retrying in case of failures according to retry options. Synchronous variant.
   * Use {@link Async#retry(RetryOptions, Optional, Functions.Func)} for asynchronous functions.
   *
   * @param options retry options that specify retry policy
   * @param expiration if specified stop retrying after this interval
   * @param proc procedure to invoke and retry
   */
  public static void retry(
      RetryOptions options, Optional<Duration> expiration, Functions.Proc proc) {
    WorkflowInternal.retry(
        options,
        expiration,
        () -> {
          proc.apply();
          return null;
        });
  }

  /**
   * If there is a need to return a checked exception from a workflow implementation do not add the
   * exception to a method signature but wrap it using this method before rethrowing. The library
   * code will unwrap it automatically using when propagating exception to a remote caller. {@link
   * RuntimeException} are just returned from this method without modification.
   *
   * <p>The reason for such design is that returning originally thrown exception from a remote call
   * (which child workflow and activity invocations are ) would not allow adding context information
   * about a failure, like activity and child workflow id. So stubs always throw a subclass of
   * {@link ActivityFailure} from calls to an activity and subclass of {@link ChildWorkflowFailure}
   * from calls to a child workflow. The original exception is attached as a cause to these wrapper
   * exceptions. So as exceptions are always wrapped adding checked ones to method signature causes
   * more pain than benefit.
   *
   * <pre>
   * try {
   *     return someCall();
   * } catch (Exception e) {
   *     throw Workflow.wrap(e);
   * }
   * </pre>
   *
   * @return CheckedExceptionWrapper if e is checked or original exception if e extends
   *     RuntimeException.
   */
  public static RuntimeException wrap(Exception e) {
    return WorkflowInternal.wrap(e);
  }

  /**
   * Replay safe way to generate UUID.
   *
   * <p>Must be used instead of {@link UUID#randomUUID()} which relies on a random generator, thus
   * leads to non-deterministic code which is prohibited inside a workflow.
   *
   * <p>During replay, the same sequence of calls produces the same UUIDs. After a workflow reset,
   * calls before the reset point reproduce the original UUIDs, while calls after it use the new run
   * ID and generate different UUIDs.
   */
  public static UUID randomUUID() {
    return WorkflowInternal.randomUUID();
  }

  /** Replay safe random numbers generator. Seeded differently for each workflow instance. */
  public static Random newRandom() {
    return WorkflowInternal.newRandom();
  }

  /**
   * True if workflow code is being replayed.
   *
   * <p><b>Warning!</b> Never make workflow logic depend on this flag as it is going to break
   * determinism. The only reasonable uses for this flag are deduping external never failing side
   * effects like logging or metric reporting.
   *
   * <p>This method always returns false if called from a non workflow thread.
   *
   * @deprecated use {@link WorkflowUnsafe#isReplaying()}
   */
  @Deprecated
  public static boolean isReplaying() {
    return WorkflowUnsafe.isReplaying();
  }

  /**
   * Executes the provided function once, records its result into the workflow history. The recorded
   * result on history will be returned without executing the provided function during replay. This
   * guarantees the deterministic requirement for workflow as the exact same result will be returned
   * in replay. Common use case is to run some short non-deterministic code in workflow, like
   * getting random number. The only way to fail SideEffect is to panic which causes workflow task
   * failure. The workflow task after timeout is rescheduled and re-executed giving SideEffect
   * another chance to succeed.
   *
   * <p>Caution: do not use sideEffect function to modify any workflow state. Only use the
   * SideEffect's return value. For example this code is BROKEN:
   *
   * <pre><code>
   *  // Bad example:
   *  AtomicInteger random = new AtomicInteger();
   *  Workflow.sideEffect(() -&gt; {
   *         random.set(random.nextInt(100));
   *         return null;
   *  });
   *  // random will always be 0 in replay, thus this code is non-deterministic
   *  if random.get() &lt; 50 {
   *         ....
   *  } else {
   *         ....
   *  }
   * </code></pre>
   *
   * On replay the provided function is not executed, the random will always be 0, and the workflow
   * could take a different path breaking the determinism.
   *
   * <p>Here is the correct way to use sideEffect:
   *
   * <pre><code>
   *  // Good example:
   *  int random = Workflow.sideEffect(Integer.class, () -&gt; random.nextInt(100));
   *  if random &lt; 50 {
   *         ....
   *  } else {
   *         ....
   *  }
   * </code></pre>
   *
   * If function throws any exception it is not delivered to the workflow code. It is wrapped in
   * {@link Error} causing failure of the current workflow task.
   *
   * @param resultClass type of the side effect
   * @param func function that returns side effect value
   * @return value of the side effect
   * @see #mutableSideEffect(String, Class, BiPredicate, Functions.Func)
   */
  public static <R> R sideEffect(Class<R> resultClass, Func<R> func) {
    return WorkflowInternal.sideEffect(resultClass, resultClass, func);
  }

  /**
   * Executes the provided function once, records its result into the workflow history. The recorded
   * result on history will be returned without executing the provided function during replay. This
   * guarantees the deterministic requirement for workflow as the exact same result will be returned
   * in replay. Common use case is to run some short non-deterministic code in workflow, like
   * getting random number. The only way to fail SideEffect is to panic which causes workflow task
   * failure. The workflow task after timeout is rescheduled and re-executed giving SideEffect
   * another chance to succeed.
   *
   * <p>Caution: do not use sideEffect function to modify any workflow state. Only use the
   * SideEffect's return value. For example this code is BROKEN:
   *
   * <pre><code>
   *  // Bad example:
   *  AtomicInteger random = new AtomicInteger();
   *  Workflow.sideEffect(() -&gt; {
   *         random.set(random.nextInt(100));
   *         return null;
   *  });
   *  // random will always be 0 in replay, thus this code is non-deterministic
   *  if random.get() &lt; 50 {
   *         ....
   *  } else {
   *         ....
   *  }
   * </code></pre>
   *
   * On replay the provided function is not executed, the random will always be 0, and the workflow
   * could take a different path breaking the determinism.
   *
   * <p>Here is the correct way to use sideEffect:
   *
   * <pre><code>
   *  // Good example:
   *  int random = Workflow.sideEffect(Integer.class, () -&gt; random.nextInt(100));
   *  if random &lt; 50 {
   *         ....
   *  } else {
   *         ....
   *  }
   * </code></pre>
   *
   * If function throws any exception it is not delivered to the workflow code. It is wrapped in
   * {@link Error} causing failure of the current workflow task.
   *
   * @param resultClass class of the side effect
   * @param resultType type of the side effect. Differs from resultClass for generic types.
   * @param func function that returns side effect value
   * @return value of the side effect
   * @see #mutableSideEffect(String, Class, BiPredicate, Functions.Func)
   */
  public static <R> R sideEffect(Class<R> resultClass, Type resultType, Func<R> func) {
    return WorkflowInternal.sideEffect(resultClass, resultType, func);
  }

  /**
   * Executes the provided function once, records its result into the workflow history. The recorded
   * result on history will be returned without executing the provided function during replay. This
   * guarantees the deterministic requirement for workflow as the exact same result will be returned
   * in replay. Common use case is to run some short non-deterministic code in workflow, like
   * getting random number. The only way to fail SideEffect is to panic which causes workflow task
   * failure. The workflow task after timeout is rescheduled and re-executed giving SideEffect
   * another chance to succeed.
   *
   * <p>Caution: do not use sideEffect function to modify any workflow state. Only use the
   * SideEffect's return value. For example this code is BROKEN:
   *
   * <pre><code>
   *  // Bad example:
   *  AtomicInteger random = new AtomicInteger();
   *  Workflow.sideEffect(() -&gt; {
   *         random.set(random.nextInt(100));
   *         return null;
   *  });
   *  // random will always be 0 in replay, thus this code is non-deterministic
   *  if random.get() &lt; 50 {
   *         ....
   *  } else {
   *         ....
   *  }
   * </code></pre>
   *
   * On replay the provided function is not executed, the random will always be 0, and the workflow
   * could take a different path breaking the determinism.
   *
   * <p>Here is the correct way to use sideEffect:
   *
   * <pre><code>
   *  // Good example:
   *  int random = Workflow.sideEffect(Integer.class, () -&gt; random.nextInt(100));
   *  if random &lt; 50 {
   *         ....
   *  } else {
   *         ....
   *  }
   * </code></pre>
   *
   * If function throws any exception it is not delivered to the workflow code. It is wrapped in
   * {@link Error} causing failure of the current workflow task.
   *
   * @param resultClass class of the side effect
   * @param func function that returns side effect value
   * @param options side effect options
   * @return value of the side effect
   * @see #mutableSideEffect(String, Class, BiPredicate, Functions.Func)
   */
  public static <R> R sideEffect(Class<R> resultClass, Func<R> func, SideEffectOptions options) {
    return WorkflowInternal.sideEffect(resultClass, resultClass, func, options);
  }

  /**
   * Executes the provided function once, records its result into the workflow history. The recorded
   * result on history will be returned without executing the provided function during replay. This
   * guarantees the deterministic requirement for workflow as the exact same result will be returned
   * in replay. Common use case is to run some short non-deterministic code in workflow, like
   * getting random number. The only way to fail SideEffect is to panic which causes workflow task
   * failure. The workflow task after timeout is rescheduled and re-executed giving SideEffect
   * another chance to succeed.
   *
   * <p>Caution: do not use sideEffect function to modify any workflow state. Only use the
   * SideEffect's return value. For example this code is BROKEN:
   *
   * <pre><code>
   *  // Bad example:
   *  AtomicInteger random = new AtomicInteger();
   *  Workflow.sideEffect(() -&gt; {
   *         random.set(random.nextInt(100));
   *         return null;
   *  });
   *  // random will always be 0 in replay, thus this code is non-deterministic
   *  if random.get() &lt; 50 {
   *         ....
   *  } else {
   *         ....
   *  }
   * </code></pre>
   *
   * On replay the provided function is not executed, the random will always be 0, and the workflow
   * could take a different path breaking the determinism.
   *
   * <p>Here is the correct way to use sideEffect:
   *
   * <pre><code>
   *  // Good example:
   *  int random = Workflow.sideEffect(Integer.class, () -&gt; random.nextInt(100));
   *  if random &lt; 50 {
   *         ....
   *  } else {
   *         ....
   *  }
   * </code></pre>
   *
   * If function throws any exception it is not delivered to the workflow code. It is wrapped in
   * {@link Error} causing failure of the current workflow task.
   *
   * @param resultClass class of the side effect
   * @param resultType type of the side effect. Differs from resultClass for generic types.
   * @param func function that returns side effect value
   * @param options side effect options
   * @return value of the side effect
   * @see #mutableSideEffect(String, Class, BiPredicate, Functions.Func)
   */
  public static <R> R sideEffect(
      Class<R> resultClass, Type resultType, Func<R> func, SideEffectOptions options) {
    return WorkflowInternal.sideEffect(resultClass, resultType, func, options);
  }

  /**
   * {@code mutableSideEffect} is similar to {@link #sideEffect(Class, Functions.Func)} in allowing
   * calls of non-deterministic functions from workflow code.
   *
   * <p>The difference between {@code mutableSideEffect} and {@link #sideEffect(Class,
   * Functions.Func)} is that every new {@code sideEffect} call in non-replay mode results in a new
   * marker event recorded into the history. However, {@code mutableSideEffect} only records a new
   * marker if a value has changed. During the replay, {@code mutableSideEffect} will not execute
   * the function again, but it will return the exact same value as it was returning during the
   * non-replay run.
   *
   * <p>One good use case of {@code mutableSideEffect} is to access a dynamically changing config
   * without breaking determinism. Even if called very frequently the config value is recorded only
   * when it changes not causing any performance degradation due to a large history size.
   *
   * <p>Caution: do not use {@code mutableSideEffect} function to modify any workflow state. Only
   * use the mutableSideEffect's return value.
   *
   * <p>If function throws any exception it is not delivered to the workflow code. It is wrapped in
   * {@link Error} causing failure of the current workflow task.
   *
   * @param id unique identifier of this side effect
   * @param updated used to decide if a new value should be recorded. A func result is recorded only
   *     if call to updated with stored and a new value as arguments returns true. It is not called
   *     for the first value.
   * @param resultClass class of the side effect
   * @param func function that produces a value. This function can contain non-deterministic code.
   * @see #sideEffect(Class, Functions.Func)
   */
  public static <R> R mutableSideEffect(
      String id, Class<R> resultClass, BiPredicate<R, R> updated, Func<R> func) {
    return WorkflowInternal.mutableSideEffect(id, resultClass, resultClass, updated, func);
  }

  /**
   * {@code mutableSideEffect} is similar to {@link #sideEffect(Class, Functions.Func)} in allowing
   * calls of non-deterministic functions from workflow code.
   *
   * <p>The difference between {@code mutableSideEffect} and {@link #sideEffect(Class,
   * Functions.Func)} is that every new {@code sideEffect} call in non-replay mode results in a new
   * marker event recorded into the history. However, {@code mutableSideEffect} only records a new
   * marker if a value has changed. During the replay, {@code mutableSideEffect} will not execute
   * the function again, but it will return the exact same value as it was returning during the
   * non-replay run.
   *
   * <p>One good use case of {@code mutableSideEffect} is to access a dynamically changing config
   * without breaking determinism. Even if called very frequently the config value is recorded only
   * when it changes not causing any performance degradation due to a large history size.
   *
   * <p>Caution: do not use {@code mutableSideEffect} function to modify any workflow state. Only
   * use the mutableSideEffect's return value.
   *
   * <p>If function throws any exception it is not delivered to the workflow code. It is wrapped in
   * {@link Error} causing failure of the current workflow task.
   *
   * @param id unique identifier of this side effect
   * @param updated used to decide if a new value should be recorded. A func result is recorded only
   *     if call to updated with stored and a new value as arguments returns true. It is not called
   *     for the first value.
   * @param resultClass class of the side effect
   * @param resultType type of the side effect. Differs from resultClass for generic types.
   * @param func function that produces a value. This function can contain non-deterministic code.
   * @see #sideEffect(Class, Functions.Func)
   */
  public static <R> R mutableSideEffect(
      String id, Class<R> resultClass, Type resultType, BiPredicate<R, R> updated, Func<R> func) {
    return WorkflowInternal.mutableSideEffect(id, resultClass, resultType, updated, func);
  }

  /**
   * {@code mutableSideEffect} is similar to {@link #sideEffect(Class, Functions.Func)} in allowing
   * calls of non-deterministic functions from workflow code.
   *
   * <p>The difference between {@code mutableSideEffect} and {@link #sideEffect(Class,
   * Functions.Func)} is that every new {@code sideEffect} call in non-replay mode results in a new
   * marker event recorded into the history. However, {@code mutableSideEffect} only records a new
   * marker if a value has changed. During the replay, {@code mutableSideEffect} will not execute
   * the function again, but it will return the exact same value as it was returning during the
   * non-replay run.
   *
   * <p>One good use case of {@code mutableSideEffect} is to access a dynamically changing config
   * without breaking determinism. Even if called very frequently the config value is recorded only
   * when it changes not causing any performance degradation due to a large history size.
   *
   * <p>Caution: do not use {@code mutableSideEffect} function to modify any workflow state. Only
   * use the mutableSideEffect's return value.
   *
   * <p>If function throws any exception it is not delivered to the workflow code. It is wrapped in
   * {@link Error} causing failure of the current workflow task.
   *
   * @param id unique identifier of this side effect
   * @param updated used to decide if a new value should be recorded. A func result is recorded only
   *     if call to updated with stored and a new value as arguments returns true. It is not called
   *     for the first value.
   * @param resultClass class of the side effect
   * @param func function that produces a value. This function can contain non-deterministic code.
   * @param options options for mutable side effect
   * @see #sideEffect(Class, Functions.Func)
   */
  public static <R> R mutableSideEffect(
      String id,
      Class<R> resultClass,
      BiPredicate<R, R> updated,
      Func<R> func,
      MutableSideEffectOptions options) {
    return WorkflowInternal.mutableSideEffect(id, resultClass, resultClass, updated, func, options);
  }

  /**
   * {@code mutableSideEffect} is similar to {@link #sideEffect(Class, Functions.Func)} in allowing
   * calls of non-deterministic functions from workflow code.
   *
   * <p>The difference between {@code mutableSideEffect} and {@link #sideEffect(Class,
   * Functions.Func)} is that every new {@code sideEffect} call in non-replay mode results in a new
   * marker event recorded into the history. However, {@code mutableSideEffect} only records a new
   * marker if a value has changed. During the replay, {@code mutableSideEffect} will not execute
   * the function again, but it will return the exact same value as it was returning during the
   * non-replay run.
   *
   * <p>One good use case of {@code mutableSideEffect} is to access a dynamically changing config
   * without breaking determinism. Even if called very frequently the config value is recorded only
   * when it changes not causing any performance degradation due to a large history size.
   *
   * <p>Caution: do not use {@code mutableSideEffect} function to modify any workflow state. Only
   * use the mutableSideEffect's return value.
   *
   * <p>If function throws any exception it is not delivered to the workflow code. It is wrapped in
   * {@link Error} causing failure of the current workflow task.
   *
   * @param id unique identifier of this side effect
   * @param updated used to decide if a new value should be recorded. A func result is recorded only
   *     if call to updated with stored and a new value as arguments returns true. It is not called
   *     for the first value.
   * @param resultClass class of the side effect
   * @param resultType type of the side effect. Differs from resultClass for generic types.
   * @param func function that produces a value. This function can contain non-deterministic code.
   * @param options options for mutable side effect
   * @see #sideEffect(Class, Functions.Func)
   */
  public static <R> R mutableSideEffect(
      String id,
      Class<R> resultClass,
      Type resultType,
      BiPredicate<R, R> updated,
      Func<R> func,
      MutableSideEffectOptions options) {
    return WorkflowInternal.mutableSideEffect(id, resultClass, resultType, updated, func, options);
  }

  /**
   * {@code getVersion} is used to safely perform backwards incompatible changes to workflow
   * definitions. It is not allowed to update workflow code while there are workflows running as it
   * is going to break determinism. The solution is to have both old code that is used to replay
   * existing workflows as well as the new one that is used when it is executed for the first time.\
   *
   * <p>{@code getVersion} returns maxSupported version when it is executed for the first time,
   * unless the worker has a {@link io.temporal.worker.PreferredVersionProvider} configured. This
   * version is recorded into the workflow history as a marker event. Even if maxSupported version
   * or the worker preference is changed, the version that was recorded is returned on replay.
   * DefaultVersion constant contains version of code that wasn't versioned before.
   *
   * <p>For example initially workflow has the following code:
   *
   * <pre><code>
   * result = testActivities.activity1();
   * </code></pre>
   *
   * it should be updated to
   *
   * <pre><code>
   * result = testActivities.activity2();
   * </code></pre>
   *
   * The backwards compatible way to execute the update is
   *
   * <pre><code>
   * int version = Workflow.getVersion("fooChange", Workflow.DEFAULT_VERSION, 1);
   * String result;
   * if (version == Workflow.DEFAULT_VERSION) {
   *   result = testActivities.activity1();
   * } else {
   *   result = testActivities.activity2();
   * }
   * </code></pre>
   *
   * Then later if we want to have another change:
   *
   * <pre><code>
   * int version = Workflow.getVersion("fooChange", Workflow.DEFAULT_VERSION, 2);
   * String result;
   * if (version == Workflow.DEFAULT_VERSION) {
   *   result = testActivities.activity1();
   * } else if (version == 1) {
   *   result = testActivities.activity2();
   * } else {
   *   result = testActivities.activity3();
   * }
   * </code></pre>
   *
   * Later when there are no workflow executions running DefaultVersion the correspondent branch can
   * be removed:
   *
   * <pre><code>
   * int version = Workflow.getVersion("fooChange", 1, 2);
   * String result;
   * if (version == 1) {
   *   result = testActivities.activity2();
   * } else {
   *   result = testActivities.activity3();
   * }
   * </code></pre>
   *
   * It is recommended to keep the GetVersion() call even if single branch is left:
   *
   * <pre><code>
   * Workflow.getVersion("fooChange", 2, 2);
   * result = testActivities.activity3();
   * </code></pre>
   *
   * The reason to keep it is: 1) it ensures that if there is older version execution still running,
   * it will fail here and not proceed; 2) if you ever need to make more changes for “fooChange”,
   * for example change activity3 to activity4, you just need to update the maxVersion from 2 to 3.
   *
   * <p>Note that, you only need to preserve the first call to GetVersion() for each changeId. All
   * subsequent calls to GetVersion() with same changeId are safe to remove. However, if you really
   * want to get rid of the first GetVersion() call as well, you can do so, but you need to make
   * sure: 1) all older version executions are completed; 2) you can no longer use “fooChange” as
   * changeId. If you ever need to make changes to that same part, you would need to use a different
   * changeId like “fooChange-fix2”, and start minVersion from DefaultVersion again.
   *
   * @param changeId identifier of a particular change. All calls to getVersion that share a
   *     changeId are guaranteed to return the same version number. Use this to perform multiple
   *     coordinated changes that should be enabled together.
   * @param minSupported min version supported for the change
   * @param maxSupported max version supported for the change, this version is used as the current
   *     one during the original execution.
   * @return {@code maxSupported} when is originally executed. Original version recorded in the
   *     history on replays.
   */
  public static int getVersion(String changeId, int minSupported, int maxSupported) {
    return WorkflowInternal.getVersion(changeId, minSupported, maxSupported);
  }

  /**
   * Same as {@link #getVersion(String, int, int)}, with options such as Event Groups to associate
   * with the version marker and with the associated search attribute update.
   *
   * @param changeId identifier of a particular change. All calls to getVersion that share a
   *     changeId are guaranteed to return the same version number. Use this to perform multiple
   *     coordinated changes that should be enabled together.
   * @param minSupported min version supported for the change
   * @param maxSupported max version supported for the change
   * @param options options of the call
   * @return {@code maxSupported} when is originally executed. Original version recorded in the
   *     history on replays.
   */
  public static int getVersion(
      String changeId, int minSupported, int maxSupported, GetVersionOptions options) {
    return WorkflowInternal.getVersion(changeId, minSupported, maxSupported, options);
  }

  /**
   * Get scope for reporting business metrics in workflow logic. This should be used instead of
   * creating new metrics scopes as it is able to dedupe metrics during replay.
   *
   * <p>The original metrics scope is set through {@link
   * WorkflowServiceStubsOptions.Builder#setMetricsScope(Scope)} when a worker starts up.
   */
  public static Scope getMetricsScope() {
    return WorkflowInternal.getMetricsScope();
  }

  /**
   * Get logger to use inside workflow. Logs in replay mode are omitted unless {@link
   * WorkerFactoryOptions.Builder#setEnableLoggingInReplay(boolean)} is set to {@code true}.
   *
   * @param clazz class name to appear in logging.
   * @return logger to use in workflow logic.
   */
  public static Logger getLogger(Class<?> clazz) {
    return WorkflowInternal.getLogger(clazz);
  }

  /**
   * Get logger to use inside workflow. Logs in replay mode are omitted unless {@link
   * WorkerFactoryOptions.Builder#setEnableLoggingInReplay(boolean)} is set to {@code true}.
   *
   * @param name name to appear in logging.
   * @return logger to use in workflow logic.
   */
  public static Logger getLogger(String name) {
    return WorkflowInternal.getLogger(name);
  }

  /**
   * GetLastCompletionResult extract last completion result from previous run for this cron
   * workflow. This is used in combination with cron schedule. A workflow can be started with an
   * optional cron schedule. If a cron workflow wants to pass some data to next schedule, it can
   * return any data and that data will become available when next run starts.
   *
   * @param resultClass class of the return data from last run
   * @return result of last run
   * @see io.temporal.client.WorkflowOptions.Builder#setCronSchedule(String)
   */
  public static <R> R getLastCompletionResult(Class<R> resultClass) {
    return WorkflowInternal.getLastCompletionResult(resultClass, resultClass);
  }

  /**
   * Extract the latest failure from a previous run of this workflow. If any previous run of this
   * workflow has failed, this function returns that failure. If no previous runs have failed, an
   * empty optional is returned. The run you are calling this from may have been created as a retry
   * of the previous failed run or as a next cron invocation for cron workflows.
   *
   * @return The last {@link Exception} that occurred in this workflow, if there has been one.
   */
  public static Optional<Exception> getPreviousRunFailure() {
    return WorkflowInternal.getPreviousRunFailure();
  }

  /**
   * GetLastCompletionResult extract last completion result from previous run for this cron
   * workflow. This is used in combination with cron schedule. A workflow can be started with an
   * optional cron schedule. If a cron workflow wants to pass some data to next schedule, it can
   * return any data and that data will become available when next run starts.
   *
   * @param resultClass class of the return data from last run
   * @param resultType type of the return data from last run. Differs from resultClass for generic
   *     types.
   * @return result of last run
   */
  public static <R> R getLastCompletionResult(Class<R> resultClass, Type resultType) {
    return WorkflowInternal.getLastCompletionResult(resultClass, resultType);
  }

  /**
   * Get a single search attribute.
   *
   * @param name search attribute name
   * @return deserialized search attribute value
   * @throws IllegalStateException if the search attribute value is a collection of multiple (&gt;
   *     1) elements
   * @deprecated use {@link #getTypedSearchAttributes} instead.
   */
  @Deprecated
  @Nullable
  public static <T> T getSearchAttribute(String name) {
    return WorkflowInternal.getSearchAttribute(name);
  }

  /**
   * Collection returned from this method is immutable. To modify search attributes associated with
   * this workflow use {@link #upsertSearchAttributes(Map)}.
   *
   * <p>Note: This method never returns an empty list. Empty list is considered an absent value for
   * search attributes and will be returned as {@code null}.
   *
   * @param name search attribute name
   * @return immutable list of deserialized search attribute values
   * @deprecated use {@link #getTypedSearchAttributes} instead.
   */
  @Deprecated
  @Nullable
  public static <T> List<T> getSearchAttributeValues(String name) {
    return WorkflowInternal.getSearchAttributeValues(name);
  }

  /**
   * Map returned from this method is immutable. To modify search attributes associated with this
   * workflow use {@link #upsertSearchAttributes(Map)}.
   *
   * @return immutable map of search attribute names to deserialized values.
   * @deprecated use {@link #getTypedSearchAttributes} instead.
   */
  @Deprecated
  @Nonnull
  public static Map<String, List<?>> getSearchAttributes() {
    return WorkflowInternal.getSearchAttributes();
  }

  /**
   * Get immutable set of search attributes. To modify search attributes associated with this
   * workflow use {@link #upsertTypedSearchAttributes}.
   *
   * @return immutable set of search attributes.
   */
  @Nonnull
  public static SearchAttributes getTypedSearchAttributes() {
    return WorkflowInternal.getTypedSearchAttributes();
  }

  /**
   * Updates Workflow Search Attributes by merging {@code searchAttributes} to the existing Search
   * Attributes map attached to the workflow. Search Attributes are additional indexed information
   * attributed to workflow and used for search and visibility.
   *
   * <p>The search attributes can be used in query of List/Scan/Count workflow APIs. The key and its
   * value type must be registered on Temporal server side.
   *
   * <p>Supported Java types of the value:
   *
   * <ul>
   *   <li>{@link String}
   *   <li>{@link Long}, {@link Integer}, {@link Short}, {@link Byte}
   *   <li>{@link Boolean}
   *   <li>{@link Double}
   *   <li>{@link OffsetDateTime}
   *   <li>{@link Collection} of the types above
   *   <li>{@link io.temporal.common.SearchAttribute#UNSET_VALUE} can be used to unset or remove the
   *       search attribute
   * </ul>
   *
   * For example, workflow code:
   *
   * <pre><code>
   *     Map&lt;String, Object&gt; attr1 = new HashMap&lt;&gt;();
   *     attr1.put("CustomIntField", 1);
   *     attr1.put("CustomBoolField", true);
   *     Workflow.upsertSearchAttributes(attr1);
   *
   *     Map&lt;String, Object&gt; attr2 = new HashMap&lt;&gt;();
   *     attr2.put("CustomIntField", Lists.newArrayList(1, 2));
   *     attr2.put("CustomKeywordField", "Seattle");
   *     Workflow.upsertSearchAttributes(attr2);
   * </pre></code> will eventually have search attributes as:
   *
   * <pre><code>
   *     {
   *       "CustomIntField": 1, 2,
   *       "CustomBoolField": true,
   *       "CustomKeywordField": "Seattle",
   *     }
   * </pre></code>
   *
   * @param searchAttributes map of String to Object value that can be used to search in list APIs
   * @deprecated use {@link #upsertTypedSearchAttributes} instead.
   */
  // WorkflowOptions#setSearchAttributes docs needs to be kept in sync with this method
  @Deprecated
  public static void upsertSearchAttributes(Map<String, ?> searchAttributes) {
    WorkflowInternal.upsertSearchAttributes(searchAttributes);
  }

  /**
   * Updates Workflow Search Attributes by applying {@code searchAttributeUpdates} to the existing
   * Search Attributes set attached to the workflow. Search Attributes are additional indexed
   * information attributed to workflow and used for search and visibility.
   *
   * <p>The search attributes can be used in query of List/Scan/Count workflow APIs. The key and its
   * value type must be registered on Temporal server side.
   *
   * @param searchAttributeUpdates set of updates to apply to search attributes.
   */
  public static void upsertTypedSearchAttributes(
      SearchAttributeUpdate<?>... searchAttributeUpdates) {
    WorkflowInternal.upsertTypedSearchAttributes(searchAttributeUpdates);
  }

  /**
   * Same as {@link #upsertTypedSearchAttributes(SearchAttributeUpdate[])}, with options such as
   * Event Groups to associate with the update.
   *
   * @param options options of the update.
   * @param searchAttributeUpdates set of updates to apply to search attributes.
   */
  public static void upsertTypedSearchAttributes(
      UpsertSearchAttributesOptions options, SearchAttributeUpdate<?>... searchAttributeUpdates) {
    WorkflowInternal.upsertTypedSearchAttributes(options, searchAttributeUpdates);
  }

  /**
   * Updates a Workflow Memos by applying {@code memoUpdates} to the existing Memos set attached to
   * the workflow. Memos are additional non-indexed information attributed to workflow and can
   * return by describing or listing a workflow. The type of value can be any object that are
   * serializable by {@link io.temporal.common.converter.DataConverter}. To remove a memo set the
   * value null.
   */
  public static void upsertMemo(Map<String, Object> memo) {
    WorkflowInternal.upsertMemo(memo);
  }

  /**
   * Same as {@link #upsertMemo(Map)}, with options such as Event Groups to associate with the
   * update.
   */
  public static void upsertMemo(Map<String, Object> memo, UpsertMemoOptions options) {
    WorkflowInternal.upsertMemo(memo, options);
  }

  /**
   * Sets the default activity options that will be used for activity stubs that have no {@link
   * ActivityOptions} specified.<br>
   * This overrides a value provided by {@link
   * WorkflowImplementationOptions#getDefaultActivityOptions}.<br>
   * A more specific per-activity-type option specified in {@link
   * WorkflowImplementationOptions#getActivityOptions} or {@link #applyActivityOptions(Map)} takes
   * precedence over this setting.
   *
   * @param defaultActivityOptions {@link ActivityOptions} to be used as a default
   */
  public static void setDefaultActivityOptions(ActivityOptions defaultActivityOptions) {
    WorkflowInternal.setDefaultActivityOptions(defaultActivityOptions);
  }

  /**
   * @deprecated use {@link #applyActivityOptions(Map)}
   */
  @Deprecated
  public static void setActivityOptions(Map<String, ActivityOptions> activityMethodOptions) {
    WorkflowInternal.applyActivityOptions(activityMethodOptions);
  }

  /**
   * Adds activity options per activity type that will be used for an activity stub that has no
   * {@link ActivityOptions} specified.<br>
   * This method refines an original set of {@code Map<String, ActivityOptions>} provided by {@link
   * WorkflowImplementationOptions#getActivityOptions()}<br>
   * These more specific options take precedence over more generic setting {@link
   * #setDefaultActivityOptions}
   *
   * <p>If an activity type already has a {@link ActivityOptions} set by an earlier call to this
   * method or from {@link WorkflowImplementationOptions#getDefaultActivityOptions}, new {@link
   * ActivityOptions} from {@code activityTypeToOptions} will be merged into the old ones using
   * {@link ActivityOptions.Builder#mergeActivityOptions(ActivityOptions)}
   *
   * @param activityTypeToOptions a map of activity types to {@link ActivityOptions}
   */
  public static void applyActivityOptions(Map<String, ActivityOptions> activityTypeToOptions) {
    WorkflowInternal.applyActivityOptions(activityTypeToOptions);
  }

  /**
   * Sets the default local activity options that will be used for activity stubs that have no
   * {@link LocalActivityOptions} specified.<br>
   * This overrides a value provided by {@link
   * WorkflowImplementationOptions#getDefaultLocalActivityOptions}.<br>
   * A more specific per-activity-type option specified in {@link
   * WorkflowImplementationOptions#getLocalActivityOptions} or {@link
   * #applyLocalActivityOptions(Map)} takes precedence over this setting.
   *
   * @param defaultLocalActivityOptions {@link LocalActivityOptions} to be used as a default
   */
  public static void setDefaultLocalActivityOptions(
      LocalActivityOptions defaultLocalActivityOptions) {
    WorkflowInternal.setDefaultLocalActivityOptions(defaultLocalActivityOptions);
  }

  /**
   * Adds local activity options per activity type that will be used for a local activity stub that
   * has no {@link LocalActivityOptions} specified.<br>
   * This method refines an original set of {@code Map<String, LocalActivityOptions>} provided by
   * {@link WorkflowImplementationOptions#getLocalActivityOptions()}<br>
   * These more specific options take precedence over more generic setting {@link
   * #setDefaultLocalActivityOptions}
   *
   * <p>If an activity type already has a {@link LocalActivityOptions} set by an earlier call to
   * this method or from {@link WorkflowImplementationOptions#getDefaultLocalActivityOptions}, new
   * {@link LocalActivityOptions} from {@code activityTypeToOptions} will be merged into the old
   * ones using {@link LocalActivityOptions.Builder#mergeActivityOptions(LocalActivityOptions)}
   *
   * @param activityTypeToOptions a map of activity types to {@link LocalActivityOptions}
   */
  public static void applyLocalActivityOptions(
      Map<String, LocalActivityOptions> activityTypeToOptions) {
    WorkflowInternal.applyLocalActivityOptions(activityTypeToOptions);
  }

  /**
   * Checks if all update and signal handlers have finished executing.
   *
   * <p>Consider waiting on this condition before workflow return or continue-as-new, to prevent
   * interruption of in-progress handlers by workflow return:
   *
   * <pre><code>
   *    Workflow.await(() -&gt; Workflow.isEveryHandlerFinished());
   *  </pre></code> will eventually have search attributes as:
   *
   * @return true if all handlers are finished, false otherwise.
   */
  public static boolean isEveryHandlerFinished() {
    return WorkflowInternal.isEveryHandlerFinished();
  }

  /**
   * Creates a Nexus service stub that can be used to start Nexus operations on the given service
   * interface.
   *
   * @param service interface that given service implements.
   */
  public static <T> T newNexusServiceStub(Class<T> service) {
    return WorkflowInternal.newNexusServiceStub(service, null);
  }

  /**
   * Creates a Nexus service stub that can be used to start Nexus operations on the given service
   * interface.
   *
   * @param service interface that given service implements.
   * @param options options passed to the Nexus service.
   */
  public static <T> T newNexusServiceStub(Class<T> service, NexusServiceOptions options) {
    return WorkflowInternal.newNexusServiceStub(service, options);
  }

  /**
   * Creates untyped nexus service stub that can be used to execute Nexus operations.
   *
   * @param service name of the service the operation is part of.
   * @param options options passed to the Nexus service.
   */
  public static NexusServiceStub newUntypedNexusServiceStub(
      String service, NexusServiceOptions options) {
    return WorkflowInternal.newUntypedNexusServiceStub(service, options);
  }

  /**
   * Start a nexus operation.
   *
   * @param operation The only supported value is method reference to a proxy created through {@link
   *     #newNexusServiceStub(Class)}.
   * @param arg operation argument
   * @return OperationHandle a handle to the operation.
   */
  public static <T, R> NexusOperationHandle<R> startNexusOperation(
      Functions.Func1<T, R> operation, T arg) {
    return WorkflowInternal.startNexusOperation(operation, arg);
  }

  /**
   * Start a Nexus operation.
   *
   * @param operation The only supported value is method reference to a proxy created through {@link
   *     #newNexusServiceStub(Class)}.
   * @return OperationHandle a handle to the operation.
   */
  public static <R> NexusOperationHandle<R> startNexusOperation(Functions.Func<R> operation) {
    return WorkflowInternal.startNexusOperation(operation);
  }

  /**
   * Sets the current workflows details.
   *
   * @param details details to set
   */
  public static void setCurrentDetails(String details) {
    WorkflowInternal.setCurrentDetails(details);
  }

  /**
   * Get the current workflows details.
   *
   * @return details of the current workflow
   */
  @Nullable
  public static String getCurrentDetails() {
    return WorkflowInternal.getCurrentDetails();
  }

  /**
   * Get the currently running workflow instance.
   *
   * <p>Note: The instance is only available after it has been initialized. This function will
   * return null if called before the workflow has been initialized. For example, this could happen
   * if the function is called from a {@link WorkflowInit} constructor or {@link
   * io.temporal.common.interceptors.WorkflowInboundCallsInterceptor#init(WorkflowOutboundCallsInterceptor)}.
   */
  @Experimental
  @Nullable
  public static Object getInstance() {
    return WorkflowInternal.getInstance();
  }

  /** Prohibit instantiation. */
  private Workflow() {}
}
