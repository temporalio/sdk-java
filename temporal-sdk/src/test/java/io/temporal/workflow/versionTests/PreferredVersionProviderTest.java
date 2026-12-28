package io.temporal.workflow.versionTests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.internal.sync.ReadOnlyException;
import io.temporal.testing.CloudTestExclusion.RequiresLocalServer;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.PreferredVersionProviderInput;
import io.temporal.worker.VersionPreference;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerOptions;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.shared.TestWorkflows.TestWorkflowReturnString;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@CloudTestExclusionNote("This test directly creates and controls a local test service.")
@Category(RequiresLocalServer.class)
public class PreferredVersionProviderTest {
  private static final String CHANGE_ID = "preferred-change";
  private static final AtomicInteger providerCalls = new AtomicInteger();
  private static final AtomicReference<PreferredVersionProviderInput> providerInput =
      new AtomicReference<>();

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(TestPreferredVersionWorkflow.class)
          .setWorkerOptions(
              WorkerOptions.newBuilder()
                  .setStickyQueueScheduleToStartTimeout(Duration.ZERO)
                  .setPreferredVersionProvider(
                      (input) -> {
                        providerCalls.incrementAndGet();
                        providerInput.set(input);
                        return VersionPreference.of(Workflow.DEFAULT_VERSION);
                      })
                  .build())
          .build();

  @Before
  public void setUp() {
    providerCalls.set(0);
    providerInput.set(null);
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void providerReceivesGetVersionInputAndIsNotCalledOnReplay() {
    TestWorkflowReturnString workflowStub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(TestWorkflowReturnString.class);

    String result = workflowStub.execute();

    assertEquals("old", result);
    assertEquals(1, providerCalls.get());

    PreferredVersionProviderInput input = providerInput.get();
    assertNotNull(input);
    assertEquals(CHANGE_ID, input.getChangeId());
    assertEquals(Workflow.DEFAULT_VERSION, input.getMinSupported());
    assertEquals(1, input.getMaxSupported());
    assertEquals(
        WorkflowStub.fromTyped(workflowStub).getExecution().getWorkflowId(),
        input.getWorkflowInfo().getWorkflowId());
  }

  @Test
  public void providerRunsInReadOnlyContext() {
    String taskQueue = "preferred-version-provider-read-only-" + UUID.randomUUID();
    AtomicReference<ReadOnlyException> readOnlyException = new AtomicReference<>();
    try (TestWorkflowEnvironment testEnvironment = TestWorkflowEnvironment.newInstance()) {
      Worker worker =
          testEnvironment.newWorker(
              taskQueue,
              WorkerOptions.newBuilder()
                  .setPreferredVersionProvider(
                      (input) -> {
                        try {
                          Workflow.randomUUID();
                        } catch (ReadOnlyException e) {
                          readOnlyException.set(e);
                          return VersionPreference.of(Workflow.DEFAULT_VERSION);
                        }
                        throw new AssertionError("provider should run in a read-only context");
                      })
                  .build());
      worker.registerWorkflowImplementationTypes(TestPreferredVersionWorkflow.class);
      testEnvironment.start();

      TestWorkflowReturnString workflow =
          testEnvironment
              .getWorkflowClient()
              .newWorkflowStub(
                  TestWorkflowReturnString.class,
                  WorkflowOptions.newBuilder().setTaskQueue(taskQueue).build());

      assertEquals("old", workflow.execute());
    }

    assertNotNull(readOnlyException.get());
    assertEquals(
        "While in read-only function, action attempted: random UUID",
        readOnlyException.get().getMessage());
  }

  public static class TestPreferredVersionWorkflow implements TestWorkflowReturnString {
    @Override
    public String execute() {
      int version = Workflow.getVersion(CHANGE_ID, Workflow.DEFAULT_VERSION, 1);
      Workflow.sleep(Duration.ofMillis(1));
      assertEquals(version, Workflow.getVersion(CHANGE_ID, Workflow.DEFAULT_VERSION, 1));
      return version == Workflow.DEFAULT_VERSION ? "old" : "new";
    }
  }

  public static class HistoryReplayFactory implements io.temporal.testing.internal.history.ReplayFactory {
    @Override public Session create() {
      providerCalls.set(0); providerInput.set(null);
      return io.temporal.testing.internal.history.ReplaySessions.withConfiguration(
          io.temporal.client.WorkflowClientOptions.newBuilder().setNamespace("UnitTest").build(),
          io.temporal.worker.WorkerFactoryOptions.getDefaultInstance(),
          WorkerOptions.newBuilder()
            .setStickyQueueScheduleToStartTimeout(Duration.ZERO)
            .setPreferredVersionProvider((input) -> {
              providerCalls.incrementAndGet();
              providerInput.set(input);
              return VersionPreference.of(Workflow.DEFAULT_VERSION);
            }).build(), io.temporal.worker.WorkflowImplementationOptions.getDefaultInstance(), TestPreferredVersionWorkflow.class);
    }
  }
}
