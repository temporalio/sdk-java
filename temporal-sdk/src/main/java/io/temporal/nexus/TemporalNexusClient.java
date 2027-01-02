package io.temporal.nexus;

import io.nexusrpc.OperationException;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.client.StartActivityOptions;
import io.temporal.client.UpdateOptions;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.common.Experimental;
import io.temporal.workflow.Functions;
import java.lang.reflect.Type;

/**
 * Nexus-aware client wrapping {@link WorkflowClient}. Provides methods for interacting with
 * Temporal from within a Nexus operation handler.
 *
 * <p>Passed to {@link TemporalOperation}-annotated methods (and {@link
 * TemporalOperationHandler.StartHandler} implementations) alongside the operation input. Access
 * information about the current invocation through {@link NexusOperationContext#getInfo()
 * Nexus.getOperationContext().getInfo()}.
 *
 * <p>Example usage to start a workflow from an operation:
 *
 * <pre>{@code
 * @TemporalOperation
 * public TemporalOperationResult<TransferResult> startTransfer(
 *     TemporalNexusClient client, TransferInput input) {
 *   return client.startWorkflow(
 *       TransferWorkflow.class,
 *       TransferWorkflow::transfer,
 *       input,
 *       WorkflowOptions.newBuilder()
 *           .setWorkflowId("transfer-" + input.getTransferId())
 *           .build());
 * }
 * }</pre>
 *
 * <p>For synchronous {@link TemporalOperation} methods, use {@link #getWorkflowClient()} directly
 * and return the output value, or use {@code void} when there is no output. Explicit {@link
 * TemporalOperationResult#sync} results are also supported. For example, to send a signal:
 *
 * <pre>{@code
 * @TemporalOperation
 * public void cancelOrder(TemporalNexusClient client, CancelOrderInput input) {
 *   client.getWorkflowClient()
 *       .newUntypedWorkflowStub("order-" + input.getOrderId())
 *       .signal("requestCancellation", input);
 * }
 * }</pre>
 *
 * <p>Signals sent from the handler reuse the operation's request ID, so a retried Nexus task does
 * not deliver them twice. As a result, each invocation may send only one signal or {@code
 * signalWithStart}.
 */
@Experimental
public interface TemporalNexusClient {

  /** Returns the underlying {@link WorkflowClient} for advanced use cases. */
  WorkflowClient getWorkflowClient();

