package io.temporal.testing.internal.history;

import static org.junit.jupiter.api.Assertions.*;

import io.temporal.api.enums.v1.EventType;
import io.temporal.api.history.v1.History;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.history.v1.WorkflowExecutionStartedEventAttributes;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import org.junit.Rule;
import org.junit.jupiter.api.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

class HistoryCollectorTest {
  public static class SingleRule {
    @Rule public SDKTestWorkflowRule sdk;
  }

  public static class AdditionalRule extends SingleRule {
    @Rule public TestRule additional;
  }

  public static class InheritedAdditionalRule extends AdditionalRule {}

  public static class RuleMethod extends SingleRule {
    @Rule
    public TestRule additional() {
      return null;
    }
  }

  public static class InheritedRuleMethod extends RuleMethod {}

  public static class ChainedRule {
    @Rule public RuleChain rules;
  }

  @Test
  void rejectAmbiguousOuterRuleCleanup() {
    assertDoesNotThrow(() -> HistoryCollector.checkRules(SingleRule.class));
    for (Class<?> type :
        new Class<?>[] {
          AdditionalRule.class,
          InheritedAdditionalRule.class,
          RuleMethod.class,
          InheritedRuleMethod.class,
          ChainedRule.class
        }) {
      assertThrows(IllegalArgumentException.class, () -> HistoryCollector.checkRules(type));
    }
  }

  @Test
  void requireRealUnauthenticatedLoopbackService() {
    WorkflowServiceStubsOptions local =
        WorkflowServiceStubsOptions.newBuilder().setTarget("127.0.0.1:7333").build();
    assertDoesNotThrow(() -> HistoryCollector.checkServer(true, local));
    assertThrows(IllegalArgumentException.class, () -> HistoryCollector.checkServer(false, local));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            HistoryCollector.checkServer(
                true,
                WorkflowServiceStubsOptions.newBuilder()
                    .setTarget("example.tmprl.cloud:7233")
                    .build()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            HistoryCollector.checkServer(
                true,
                WorkflowServiceStubsOptions.newBuilder()
                    .setTarget("localhost:7333")
                    .setEnableHttps(true)
                    .build()));
  }

  @Test
  void omitExecutionsWithoutCompletedWorkflowTasks() {
    History.Builder history =
        History.newBuilder()
            .addEvents(
                HistoryEvent.newBuilder()
                    .setEventId(1)
                    .setEventType(EventType.EVENT_TYPE_WORKFLOW_EXECUTION_STARTED)
                    .setWorkflowExecutionStartedEventAttributes(
                        WorkflowExecutionStartedEventAttributes.newBuilder()
                            .setOriginalExecutionRunId("concrete-run")));
    assertFalse(
        HistoryCollector.hasCompletedTask(new WorkflowExecutionHistory(history.build(), "wf")));
    history.addEvents(
        HistoryEvent.newBuilder()
            .setEventId(2)
            .setEventType(EventType.EVENT_TYPE_WORKFLOW_TASK_COMPLETED));
    assertTrue(
        HistoryCollector.hasCompletedTask(new WorkflowExecutionHistory(history.build(), "wf")));
  }

  @Test
  void replayCleanupRequiresAnExplicitLocalTarget() {
    assertThrows(IllegalArgumentException.class, () -> ReplaySessions.options(null));
    assertThrows(
        IllegalArgumentException.class, () -> ReplaySessions.options("example.tmprl.cloud:7233"));
    assertEquals("127.0.0.1:7333", ReplaySessions.options("127.0.0.1:7333").getTarget());
  }
}
