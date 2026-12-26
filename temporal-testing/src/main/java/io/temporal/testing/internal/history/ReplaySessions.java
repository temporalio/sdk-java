package io.temporal.testing.internal.history;

import io.temporal.client.WorkflowClient;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import java.util.concurrent.TimeUnit;

/** Convenience for factories using default converter and worker options. */
public final class ReplaySessions {
  private ReplaySessions() {}

  public static ReplayFactory.Session defaults(Class<?>... implementations) {
    WorkflowServiceStubs service =
        WorkflowServiceStubs.newServiceStubs(options(System.getenv("TEMPORAL_SERVICE_ADDRESS")));
    WorkerFactory factory = WorkerFactory.newInstance(WorkflowClient.newInstance(service));
    Worker worker = factory.newWorker("history-corpus-replay");
    worker.registerWorkflowImplementationTypes(implementations);
    return new ReplayFactory.Session() {
      @Override
      public void replay(WorkflowExecutionHistory history) throws Exception {
        worker.replayWorkflowExecution(history);
      }

      @Override
      public void close() {
        factory.shutdownNow();
        factory.awaitTermination(10, TimeUnit.SECONDS);
        service.shutdownNow();
        service.awaitTermination(10, TimeUnit.SECONDS);
      }
    };
  }

  static WorkflowServiceStubsOptions options(String target) {
    if (target == null || target.trim().isEmpty()) {
      throw new IllegalArgumentException(
          "Set TEMPORAL_SERVICE_ADDRESS to a local dev server. Worker cleanup may contact it.");
    }
    WorkflowServiceStubsOptions options =
        WorkflowServiceStubsOptions.newBuilder().setTarget(target).build();
    HistoryCollector.checkServer(true, options);
    return options;
  }
}
