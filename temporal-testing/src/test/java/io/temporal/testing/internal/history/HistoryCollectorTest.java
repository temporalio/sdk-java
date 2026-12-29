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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.jupiter.api.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestName;
import org.junit.rules.TestRule;
import org.junit.runner.Description;
import org.junit.runner.JUnitCore;
import org.junit.runner.Result;
import org.junit.runners.model.Statement;

class HistoryCollectorTest {
  @Test
  void unorderedDiagnosticsRequireASeparateHostQuarantine() {
    String name = "temporal.test.historyQuarantineDir";
    String previous = System.getProperty(name);
    String session = "temporal.test.historyCaptureSession";
    String previousSession = System.getProperty(session);
    try {
      System.setProperty(name, "host-only-quarantine");
      System.setProperty(session, "");
      assertThrows(IllegalArgumentException.class, HistoryCaptureOptions::directory);
      System.setProperty(session, "11111111-1111-4111-8111-111111111111");
      assertEquals("host-only-quarantine", HistoryCaptureOptions.directory());
      assertTrue(HistoryCaptureOptions.requiresHostFinalization());
      assertDoesNotThrow(() -> HistoryCollector.checkRules(UnorderedDiagnostic.class));
      assertThrows(
          IllegalArgumentException.class, () -> HistoryCollector.checkRules(AdditionalRule.class));
      assertThrows(
          IllegalArgumentException.class, () -> HistoryCollector.checkRules(ClassLifecycle.class));
    } finally {
      if (previous == null) {
        System.clearProperty(name);
      } else {
        System.setProperty(name, previous);
      }
      if (previousSession == null) {
        System.clearProperty(session);
      } else {
        System.setProperty(session, previousSession);
      }
    }
  }

  @Test
  void parameterizedDescriptionsResolveTheOriginalMethodAnnotation() {
    Description parameter =
        Description.createTestDescription(
            ParameterizedExportFixture.class, "workflow(true, false) [2]");
    assertNotNull(HistoryCollector.exportAnnotation(parameter));
    assertNull(
        HistoryCollector.exportAnnotation(
            Description.createTestDescription(
                ParameterizedExportFixture.class, "workflowOther[0]")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            HistoryCollector.exportAnnotation(
                Description.createTestDescription(
                    AmbiguousParameterizedExportFixture.class, "workflow[0]")));
  }

  public static class ExportFixtureFactory implements ReplayFactory {
    @Override
    public Session create() {
      return null;
    }
  }

  public static class ParameterizedExportFixture {
    @ExportHistory(ExportFixtureFactory.class)
    public void workflow(boolean first, boolean second) {}
  }

  public static class AmbiguousParameterizedExportFixture {
    @ExportHistory(ExportFixtureFactory.class)
    public void workflow(boolean first) {}

    @ExportHistory(ExportFixtureFactory.class)
    public void workflow(String first) {}
  }

  @Test
  void sourceValidationIncludesContributedAndNamedTestSuites() {
    java.util.List<String> paths =
        HistoryCollector.replaySourcePaths(
            "contrib/example/src/test/java/example/WorkflowTest.java\n"
                + "temporal-test-server/src/test/java/example/ServerTest.java\n"
                + "temporal-sdk/src/virtualThreadTests/java/example/VirtualTest.java\n"
                + "temporal-sdk/src/jackson3Tests/java/example/ConverterTest.java\n"
                + "temporal-sdk/src/main/java/example/Engine.java\n"
                + "contrib/example/build.gradle\n");
    assertTrue(paths.contains("contrib/example/src/test"));
    assertTrue(paths.contains("temporal-test-server/src/test"));
    assertTrue(paths.contains("temporal-sdk/src/virtualThreadTests"));
    assertTrue(paths.contains("temporal-sdk/src/jackson3Tests"));
    assertTrue(paths.contains("contrib/example/build.gradle"));
    assertFalse(paths.contains("temporal-sdk/src/main"));
  }

  @Test
  void collectorInstallsOnDefaultServiceOptions() {
    HistoryCollector collector = new HistoryCollector();
    assertTrue(collector.install(null).getGrpcClientInterceptors().contains(collector));
  }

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

  public static class OrderedDiagnostic {
    @Rule(order = 0)
    public SDKTestWorkflowRule sdk;

    @Rule(order = 1)
    public TestName name;
  }

  public static class UnorderedDiagnostic extends SingleRule {
    @Rule public TestName name;
  }

  public static class OuterDiagnostic {
    @Rule(order = 1)
    public SDKTestWorkflowRule sdk;

    @Rule(order = 0)
    public TestName name;
  }

  public static class ClassLifecycle extends SingleRule {
    @org.junit.ClassRule public static TestRule lifecycle;
  }

  @Test
  void allowOnlyExplicitlyOrderedInnerDiagnosticRules() {
    assertDoesNotThrow(() -> HistoryCollector.checkRules(OrderedDiagnostic.class));
    for (Class<?> type :
        new Class<?>[] {UnorderedDiagnostic.class, OuterDiagnostic.class, ClassLifecycle.class}) {
      assertThrows(IllegalArgumentException.class, () -> HistoryCollector.checkRules(type));
    }
  }

  public static class OrderedLifecycle {
    static final AtomicBoolean published = new AtomicBoolean();
    static boolean failBody;
    static boolean failCleanup;

    @Rule(order = 0)
    public final TestRule outer =
        (base, description) ->
            new Statement() {
              @Override
              public void evaluate() throws Throwable {
                base.evaluate();
                published.set(true);
              }
            };

    @Rule(order = 1)
    public final TestName diagnostic =
        new TestName() {
          @Override
          protected void finished(Description description) {
            if (failCleanup) {
              throw new IllegalStateException("diagnostic cleanup failed");
            }
          }
        };

    @org.junit.Test
    public void originalBody() {
      if (failBody) {
        throw new IllegalStateException("body failed");
      }
    }
  }

  @Test
  void publicJUnitRuleOrderingEnclosesBodyAndDiagnosticCleanup() {
    for (int failure = 0; failure < 3; failure++) {
      OrderedLifecycle.published.set(false);
      OrderedLifecycle.failBody = failure == 1;
      OrderedLifecycle.failCleanup = failure == 2;
      Result result = JUnitCore.runClasses(OrderedLifecycle.class);
      assertEquals(failure == 0, result.wasSuccessful(), result.getFailures().toString());
      assertEquals(failure == 0, OrderedLifecycle.published.get());
    }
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
