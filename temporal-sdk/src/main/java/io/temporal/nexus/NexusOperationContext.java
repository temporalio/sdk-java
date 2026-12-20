package io.temporal.nexus;

import com.uber.m3.tally.Scope;
import io.temporal.client.WorkflowClient;
import io.temporal.common.CancellationToken;
import io.temporal.common.Experimental;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import java.util.concurrent.CancellationException;

/**
 * Context object passed to a Nexus operation implementation. Use {@link
 * Nexus#getOperationContext()} from a Nexus Operation implementation to access.
 */
public interface NexusOperationContext {

  /** Get Temporal information about the Nexus Operation. */
  NexusOperationInfo getInfo();

  /**
   * Returns a read-only token for observing cancellation of the current handler invocation. This is
   * separate from a request to cancel the Nexus Operation itself.
   *
   * <p>When cancellation is requested, {@link CancellationToken#throwIfCancellationRequested()}
   * throws a {@link CancellationException} whose message contains the invocation cancellation
   * reason.
   *
   * <p>Cancellation callbacks may run on the Nexus timeout thread and must return promptly.
   */
  @Experimental
  CancellationToken<CancellationException> getCancellationToken();

  /**
   * Get scope for reporting business metrics in a nexus handler. This scope is tagged with the
   * service and operation.
   *
   * <p>The original metrics scope is set through {@link
   * WorkflowServiceStubsOptions.Builder#setMetricsScope(Scope)} when a worker starts up.
   */
  Scope getMetricsScope();

  /**
   * Get a {@link WorkflowClient} that can be used to start interact with the Temporal service from
   * a Nexus handler.
   */
  WorkflowClient getWorkflowClient();
}
