package io.temporal.testing.internal.history;

import io.temporal.common.WorkflowExecutionHistory;

/** A committed, public, zero-argument factory independent of the live test fixture. */
public interface ReplayFactory {
  Session create() throws Exception;

  interface WithOwnedSchedules extends ReplayFactory {}

  interface WithNexusEndpoint extends ReplayFactory {
    Session create(String endpoint) throws Exception;

    @Override
    default Session create() {
      throw new IllegalArgumentException("Nexus replay requires an explicit recorded endpoint.");
    }
  }

  interface Session extends AutoCloseable {
    default String namespace() {
      throw new UnsupportedOperationException(
          "Replay sessions must expose their configured client namespace.");
    }

    void replay(WorkflowExecutionHistory history) throws Exception;

    @Override
    void close() throws Exception;
  }
}
