package io.temporal.testing.internal.history;

import io.temporal.worker.WorkerFactoryOptions;
import io.temporal.worker.WorkflowImplementationOptions;
import io.temporal.workflow.NexusServiceOptions;
import java.util.Collections;

/** Reconstructs the test rule's endpoint configuration from an explicit capture input. */
public final class NexusReplaySessions {
  private NexusReplaySessions() {}

  public static ReplayFactory.Session create(
      String endpoint, String service, Class<?>... implementations) {
    return ReplaySessions.withOptions(
        WorkerFactoryOptions.getDefaultInstance(), options(endpoint, service), implementations);
  }

  static WorkflowImplementationOptions options(String endpoint, String service) {
    if (endpoint == null || endpoint.trim().isEmpty()) {
      throw new IllegalArgumentException("Nexus replay requires an explicit recorded endpoint.");
    }
    NexusServiceOptions options = NexusServiceOptions.newBuilder().setEndpoint(endpoint).build();
    return WorkflowImplementationOptions.newBuilder()
        .setDefaultNexusServiceOptions(options)
        .setNexusServiceOptions(Collections.singletonMap(service, options))
        .build();
  }
}