  /**
   * Starts a zero-argument workflow that returns a value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(MyWorkflow.class, MyWorkflow::run, options)
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod unbound method reference to the workflow method
   * @param options workflow start options (must include workflowId)
   * @param <T> the workflow interface type
   * @param <R> the workflow return type
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <T, R> TemporalOperationResult<R> startWorkflow(
      Class<T> workflowClass, Functions.Func1<T, R> workflowMethod, WorkflowOptions options);

  /**
   * Starts a one-argument workflow that returns a value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(MyWorkflow.class, MyWorkflow::processOrder, input, options)
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod unbound method reference to the workflow method
   * @param arg1 first workflow argument
   * @param options workflow start options (must include workflowId)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first workflow argument
   * @param <R> the workflow return type
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <T, A1, R> TemporalOperationResult<R> startWorkflow(
      Class<T> workflowClass,
      Functions.Func2<T, A1, R> workflowMethod,
      A1 arg1,
      WorkflowOptions options);

  /**
   * Starts a two-argument workflow that returns a value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(MyWorkflow.class, MyWorkflow::run, arg1, arg2, options)
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod unbound method reference to the workflow method
   * @param arg1 first workflow argument
   * @param arg2 second workflow argument
   * @param options workflow start options (must include workflowId)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first workflow argument
   * @param <A2> the type of the second workflow argument
   * @param <R> the workflow return type
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <T, A1, A2, R> TemporalOperationResult<R> startWorkflow(
      Class<T> workflowClass,
      Functions.Func3<T, A1, A2, R> workflowMethod,
      A1 arg1,
      A2 arg2,
      WorkflowOptions options);

  /**
   * Starts a three-argument workflow that returns a value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(MyWorkflow.class, MyWorkflow::run, arg1, arg2, arg3, options)
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod unbound method reference to the workflow method
   * @param arg1 first workflow argument
   * @param arg2 second workflow argument
   * @param arg3 third workflow argument
   * @param options workflow start options (must include workflowId)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first workflow argument
   * @param <A2> the type of the second workflow argument
   * @param <A3> the type of the third workflow argument
   * @param <R> the workflow return type
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <T, A1, A2, A3, R> TemporalOperationResult<R> startWorkflow(
      Class<T> workflowClass,
      Functions.Func4<T, A1, A2, A3, R> workflowMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      WorkflowOptions options);

  /**
   * Starts a four-argument workflow that returns a value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(MyWorkflow.class, MyWorkflow::run, arg1, arg2, arg3, arg4, options)
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod unbound method reference to the workflow method
   * @param arg1 first workflow argument
   * @param arg2 second workflow argument
   * @param arg3 third workflow argument
   * @param arg4 fourth workflow argument
   * @param options workflow start options (must include workflowId)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first workflow argument
   * @param <A2> the type of the second workflow argument
   * @param <A3> the type of the third workflow argument
   * @param <A4> the type of the fourth workflow argument
   * @param <R> the workflow return type
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <T, A1, A2, A3, A4, R> TemporalOperationResult<R> startWorkflow(
      Class<T> workflowClass,
      Functions.Func5<T, A1, A2, A3, A4, R> workflowMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      WorkflowOptions options);

  /**
   * Starts a five-argument workflow that returns a value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(MyWorkflow.class, MyWorkflow::run, arg1, arg2, arg3, arg4, arg5, options)
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod unbound method reference to the workflow method
   * @param arg1 first workflow argument
   * @param arg2 second workflow argument
   * @param arg3 third workflow argument
   * @param arg4 fourth workflow argument
   * @param arg5 fifth workflow argument
   * @param options workflow start options (must include workflowId)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first workflow argument
   * @param <A2> the type of the second workflow argument
   * @param <A3> the type of the third workflow argument
   * @param <A4> the type of the fourth workflow argument
   * @param <A5> the type of the fifth workflow argument
   * @param <R> the workflow return type
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <T, A1, A2, A3, A4, A5, R> TemporalOperationResult<R> startWorkflow(
      Class<T> workflowClass,
      Functions.Func6<T, A1, A2, A3, A4, A5, R> workflowMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      WorkflowOptions options);

  /**
   * Starts a six-argument workflow that returns a value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(MyWorkflow.class, MyWorkflow::run, arg1, arg2, arg3, arg4, arg5, arg6, options)
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod unbound method reference to the workflow method
   * @param arg1 first workflow argument
   * @param arg2 second workflow argument
   * @param arg3 third workflow argument
   * @param arg4 fourth workflow argument
   * @param arg5 fifth workflow argument
   * @param arg6 sixth workflow argument
   * @param options workflow start options (must include workflowId)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first workflow argument
   * @param <A2> the type of the second workflow argument
   * @param <A3> the type of the third workflow argument
   * @param <A4> the type of the fourth workflow argument
   * @param <A5> the type of the fifth workflow argument
   * @param <A6> the type of the sixth workflow argument
   * @param <R> the workflow return type
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <T, A1, A2, A3, A4, A5, A6, R> TemporalOperationResult<R> startWorkflow(
      Class<T> workflowClass,
      Functions.Func7<T, A1, A2, A3, A4, A5, A6, R> workflowMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      A6 arg6,
      WorkflowOptions options);

  /**
   * Starts a zero-argument workflow with no return value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(MyWorkflow.class, MyWorkflow::execute, options)
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod unbound method reference to the workflow method
   * @param options workflow start options (must include workflowId)
   * @param <T> the workflow interface type
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <T> TemporalOperationResult<Void> startWorkflow(
      Class<T> workflowClass, Functions.Proc1<T> workflowMethod, WorkflowOptions options);

  /**
   * Starts a one-argument workflow with no return value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(MyWorkflow.class, MyWorkflow::execute, input, options)
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod unbound method reference to the workflow method
   * @param arg1 first workflow argument
   * @param options workflow start options (must include workflowId)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first workflow argument
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <T, A1> TemporalOperationResult<Void> startWorkflow(
      Class<T> workflowClass,
      Functions.Proc2<T, A1> workflowMethod,
      A1 arg1,
      WorkflowOptions options);

  /**
   * Starts a two-argument workflow with no return value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(MyWorkflow.class, MyWorkflow::execute, arg1, arg2, options)
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod unbound method reference to the workflow method
   * @param arg1 first workflow argument
   * @param arg2 second workflow argument
   * @param options workflow start options (must include workflowId)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first workflow argument
   * @param <A2> the type of the second workflow argument
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <T, A1, A2> TemporalOperationResult<Void> startWorkflow(
      Class<T> workflowClass,
      Functions.Proc3<T, A1, A2> workflowMethod,
      A1 arg1,
      A2 arg2,
      WorkflowOptions options);

  /**
   * Starts a three-argument workflow with no return value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(MyWorkflow.class, MyWorkflow::execute, arg1, arg2, arg3, options)
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod unbound method reference to the workflow method
   * @param arg1 first workflow argument
   * @param arg2 second workflow argument
   * @param arg3 third workflow argument
   * @param options workflow start options (must include workflowId)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first workflow argument
   * @param <A2> the type of the second workflow argument
   * @param <A3> the type of the third workflow argument
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <T, A1, A2, A3> TemporalOperationResult<Void> startWorkflow(
      Class<T> workflowClass,
      Functions.Proc4<T, A1, A2, A3> workflowMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      WorkflowOptions options);

  /**
   * Starts a four-argument workflow with no return value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(MyWorkflow.class, MyWorkflow::execute, arg1, arg2, arg3, arg4, options)
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod unbound method reference to the workflow method
   * @param arg1 first workflow argument
   * @param arg2 second workflow argument
   * @param arg3 third workflow argument
   * @param arg4 fourth workflow argument
   * @param options workflow start options (must include workflowId)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first workflow argument
   * @param <A2> the type of the second workflow argument
   * @param <A3> the type of the third workflow argument
   * @param <A4> the type of the fourth workflow argument
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <T, A1, A2, A3, A4> TemporalOperationResult<Void> startWorkflow(
      Class<T> workflowClass,
      Functions.Proc5<T, A1, A2, A3, A4> workflowMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      WorkflowOptions options);

  /**
   * Starts a five-argument workflow with no return value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(MyWorkflow.class, MyWorkflow::execute, arg1, arg2, arg3, arg4, arg5, options)
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod unbound method reference to the workflow method
   * @param arg1 first workflow argument
   * @param arg2 second workflow argument
   * @param arg3 third workflow argument
   * @param arg4 fourth workflow argument
   * @param arg5 fifth workflow argument
   * @param options workflow start options (must include workflowId)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first workflow argument
   * @param <A2> the type of the second workflow argument
   * @param <A3> the type of the third workflow argument
   * @param <A4> the type of the fourth workflow argument
   * @param <A5> the type of the fifth workflow argument
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <T, A1, A2, A3, A4, A5> TemporalOperationResult<Void> startWorkflow(
      Class<T> workflowClass,
      Functions.Proc6<T, A1, A2, A3, A4, A5> workflowMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      WorkflowOptions options);

  /**
   * Starts a six-argument workflow with no return value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(MyWorkflow.class, MyWorkflow::execute, arg1, arg2, arg3, arg4, arg5, arg6, options)
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod unbound method reference to the workflow method
   * @param arg1 first workflow argument
   * @param arg2 second workflow argument
   * @param arg3 third workflow argument
   * @param arg4 fourth workflow argument
   * @param arg5 fifth workflow argument
   * @param arg6 sixth workflow argument
   * @param options workflow start options (must include workflowId)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first workflow argument
   * @param <A2> the type of the second workflow argument
   * @param <A3> the type of the third workflow argument
   * @param <A4> the type of the fourth workflow argument
   * @param <A5> the type of the fifth workflow argument
   * @param <A6> the type of the sixth workflow argument
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <T, A1, A2, A3, A4, A5, A6> TemporalOperationResult<Void> startWorkflow(
      Class<T> workflowClass,
      Functions.Proc7<T, A1, A2, A3, A4, A5, A6> workflowMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      A6 arg6,
      WorkflowOptions options);

  /**
   * Starts a workflow using an untyped workflow type name.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow("MyWorkflow", String.class, options, input)
   * }</pre>
   *
   * @param workflowType the workflow type name string
   * @param resultClass the expected result class
   * @param options workflow start options (must include workflowId)
   * @param args workflow arguments
   * @param <R> the workflow return type
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <R> TemporalOperationResult<R> startWorkflow(
      String workflowType, Class<R> resultClass, WorkflowOptions options, Object... args);

  /**
   * Starts a workflow using an untyped workflow type name, with both a result class and a generic
   * {@link Type}. Use this overload when the workflow returns a generic type (e.g. {@code
   * List<String>}) so the result can be deserialized correctly.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflow(
   *     "MyWorkflow",
   *     List.class,
   *     new TypeToken<List<String>>() {}.getType(),
   *     options,
   *     input)
   * }</pre>
   *
   * @param workflowType the workflow type name string
   * @param resultClass the expected result class
   * @param resultType the expected result {@link Type} (carries generic parameters)
   * @param options workflow start options (must include workflowId)
   * @param args workflow arguments
   * @param <R> the workflow return type
   * @return an async {@link TemporalOperationResult} with the workflow-run operation token
   */
  <R> TemporalOperationResult<R> startWorkflow(
      String workflowType,
      Class<R> resultClass,
      Type resultType,
      WorkflowOptions options,
      Object... args);

