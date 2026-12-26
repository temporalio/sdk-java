package io.temporal.testing.internal.history;

import static org.junit.jupiter.api.Assertions.*;

import io.grpc.Metadata;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.history.v1.History;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.history.v1.WorkflowExecutionStartedEventAttributes;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.jupiter.api.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

class HistoryCollectorTest {
  @Test
  void nexusEndpointIsAnExplicitRequiredInput() throws Exception {
    AtomicReference<String> received = new AtomicReference<>();
    ReplayFactory.WithNexusEndpoint nexusFactory =
        endpoint -> {
          received.set(endpoint);
          return null;
        };
    ReplayFactory plainFactory = () -> null;
    assertNull(ReplayMain.nexusEndpoint(plainFactory, Collections.emptyMap()));
    assertThrows(
        IllegalArgumentException.class,
        () -> ReplayMain.nexusEndpoint(nexusFactory, Collections.emptyMap()));
    assertThrows(IllegalArgumentException.class, nexusFactory::create);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ReplayMain.nexusEndpoint(
                plainFactory, Collections.singletonMap("nexus_endpoint", "captured-endpoint")));
    String endpoint =
        ReplayMain.nexusEndpoint(
            nexusFactory, Collections.singletonMap("nexus_endpoint", "captured-endpoint"));
    assertNull(ReplayMain.createSession(nexusFactory, endpoint));
    assertEquals("captured-endpoint", received.get());
  }

  @Test
  void nexusOptionsMatchTheRuleEndpointConfiguration() {
    assertThrows(
        IllegalArgumentException.class, () -> NexusReplaySessions.options(null, "Service"));
    assertEquals(
        "captured-endpoint",
        NexusReplaySessions.options("captured-endpoint", "Service")
            .getDefaultNexusServiceOptions()
            .getEndpoint());
    assertEquals(
        "captured-endpoint",
        NexusReplaySessions.options("captured-endpoint", "Service")
            .getNexusServiceOptions()
            .get("Service")
            .getEndpoint());
  }

  @Test
  void replayNamespaceMustMatchManifest() {
    ReplayFactory.Session session =
        new ReplayFactory.Session() {
          @Override
          public String namespace() {
            return ReplaySessions.clientOptions().getNamespace();
          }

          @Override
          public void replay(WorkflowExecutionHistory history) {}

          @Override
          public void close() {}
        };
    assertDoesNotThrow(() -> ReplayMain.checkNamespace(session, "UnitTest"));
    assertThrows(
        IllegalArgumentException.class, () -> ReplayMain.checkNamespace(session, "default"));
  }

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
    Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "test-only");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            HistoryCollector.checkServer(
                true, WorkflowServiceStubsOptions.newBuilder(local).setHeaders(headers).build()));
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
    assertEquals(SDKTestWorkflowRule.NAMESPACE, ReplaySessions.clientOptions().getNamespace());
  }
}
