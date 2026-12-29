package io.temporal.testing.junit5.testWorkflowImplementationOptions;

import static org.junit.jupiter.api.Assertions.assertThrows;

import io.temporal.client.WorkflowFailedException;
import io.temporal.testing.TestWorkflowExtension;
import io.temporal.testing.WorkflowInitialTime;
import io.temporal.testing.internal.ExternalServiceTestConfigurator;
import io.temporal.testing.internal.history.ExportHistory;
import io.temporal.testing.internal.history.HistoryCollector;
import io.temporal.testing.internal.history.JupiterHistoryExport;
import io.temporal.testing.internal.history.ReplayFactory;
import io.temporal.testing.internal.history.ReplaySessions;
import io.temporal.testing.junit5.testWorkflowImplementationOptions.TestWorkflowImplementationOptionsCommon.HelloWorkflow;
import io.temporal.testing.junit5.testWorkflowImplementationOptions.TestWorkflowImplementationOptionsCommon.HelloWorkflowImpl;
import io.temporal.testing.junit5.testWorkflowImplementationOptions.TestWorkflowImplementationOptionsCommon.TestException;
import io.temporal.worker.WorkerFactoryOptions;
import io.temporal.worker.WorkflowImplementationOptions;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;

@Timeout(value = 30, unit = TimeUnit.SECONDS)
@ExtendWith(JupiterHistoryExport.class)
public class TestWorkflowImplementationOptionsMain {

  static WorkflowImplementationOptions failWorkflowOnTestException() {
    return WorkflowImplementationOptions.newBuilder()
        .setFailWorkflowExceptionTypes(TestException.class)
        .build();
  }

  @RegisterExtension public static final TestWorkflowExtension testWorkflow = createFixture();

  private static TestWorkflowExtension createFixture() {
    TestWorkflowExtension.Builder builder =
        TestWorkflowExtension.newBuilder()
            .registerWorkflowImplementationTypes(
                failWorkflowOnTestException(), HelloWorkflowImpl.class)
            .setInitialTime(Instant.parse("2021-10-10T10:01:00Z"));
    if (HistoryCollector.enabled() && ExternalServiceTestConfigurator.isUseExternalService()) {
      builder.useExternalService(ExternalServiceTestConfigurator.getTemporalServiceAddress());
    }
    return builder.build();
  }

  public static class HistoryReplayFactory implements ReplayFactory {
    @Override
    public Session create() {
      return ReplaySessions.withOptions(
          WorkerFactoryOptions.getDefaultInstance(),
          failWorkflowOnTestException(),
          HelloWorkflowImpl.class);
    }
  }

  @Test
  @ExportHistory(HistoryReplayFactory.class)
  @WorkflowInitialTime("2020-01-01T01:00:00Z")
  public void extensionShouldLaunchTestEnvironmentWithWorkflowImplementationOptions(
      HelloWorkflow workflow) {

    assertThrows(WorkflowFailedException.class, () -> workflow.sayHello("World"));
  }
}
