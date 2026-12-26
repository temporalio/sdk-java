package io.temporal.testing.internal.history;

import io.temporal.common.WorkflowExecutionHistory;

/** A committed, public, zero-argument factory independent of the live test fixture. */
public interface ReplayFactory {
  Session create() throws Exception;

  interface Session extends AutoCloseable {
    void replay(WorkflowExecutionHistory history) throws Exception;

    @Override
    void close() throws Exception;
  }
}