  /**
   * Starts a workflow update on an existing workflow as a Nexus operation. The result is delivered
   * asynchronously via the Nexus completion callback, unless the update RPC comes back already
   * completed (e.g. a retried request, or a request that failed validation), in which case the
   * result (or failure) is returned synchronously.
   *
   * <p>{@code updateMethod} must be an unbound method reference to a method on {@code
   * workflowClass} (as opposed to {@link #startWorkflow}, which creates a new workflow, this
   * targets the existing workflow identified by {@code workflowId}).
   *
   * <p>{@code options}' {@code waitForStage} has to be set to {@code WaitForStage = ACCEPTED} as
   * Nexus Operations only support async Update requests. If not, the operation will be marked as
   * failed. If {@code options} does not set an update ID, it defaults to the Nexus request ID which
   * is consistent with other SDKs usage.
   *
   * <p>A Nexus callback URL is required for this operation; if the caller did not provide one, this
   * method throws a {@code BAD_REQUEST} {@code HandlerException}.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflowUpdate(
   *     MyWorkflow.class, input.getWorkflowId(),
   *     MyWorkflow::myUpdate, input.getArg(),
   *     UpdateOptions.newBuilder(String.class)
   *         .setUpdateName("myUpdate")
   *         .setWaitForStage(WorkflowUpdateStage.ACCEPTED)
   *         .build())
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowId the ID of the existing workflow to update
   * @param updateMethod unbound method reference to the update method
   * @param options update options (must include the update result class)
   * @param <T> the workflow interface type
   * @param <R> the update return type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, R> TemporalOperationResult<R> startWorkflowUpdate(
      Class<T> workflowClass,
      String workflowId,
      Functions.Func1<T, R> updateMethod,
      UpdateOptions<R> options)
      throws OperationException;

  /**
   * Starts a one-argument workflow update on an existing workflow as a Nexus operation. See {@link
   * #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for the full behavior
   * contract.
   *
   * @param workflowClass the workflow interface class
   * @param workflowId the ID of the existing workflow to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param options update options (must include the update result class)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <R> the update return type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, R> TemporalOperationResult<R> startWorkflowUpdate(
      Class<T> workflowClass,
      String workflowId,
      Functions.Func2<T, A1, R> updateMethod,
      A1 arg1,
      UpdateOptions<R> options)
      throws OperationException;

  /**
   * Starts a two-argument workflow update on an existing workflow as a Nexus operation. See {@link
   * #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for the full behavior
   * contract.
   *
   * @param workflowClass the workflow interface class
   * @param workflowId the ID of the existing workflow to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param options update options (must include the update result class)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <R> the update return type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, R> TemporalOperationResult<R> startWorkflowUpdate(
      Class<T> workflowClass,
      String workflowId,
      Functions.Func3<T, A1, A2, R> updateMethod,
      A1 arg1,
      A2 arg2,
      UpdateOptions<R> options)
      throws OperationException;

  /**
   * Starts a three-argument workflow update on an existing workflow as a Nexus operation. See
   * {@link #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for the full
   * behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param workflowId the ID of the existing workflow to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param options update options (must include the update result class)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @param <R> the update return type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3, R> TemporalOperationResult<R> startWorkflowUpdate(
      Class<T> workflowClass,
      String workflowId,
      Functions.Func4<T, A1, A2, A3, R> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      UpdateOptions<R> options)
      throws OperationException;

  /**
   * Starts a four-argument workflow update on an existing workflow as a Nexus operation. See {@link
   * #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for the full behavior
   * contract.
   *
   * @param workflowClass the workflow interface class
   * @param workflowId the ID of the existing workflow to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param arg4 fourth update argument
   * @param options update options (must include the update result class)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @param <A4> the type of the fourth update argument
   * @param <R> the update return type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3, A4, R> TemporalOperationResult<R> startWorkflowUpdate(
      Class<T> workflowClass,
      String workflowId,
      Functions.Func5<T, A1, A2, A3, A4, R> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      UpdateOptions<R> options)
      throws OperationException;

  /**
   * Starts a five-argument workflow update on an existing workflow as a Nexus operation. See {@link
   * #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for the full behavior
   * contract.
   *
   * @param workflowClass the workflow interface class
   * @param workflowId the ID of the existing workflow to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param arg4 fourth update argument
   * @param arg5 fifth update argument
   * @param options update options (must include the update result class)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @param <A4> the type of the fourth update argument
   * @param <A5> the type of the fifth update argument
   * @param <R> the update return type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3, A4, A5, R> TemporalOperationResult<R> startWorkflowUpdate(
      Class<T> workflowClass,
      String workflowId,
      Functions.Func6<T, A1, A2, A3, A4, A5, R> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      UpdateOptions<R> options)
      throws OperationException;

  /**
   * Starts a six-argument workflow update on an existing workflow as a Nexus operation. See {@link
   * #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for the full behavior
   * contract.
   *
   * @param workflowClass the workflow interface class
   * @param workflowId the ID of the existing workflow to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param arg4 fourth update argument
   * @param arg5 fifth update argument
   * @param arg6 sixth update argument
   * @param options update options (must include the update result class)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @param <A4> the type of the fourth update argument
   * @param <A5> the type of the fifth update argument
   * @param <A6> the type of the sixth update argument
   * @param <R> the update return type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3, A4, A5, A6, R> TemporalOperationResult<R> startWorkflowUpdate(
      Class<T> workflowClass,
      String workflowId,
      Functions.Func7<T, A1, A2, A3, A4, A5, A6, R> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      A6 arg6,
      UpdateOptions<R> options)
      throws OperationException;

  /**
   * Starts a zero-argument workflow update with no return value on an existing workflow as a Nexus
   * operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for
   * the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param workflowId the ID of the existing workflow to update
   * @param updateMethod unbound method reference to the update method
   * @param options update options
   * @param <T> the workflow interface type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T> TemporalOperationResult<Void> startWorkflowUpdate(
      Class<T> workflowClass,
      String workflowId,
      Functions.Proc1<T> updateMethod,
      UpdateOptions<Void> options)
      throws OperationException;

  /**
   * Starts a one-argument workflow update with no return value on an existing workflow as a Nexus
   * operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for
   * the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param workflowId the ID of the existing workflow to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param options update options
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1> TemporalOperationResult<Void> startWorkflowUpdate(
      Class<T> workflowClass,
      String workflowId,
      Functions.Proc2<T, A1> updateMethod,
      A1 arg1,
      UpdateOptions<Void> options)
      throws OperationException;

  /**
   * Starts a two-argument workflow update with no return value on an existing workflow as a Nexus
   * operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for
   * the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param workflowId the ID of the existing workflow to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param options update options
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2> TemporalOperationResult<Void> startWorkflowUpdate(
      Class<T> workflowClass,
      String workflowId,
      Functions.Proc3<T, A1, A2> updateMethod,
      A1 arg1,
      A2 arg2,
      UpdateOptions<Void> options)
      throws OperationException;

  /**
   * Starts a three-argument workflow update with no return value on an existing workflow as a Nexus
   * operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for
   * the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param workflowId the ID of the existing workflow to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param options update options
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3> TemporalOperationResult<Void> startWorkflowUpdate(
      Class<T> workflowClass,
      String workflowId,
      Functions.Proc4<T, A1, A2, A3> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      UpdateOptions<Void> options)
      throws OperationException;

  /**
   * Starts a four-argument workflow update with no return value on an existing workflow as a Nexus
   * operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for
   * the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param workflowId the ID of the existing workflow to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param arg4 fourth update argument
   * @param options update options
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @param <A4> the type of the fourth update argument
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3, A4> TemporalOperationResult<Void> startWorkflowUpdate(
      Class<T> workflowClass,
      String workflowId,
      Functions.Proc5<T, A1, A2, A3, A4> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      UpdateOptions<Void> options)
      throws OperationException;

  /**
   * Starts a five-argument workflow update with no return value on an existing workflow as a Nexus
   * operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for
   * the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param workflowId the ID of the existing workflow to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param arg4 fourth update argument
   * @param arg5 fifth update argument
   * @param options update options
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @param <A4> the type of the fourth update argument
   * @param <A5> the type of the fifth update argument
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3, A4, A5> TemporalOperationResult<Void> startWorkflowUpdate(
      Class<T> workflowClass,
      String workflowId,
      Functions.Proc6<T, A1, A2, A3, A4, A5> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      UpdateOptions<Void> options)
      throws OperationException;

  /**
   * Starts a six-argument workflow update with no return value on an existing workflow as a Nexus
   * operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for
   * the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param workflowId the ID of the existing workflow to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param arg4 fourth update argument
   * @param arg5 fifth update argument
   * @param arg6 sixth update argument
   * @param options update options
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @param <A4> the type of the fourth update argument
   * @param <A5> the type of the fifth update argument
   * @param <A6> the type of the sixth update argument
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3, A4, A5, A6> TemporalOperationResult<Void> startWorkflowUpdate(
      Class<T> workflowClass,
      String workflowId,
      Functions.Proc7<T, A1, A2, A3, A4, A5, A6> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      A6 arg6,
      UpdateOptions<Void> options)
      throws OperationException;

  // ---------- Update Workflow overloads for WorkflowExecution. Experimental, may be removed in the
  // future. ----------

  /**
   * Starts a workflow update on the provided workflow execution as a Nexus operation. See {@link
   * #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for the full behavior
   * contract.
   *
   * @param workflowClass the workflow interface class
   * @param execution the workflow execution to update
   * @param updateMethod unbound method reference to the update method
   * @param options update options (must include the update result class)
   * @param <T> the workflow interface type
   * @param <R> the update return type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, R> TemporalOperationResult<R> startWorkflowUpdate(
      Class<T> workflowClass,
      WorkflowExecution execution,
      Functions.Func1<T, R> updateMethod,
      UpdateOptions<R> options)
      throws OperationException;

  /**
   * Starts a one-argument workflow update on the provided workflow execution as a Nexus operation.
   * See {@link #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for the full
   * behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param execution the workflow execution to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param options update options (must include the update result class)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <R> the update return type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, R> TemporalOperationResult<R> startWorkflowUpdate(
      Class<T> workflowClass,
      WorkflowExecution execution,
      Functions.Func2<T, A1, R> updateMethod,
      A1 arg1,
      UpdateOptions<R> options)
      throws OperationException;

  /**
   * Starts a two-argument workflow update on the provided workflow execution as a Nexus operation.
   * See {@link #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for the full
   * behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param execution the workflow execution to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param options update options (must include the update result class)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <R> the update return type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, R> TemporalOperationResult<R> startWorkflowUpdate(
      Class<T> workflowClass,
      WorkflowExecution execution,
      Functions.Func3<T, A1, A2, R> updateMethod,
      A1 arg1,
      A2 arg2,
      UpdateOptions<R> options)
      throws OperationException;

  /**
   * Starts a three-argument workflow update on the provided workflow execution as a Nexus
   * operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for
   * the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param execution the workflow execution to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param options update options (must include the update result class)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @param <R> the update return type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3, R> TemporalOperationResult<R> startWorkflowUpdate(
      Class<T> workflowClass,
      WorkflowExecution execution,
      Functions.Func4<T, A1, A2, A3, R> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      UpdateOptions<R> options)
      throws OperationException;

  /**
   * Starts a four-argument workflow update on the provided workflow execution as a Nexus operation.
   * See {@link #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for the full
   * behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param execution the workflow execution to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param arg4 fourth update argument
   * @param options update options (must include the update result class)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @param <A4> the type of the fourth update argument
   * @param <R> the update return type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3, A4, R> TemporalOperationResult<R> startWorkflowUpdate(
      Class<T> workflowClass,
      WorkflowExecution execution,
      Functions.Func5<T, A1, A2, A3, A4, R> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      UpdateOptions<R> options)
      throws OperationException;

  /**
   * Starts a five-argument workflow update on the provided workflow execution. See {@link
   * #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for the full behavior
   * contract.
   *
   * @param workflowClass the workflow interface class
   * @param execution the workflow execution to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param arg4 fourth update argument
   * @param arg5 fifth update argument
   * @param options update options (must include the update result class)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @param <A4> the type of the fourth update argument
   * @param <A5> the type of the fifth update argument
   * @param <R> the update return type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3, A4, A5, R> TemporalOperationResult<R> startWorkflowUpdate(
      Class<T> workflowClass,
      WorkflowExecution execution,
      Functions.Func6<T, A1, A2, A3, A4, A5, R> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      UpdateOptions<R> options)
      throws OperationException;

  /**
   * Starts a six-argument workflow update on the provided workflow execution. See {@link
   * #startWorkflowUpdate(Class, String, Functions.Func1, UpdateOptions)} for the full behavior
   * contract.
   *
   * @param workflowClass the workflow interface class
   * @param execution the workflow execution to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param arg4 fourth update argument
   * @param arg5 fifth update argument
   * @param arg6 sixth update argument
   * @param options update options (must include the update result class)
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @param <A4> the type of the fourth update argument
   * @param <A5> the type of the fifth update argument
   * @param <A6> the type of the sixth update argument
   * @param <R> the update return type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3, A4, A5, A6, R> TemporalOperationResult<R> startWorkflowUpdate(
      Class<T> workflowClass,
      WorkflowExecution execution,
      Functions.Func7<T, A1, A2, A3, A4, A5, A6, R> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      A6 arg6,
      UpdateOptions<R> options)
      throws OperationException;

  /**
   * Starts a zero-argument workflow update with no return value on the provided workflow execution
   * as a Nexus operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1,
   * UpdateOptions)} for the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param execution the workflow execution to update
   * @param updateMethod unbound method reference to the update method
   * @param options update options
   * @param <T> the workflow interface type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T> TemporalOperationResult<Void> startWorkflowUpdate(
      Class<T> workflowClass,
      WorkflowExecution execution,
      Functions.Proc1<T> updateMethod,
      UpdateOptions<Void> options)
      throws OperationException;

  /**
   * Starts a one-argument workflow update with no return value on the provided workflow execution
   * as a Nexus operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1,
   * UpdateOptions)} for the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param execution the workflow execution to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param options update options
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1> TemporalOperationResult<Void> startWorkflowUpdate(
      Class<T> workflowClass,
      WorkflowExecution execution,
      Functions.Proc2<T, A1> updateMethod,
      A1 arg1,
      UpdateOptions<Void> options)
      throws OperationException;

  /**
   * Starts a two-argument workflow update with no return value on the provided workflow execution
   * as a Nexus operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1,
   * UpdateOptions)} for the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param execution the workflow execution to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param options update options
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2> TemporalOperationResult<Void> startWorkflowUpdate(
      Class<T> workflowClass,
      WorkflowExecution execution,
      Functions.Proc3<T, A1, A2> updateMethod,
      A1 arg1,
      A2 arg2,
      UpdateOptions<Void> options)
      throws OperationException;

  /**
   * Starts a three-argument workflow update with no return value on the provided workflow execution
   * as a Nexus operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1,
   * UpdateOptions)} for the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param execution the workflow execution to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param options update options
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3> TemporalOperationResult<Void> startWorkflowUpdate(
      Class<T> workflowClass,
      WorkflowExecution execution,
      Functions.Proc4<T, A1, A2, A3> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      UpdateOptions<Void> options)
      throws OperationException;

  /**
   * Starts a four-argument workflow update with no return value on the provided workflow execution
   * as a Nexus operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1,
   * UpdateOptions)} for the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param execution the workflow execution to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param arg4 fourth update argument
   * @param options update options
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @param <A4> the type of the fourth update argument
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3, A4> TemporalOperationResult<Void> startWorkflowUpdate(
      Class<T> workflowClass,
      WorkflowExecution execution,
      Functions.Proc5<T, A1, A2, A3, A4> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      UpdateOptions<Void> options)
      throws OperationException;

  /**
   * Starts a five-argument workflow update with no return value on the provided workflow execution
   * as a Nexus operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1,
   * UpdateOptions)} for the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param execution the workflow execution to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param arg4 fourth update argument
   * @param arg5 fifth update argument
   * @param options update options
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @param <A4> the type of the fourth update argument
   * @param <A5> the type of the fifth update argument
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3, A4, A5> TemporalOperationResult<Void> startWorkflowUpdate(
      Class<T> workflowClass,
      WorkflowExecution execution,
      Functions.Proc6<T, A1, A2, A3, A4, A5> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      UpdateOptions<Void> options)
      throws OperationException;

  /**
   * Starts a six-argument workflow update with no return value on the provided workflow execution
   * as a Nexus operation. See {@link #startWorkflowUpdate(Class, String, Functions.Func1,
   * UpdateOptions)} for the full behavior contract.
   *
   * @param workflowClass the workflow interface class
   * @param execution the workflow execution to update
   * @param updateMethod unbound method reference to the update method
   * @param arg1 first update argument
   * @param arg2 second update argument
   * @param arg3 third update argument
   * @param arg4 fourth update argument
   * @param arg5 fifth update argument
   * @param arg6 sixth update argument
   * @param options update options
   * @param <T> the workflow interface type
   * @param <A1> the type of the first update argument
   * @param <A2> the type of the second update argument
   * @param <A3> the type of the third update argument
   * @param <A4> the type of the fourth update argument
   * @param <A5> the type of the fifth update argument
   * @param <A6> the type of the sixth update argument
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, A1, A2, A3, A4, A5, A6> TemporalOperationResult<Void> startWorkflowUpdate(
      Class<T> workflowClass,
      WorkflowExecution execution,
      Functions.Proc7<T, A1, A2, A3, A4, A5, A6> updateMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      A6 arg6,
      UpdateOptions<Void> options)
      throws OperationException;

  // ---------- Activity overloads ----------

  /**
   * Starts a zero-argument activity that returns a value.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startActivity(MyActivity.class, MyActivity::run, options)
   * }</pre>
   *
   * @param activityInterface the activity interface class
   * @param activityMethod unbound method reference to the activity method
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param <I> the activity interface type
   * @param <R> the activity return type
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <I, R> TemporalOperationResult<R> startActivity(
      Class<I> activityInterface,
      Functions.Func1<I, R> activityMethod,
      StartActivityOptions options);

  /**
   * Starts a one-argument activity that returns a value.
   *
   * @param activityInterface the activity interface class
   * @param activityMethod unbound method reference to the activity method
   * @param arg1 first activity argument
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param <I> the activity interface type
   * @param <A1> the type of the first activity argument
   * @param <R> the activity return type
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <I, A1, R> TemporalOperationResult<R> startActivity(
      Class<I> activityInterface,
      Functions.Func2<I, A1, R> activityMethod,
      A1 arg1,
      StartActivityOptions options);

  /**
   * Starts a two-argument activity that returns a value.
   *
   * @param activityInterface the activity interface class
   * @param activityMethod unbound method reference to the activity method
   * @param arg1 first activity argument
   * @param arg2 second activity argument
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param <I> the activity interface type
   * @param <A1> the type of the first activity argument
   * @param <A2> the type of the second activity argument
   * @param <R> the activity return type
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <I, A1, A2, R> TemporalOperationResult<R> startActivity(
      Class<I> activityInterface,
      Functions.Func3<I, A1, A2, R> activityMethod,
      A1 arg1,
      A2 arg2,
      StartActivityOptions options);

  /**
   * Starts a three-argument activity that returns a value.
   *
   * @param activityInterface the activity interface class
   * @param activityMethod unbound method reference to the activity method
   * @param arg1 first activity argument
   * @param arg2 second activity argument
   * @param arg3 third activity argument
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param <I> the activity interface type
   * @param <A1> the type of the first activity argument
   * @param <A2> the type of the second activity argument
   * @param <A3> the type of the third activity argument
   * @param <R> the activity return type
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <I, A1, A2, A3, R> TemporalOperationResult<R> startActivity(
      Class<I> activityInterface,
      Functions.Func4<I, A1, A2, A3, R> activityMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      StartActivityOptions options);

  /**
   * Starts a four-argument activity that returns a value.
   *
   * @param activityInterface the activity interface class
   * @param activityMethod unbound method reference to the activity method
   * @param arg1 first activity argument
   * @param arg2 second activity argument
   * @param arg3 third activity argument
   * @param arg4 fourth activity argument
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param <I> the activity interface type
   * @param <A1> the type of the first activity argument
   * @param <A2> the type of the second activity argument
   * @param <A3> the type of the third activity argument
   * @param <A4> the type of the fourth activity argument
   * @param <R> the activity return type
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <I, A1, A2, A3, A4, R> TemporalOperationResult<R> startActivity(
      Class<I> activityInterface,
      Functions.Func5<I, A1, A2, A3, A4, R> activityMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      StartActivityOptions options);

  /**
   * Starts a five-argument activity that returns a value.
   *
   * @param activityInterface the activity interface class
   * @param activityMethod unbound method reference to the activity method
   * @param arg1 first activity argument
   * @param arg2 second activity argument
   * @param arg3 third activity argument
   * @param arg4 fourth activity argument
   * @param arg5 fifth activity argument
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param <I> the activity interface type
   * @param <A1> the type of the first activity argument
   * @param <A2> the type of the second activity argument
   * @param <A3> the type of the third activity argument
   * @param <A4> the type of the fourth activity argument
   * @param <A5> the type of the fifth activity argument
   * @param <R> the activity return type
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <I, A1, A2, A3, A4, A5, R> TemporalOperationResult<R> startActivity(
      Class<I> activityInterface,
      Functions.Func6<I, A1, A2, A3, A4, A5, R> activityMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      StartActivityOptions options);

  /**
   * Starts a six-argument activity that returns a value.
   *
   * @param activityInterface the activity interface class
   * @param activityMethod unbound method reference to the activity method
   * @param arg1 first activity argument
   * @param arg2 second activity argument
   * @param arg3 third activity argument
   * @param arg4 fourth activity argument
   * @param arg5 fifth activity argument
   * @param arg6 sixth activity argument
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param <I> the activity interface type
   * @param <A1> the type of the first activity argument
   * @param <A2> the type of the second activity argument
   * @param <A3> the type of the third activity argument
   * @param <A4> the type of the fourth activity argument
   * @param <A5> the type of the fifth activity argument
   * @param <A6> the type of the sixth activity argument
   * @param <R> the activity return type
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <I, A1, A2, A3, A4, A5, A6, R> TemporalOperationResult<R> startActivity(
      Class<I> activityInterface,
      Functions.Func7<I, A1, A2, A3, A4, A5, A6, R> activityMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      A6 arg6,
      StartActivityOptions options);

  /**
   * Starts a zero-argument activity with no return value.
   *
   * @param activityInterface the activity interface class
   * @param activityMethod unbound method reference to the activity method
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param <I> the activity interface type
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <I> TemporalOperationResult<Void> startActivity(
      Class<I> activityInterface, Functions.Proc1<I> activityMethod, StartActivityOptions options);

  /**
   * Starts a one-argument activity with no return value.
   *
   * @param activityInterface the activity interface class
   * @param activityMethod unbound method reference to the activity method
   * @param arg1 first activity argument
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param <I> the activity interface type
   * @param <A1> the type of the first activity argument
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <I, A1> TemporalOperationResult<Void> startActivity(
      Class<I> activityInterface,
      Functions.Proc2<I, A1> activityMethod,
      A1 arg1,
      StartActivityOptions options);

  /**
   * Starts a two-argument activity with no return value.
   *
   * @param activityInterface the activity interface class
   * @param activityMethod unbound method reference to the activity method
   * @param arg1 first activity argument
   * @param arg2 second activity argument
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param <I> the activity interface type
   * @param <A1> the type of the first activity argument
   * @param <A2> the type of the second activity argument
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <I, A1, A2> TemporalOperationResult<Void> startActivity(
      Class<I> activityInterface,
      Functions.Proc3<I, A1, A2> activityMethod,
      A1 arg1,
      A2 arg2,
      StartActivityOptions options);

  /**
   * Starts a three-argument activity with no return value.
   *
   * @param activityInterface the activity interface class
   * @param activityMethod unbound method reference to the activity method
   * @param arg1 first activity argument
   * @param arg2 second activity argument
   * @param arg3 third activity argument
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param <I> the activity interface type
   * @param <A1> the type of the first activity argument
   * @param <A2> the type of the second activity argument
   * @param <A3> the type of the third activity argument
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <I, A1, A2, A3> TemporalOperationResult<Void> startActivity(
      Class<I> activityInterface,
      Functions.Proc4<I, A1, A2, A3> activityMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      StartActivityOptions options);

  /**
   * Starts a four-argument activity with no return value.
   *
   * @param activityInterface the activity interface class
   * @param activityMethod unbound method reference to the activity method
   * @param arg1 first activity argument
   * @param arg2 second activity argument
   * @param arg3 third activity argument
   * @param arg4 fourth activity argument
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param <I> the activity interface type
   * @param <A1> the type of the first activity argument
   * @param <A2> the type of the second activity argument
   * @param <A3> the type of the third activity argument
   * @param <A4> the type of the fourth activity argument
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <I, A1, A2, A3, A4> TemporalOperationResult<Void> startActivity(
      Class<I> activityInterface,
      Functions.Proc5<I, A1, A2, A3, A4> activityMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      StartActivityOptions options);

  /**
   * Starts a five-argument activity with no return value.
   *
   * @param activityInterface the activity interface class
   * @param activityMethod unbound method reference to the activity method
   * @param arg1 first activity argument
   * @param arg2 second activity argument
   * @param arg3 third activity argument
   * @param arg4 fourth activity argument
   * @param arg5 fifth activity argument
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param <I> the activity interface type
   * @param <A1> the type of the first activity argument
   * @param <A2> the type of the second activity argument
   * @param <A3> the type of the third activity argument
   * @param <A4> the type of the fourth activity argument
   * @param <A5> the type of the fifth activity argument
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <I, A1, A2, A3, A4, A5> TemporalOperationResult<Void> startActivity(
      Class<I> activityInterface,
      Functions.Proc6<I, A1, A2, A3, A4, A5> activityMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      StartActivityOptions options);

  /**
   * Starts a six-argument activity with no return value.
   *
   * @param activityInterface the activity interface class
   * @param activityMethod unbound method reference to the activity method
   * @param arg1 first activity argument
   * @param arg2 second activity argument
   * @param arg3 third activity argument
   * @param arg4 fourth activity argument
   * @param arg5 fifth activity argument
   * @param arg6 sixth activity argument
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param <I> the activity interface type
   * @param <A1> the type of the first activity argument
   * @param <A2> the type of the second activity argument
   * @param <A3> the type of the third activity argument
   * @param <A4> the type of the fourth activity argument
   * @param <A5> the type of the fifth activity argument
   * @param <A6> the type of the sixth activity argument
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <I, A1, A2, A3, A4, A5, A6> TemporalOperationResult<Void> startActivity(
      Class<I> activityInterface,
      Functions.Proc7<I, A1, A2, A3, A4, A5, A6> activityMethod,
      A1 arg1,
      A2 arg2,
      A3 arg3,
      A4 arg4,
      A5 arg5,
      A6 arg6,
      StartActivityOptions options);

  /**
   * Starts an activity using an untyped activity type name.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startActivity("MyActivity", String.class, options, input)
   * }</pre>
   *
   * @param activityType the activity type name string
   * @param resultClass the expected result class
   * @param options activity start options; taskQueue defaults to the current worker task queue
   * @param args activity arguments
   * @param <R> the activity return type
   * @return an async {@link TemporalOperationResult} with the activity-execution operation token
   */
  <R> TemporalOperationResult<R> startActivity(
      String activityType, Class<R> resultClass, StartActivityOptions options, Object... args);

