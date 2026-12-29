package io.temporal.testing.internal.history;

import static org.junit.jupiter.api.Assertions.*;

import io.temporal.testing.TestWorkflowExtension;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.*;
import org.junit.jupiter.engine.JupiterTestEngine;
import org.junit.platform.engine.*;
import org.junit.platform.engine.discovery.DiscoverySelectors;

class JupiterHistoryExportTest {
  private static final AtomicInteger published = new AtomicInteger();
  private static final AtomicInteger discarded = new AtomicInteger();

  @ExtendWith(JupiterHistoryExport.class)
  static class SupportedFixture {
    @RegisterExtension static TestWorkflowExtension fixture;
  }

  @ExtendWith(JupiterHistoryExport.class)
  static class UnsupportedClassCleanup extends SupportedFixture {
    @AfterAll
    static void cleanup() {}
  }

  @ExtendWith({JupiterHistoryExport.class, FakeCapture.class})
  static class UnsupportedAdditionalExtension {}

  @Test
  void rejectUnobservedClassOrExtensionLifecycles() {
    assertDoesNotThrow(() -> JupiterHistoryExport.checkLifecycle(SupportedFixture.class));
    assertThrows(
        IllegalArgumentException.class,
        () -> JupiterHistoryExport.checkLifecycle(UnsupportedClassCleanup.class));
    assertThrows(
        IllegalArgumentException.class,
        () -> JupiterHistoryExport.checkLifecycle(UnsupportedAdditionalExtension.class));
  }

  public static class FakeCapture implements BeforeEachCallback {
    @Override
    public void beforeEach(ExtensionContext context) {
      JupiterHistoryExport.register(
          context.getUniqueId(),
          new JupiterHistoryExport.Pending(
              context.getRequiredTestClass(),
              null,
              () -> {
                published.incrementAndGet();
                if (context.getRequiredTestClass() == PublicationFailure.class) {
                  throw new IllegalStateException("publication failed");
                }
                return null;
              },
              discarded::incrementAndGet));
    }
  }

  @ExtendWith({FakeCapture.class, JupiterHistoryExport.class})
  public static class Passing {
    @Test
    void original() {}
  }

  @ExtendWith({FakeCapture.class, JupiterHistoryExport.class})
  public static class BodyFailure {
    @Test
    void original() {
      throw new IllegalStateException("body failed");
    }
  }

  @ExtendWith({FakeCapture.class, JupiterHistoryExport.class})
  public static class SetupFailure {
    @BeforeEach
    void setup() {
      throw new IllegalStateException("setup failed");
    }

    @Test
    void original() {}
  }

  @ExtendWith({FakeCapture.class, JupiterHistoryExport.class})
  public static class CleanupFailure {
    @Test
    void original() {}

    @AfterEach
    void cleanup() {
      throw new IllegalStateException("cleanup failed");
    }
  }

  public static class LateCleanupFailure implements AfterEachCallback {
    @Override
    public void afterEach(ExtensionContext context) {
      throw new IllegalStateException("extension cleanup failed");
    }
  }

  @ExtendWith({FakeCapture.class, JupiterHistoryExport.class, LateCleanupFailure.class})
  public static class ExtensionCleanupFailure {
    @Test
    void original() {}
  }

  @ExtendWith({FakeCapture.class, JupiterHistoryExport.class})
  public static class PublicationFailure {
    @Test
    void original() {}
  }

  @Test
  void publicJupiterOutcomeIncludesSetupBodyAndAllCleanup() {
    for (Class<?> fixture :
        new Class<?>[] {
          Passing.class,
          SetupFailure.class,
          BodyFailure.class,
          CleanupFailure.class,
          ExtensionCleanupFailure.class,
          PublicationFailure.class
        }) {
      published.set(0);
      discarded.set(0);
      List<Throwable> failures = execute(fixture);
      assertEquals(fixture == Passing.class, failures.isEmpty(), fixture.getName());
      assertEquals(
          fixture == Passing.class || fixture == PublicationFailure.class ? 1 : 0,
          published.get(),
          fixture.getName());
      assertEquals(1, discarded.get(), fixture.getName());
    }
  }

  private static List<Throwable> execute(Class<?> type) {
    ConfigurationParameters parameters =
        new ConfigurationParameters() {
          @Override
          public Optional<String> get(String key) {
            return Optional.empty();
          }

          @Override
          public Optional<Boolean> getBoolean(String key) {
            return Optional.empty();
          }

          @Override
          @SuppressWarnings("deprecation")
          public int size() {
            return 0;
          }

          @Override
          public Set<String> keySet() {
            return Collections.emptySet();
          }
        };
    EngineDiscoveryRequest discovery =
        new EngineDiscoveryRequest() {
          @Override
          public <T extends DiscoverySelector> List<T> getSelectorsByType(Class<T> selectorType) {
            DiscoverySelector selector = DiscoverySelectors.selectClass(type);
            return selectorType.isInstance(selector)
                ? Collections.singletonList(selectorType.cast(selector))
                : Collections.emptyList();
          }

          @Override
          public <T extends DiscoveryFilter<?>> List<T> getFiltersByType(Class<T> filterType) {
            return Collections.emptyList();
          }

          @Override
          public ConfigurationParameters getConfigurationParameters() {
            return parameters;
          }
        };
    TestEngine engine = new JupiterTestEngine();
    TestDescriptor descriptor = engine.discover(discovery, UniqueId.forEngine(engine.getId()));
    List<Throwable> failures = new ArrayList<>();
    engine.execute(
        new ExecutionRequest(
            descriptor,
            new EngineExecutionListener() {
              @Override
              public void executionFinished(TestDescriptor test, TestExecutionResult result) {
                result.getThrowable().ifPresent(failures::add);
              }
            },
            parameters));
    return failures;
  }
}
