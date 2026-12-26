package io.temporal.testing.internal.history;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import io.temporal.worker.WorkerFactoryOptions;
import io.temporal.worker.WorkerOptions;
import io.temporal.worker.WorkflowImplementationOptions;
import java.util.concurrent.TimeUnit;

/**
 * Default converters and worker options in the SDK test namespace. The SDK test tracer is omitted
 * only because its audited wrapper forwards inputs/results unchanged and filters replay
 * diagnostics.
 */
public final class ReplaySessions {
  private ReplaySessions() {}

  public static ReplayFactory.Session defaults(Class<?>... implementations) {
    return withFactoryOptions(WorkerFactoryOptions.getDefaultInstance(), implementations);
  }

  public static ReplayFactory.Session withFactoryOptions(
      WorkerFactoryOptions factoryOptions, Class<?>... implementations) {
    return withOptions(
        factoryOptions, WorkflowImplementationOptions.getDefaultInstance(), implementations);
  }

  public static ReplayFactory.Session withOptions(
      WorkerFactoryOptions factoryOptions,
      WorkflowImplementationOptions implementationOptions,
      Class<?>... implementations) {
    return withConfiguration(
        clientOptions(),
        factoryOptions,
        WorkerOptions.getDefaultInstance(),
        implementationOptions,
        implementations);
  }

  public static ReplayFactory.Session withConfiguration(
      WorkflowClientOptions clientOptions,
      WorkerFactoryOptions factoryOptions,
      WorkerOptions workerOptions,
      WorkflowImplementationOptions implementationOptions,
      Class<?>... implementations) {
    WorkflowServiceStubs service =
        WorkflowServiceStubs.newServiceStubs(options(System.getenv("TEMPORAL_SERVICE_ADDRESS")));
    WorkflowClient client = WorkflowClient.newInstance(service, clientOptions);
    WorkerFactory factory = WorkerFactory.newInstance(client, factoryOptions);
    Worker worker = factory.newWorker("history-corpus-replay", workerOptions);
    worker.registerWorkflowImplementationTypes(implementationOptions, implementations);
    return new ReplayFactory.Session() {
      @Override
      public String namespace() {
        return client.getOptions().getNamespace();
      }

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

  static WorkflowClientOptions clientOptions() {
    return WorkflowClientOptions.newBuilder().setNamespace(SDKTestWorkflowRule.NAMESPACE).build();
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