  /**
   * Starts a workflow if needed and runs an update on it as a Nexus operation (update-with-start).
   * The result is delivered asynchronously via the Nexus completion callback, unless the update RPC
   * comes back already completed (e.g. a retried request, or a request that failed validation), in
   * which case the result (or failure) is returned synchronously.
   *
   * <p>{@code workflowMethod} and {@code updateMethod} each call one method of {@code
   * workflowClass}, e.g. {@code wf -> wf.run(arg)}; the call only records which method to invoke
   * and with what arguments. Since {@code updateMethod} does not carry a return type, the update's
   * result is decoded as the result class of {@code updateOptions}; use {@code Void.class} for
   * updates that return nothing.
   *
   * <p>{@code workflowOptions} must set a workflow ID, so that a retried Nexus task targets the
   * same workflow, and a workflow ID conflict policy. If the task queue is not set, it defaults to
   * the task queue of the current worker.
   *
   * <p>{@code updateOptions}' {@code waitForStage} has to be set to {@code ACCEPTED}: a Nexus
   * handler has a short request deadline, so it can't wait for the update to complete. If {@code
   * updateOptions} does not set an update ID, it defaults to the Nexus request ID.
   *
   * <p>A Nexus callback URL is required for this operation; if the caller did not provide one, this
   * method throws a {@code BAD_REQUEST} {@code HandlerException}.
   *
   * <p>Example:
   *
   * <pre>{@code
   * client.startWorkflowUpdateWithStart(
   *     MyWorkflow.class,
   *     MyWorkflow::run,
   *     WorkflowOptions.newBuilder()
   *         .setWorkflowId(input.getWorkflowId())
   *         .setWorkflowIdConflictPolicy(
   *             WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING)
   *         .build(),
   *     wf -> wf.myUpdate(input.getArg()),
   *     UpdateOptions.newBuilder(String.class)
   *         .setUpdateName("myUpdate")
   *         .setWaitForStage(WorkflowUpdateStage.ACCEPTED)
   *         .build())
   * }</pre>
   *
   * @param workflowClass the workflow interface class
   * @param workflowMethod calls the workflow method, e.g. {@code MyWorkflow::run} or {@code wf ->
   *     wf.run(arg)}
   * @param workflowOptions workflow start options (must include a workflow ID and a workflow ID
   *     conflict policy)
   * @param updateMethod calls the update method, e.g. {@code MyWorkflow::myUpdate} or {@code wf ->
   *     wf.myUpdate(arg)}
   * @param updateOptions update options (must include the update name and result class)
   * @param <T> the workflow interface type
   * @param <R> the update result type
   * @return a {@link TemporalOperationResult}; sync if the update already completed, async
   *     (carrying the update-workflow operation token) otherwise
   */
  <T, R> TemporalOperationResult<R> startWorkflowUpdateWithStart(
      Class<T> workflowClass,
      Functions.Proc1<T> workflowMethod,
      WorkflowOptions workflowOptions,
      Functions.Proc1<T> updateMethod,
      UpdateOptions<R> updateOptions)
      throws OperationException;
}
