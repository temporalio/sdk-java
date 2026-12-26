package io.temporal.testing.internal.history;

import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.testing.TestEnvironmentOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.testing.TestWorkflowExtension;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestWatcher;

/** Opt-in bridge for explicitly configured real-server JUnit5 fixtures. */
public final class JupiterHistoryExport implements TestWatcher, AfterAllCallback {
  private static final ConcurrentMap<String, Pending> PENDING = new ConcurrentHashMap<>();

  static final class Pending {
    final Class<?> owner;
    final HistoryCollector collector;
    final Callable<Void> publish;
    final Runnable discard;
    volatile boolean successful;

    Pending(Class<?> owner, HistoryCollector collector, Callable<Void> publish, Runnable discard) {
      this.owner = owner;
      this.collector = collector;
      this.publish = publish;
      this.discard = discard;
    }
  }

  static void checkLifecycle(Class<?> testClass) {
    java.util.List<ExtendWith> adapters =
        org.junit.platform.commons.support.AnnotationSupport.findRepeatableAnnotations(
            testClass, ExtendWith.class);
    if (adapters.size() != 1
        || adapters.get(0).value().length != 1
        || adapters.get(0).value()[0] != JupiterHistoryExport.class) {
      throw new IllegalArgumentException(
          "History export requires the explicit class-level JupiterHistoryExport adapter only");
    }
    int fixtures = 0;
    for (Class<?> type = testClass; type != null; type = type.getSuperclass()) {
      if (type != testClass && type.isAnnotationPresent(ExtendWith.class)) {
        throw new IllegalArgumentException(
            "Additional inherited JUnit5 extensions are unsupported");
      }
      for (Field field : type.getDeclaredFields()) {
        if (field.isAnnotationPresent(RegisterExtension.class)) {
          if (field.getType() != TestWorkflowExtension.class) {
            throw new IllegalArgumentException("Unsupported JUnit5 extension field: " + field);
          }
          fixtures++;
        }
      }
      for (Method method : type.getDeclaredMethods()) {
        if (method.isAnnotationPresent(org.junit.jupiter.api.BeforeAll.class)
            || method.isAnnotationPresent(org.junit.jupiter.api.AfterAll.class)
            || !org.junit.platform.commons.support.AnnotationSupport.findRepeatableAnnotations(
                    method, ExtendWith.class)
                .isEmpty()) {
          throw new IllegalArgumentException(
              "Unsupported JUnit5 class/method lifecycle: " + method);
        }
      }
    }
    if (fixtures != 1) {
      throw new IllegalArgumentException("Expected exactly one TestWorkflowExtension fixture");
    }
  }

  public static TestEnvironmentOptions prepare(
      ExtensionContext context, TestEnvironmentOptions original) throws Exception {
    ExportHistory annotation = context.getRequiredTestMethod().getAnnotation(ExportHistory.class);
    if (annotation == null) {
      return original;
    }
    checkLifecycle(context.getRequiredTestClass());
    if (Boolean.parseBoolean(
        context
            .getConfigurationParameter("junit.jupiter.extensions.autodetection.enabled")
            .orElse("false"))) {
      throw new IllegalArgumentException(
          "Automatic JUnit5 extensions are unsupported during export");
    }
    WorkflowServiceStubsOptions base = original.getWorkflowServiceStubsOptions();
    WorkflowServiceStubsOptions service =
        (base == null
                ? WorkflowServiceStubsOptions.newBuilder()
                : WorkflowServiceStubsOptions.newBuilder(base))
            .setTarget(original.getTarget())
            .build();
    HistoryCollector collector = new HistoryCollector();
    collector.begin(
        annotation,
        context.getRequiredTestClass().getName()
            + "#"
            + context.getRequiredTestMethod().getName()
            + "["
            + context.getUniqueId()
            + "]",
        original.isUseExternalService(),
        service);
    Pending pending =
        new Pending(
            context.getRequiredTestClass(),
            collector,
            () -> {
              collector.publish();
              return null;
            },
            collector::discard);
    try {
      register(context.getUniqueId(), pending);
    } catch (RuntimeException error) {
      collector.discard();
      throw error;
    }
    return TestEnvironmentOptions.newBuilder(original)
        .setWorkflowServiceStubsOptions(collector.install(service))
        .build();
  }

  public static void stage(
      ExtensionContext context, TestWorkflowEnvironment environment, String nexusEndpoint)
      throws Exception {
    Pending pending = PENDING.get(context.getUniqueId());
    if (pending != null) {
      pending.collector.stage(environment.getWorkflowClient(), nexusEndpoint);
    }
  }

  @Override
  public void testSuccessful(ExtensionContext context) {
    Pending pending = PENDING.get(context.getUniqueId());
    if (pending != null) {
      pending.successful = true;
    }
  }

  private static void discard(ExtensionContext context) {
    Pending pending = PENDING.remove(context.getUniqueId());
    if (pending != null) {
      pending.discard.run();
    }
  }

  @Override
  public void testFailed(ExtensionContext context, Throwable cause) {
    discard(context);
  }

  @Override
  public void testAborted(ExtensionContext context, Throwable cause) {
    discard(context);
  }

  @Override
  public void testDisabled(ExtensionContext context, Optional<String> reason) {
    discard(context);
  }

  @Override
  public void afterAll(ExtensionContext context) throws Exception {
    // TestWatcher cannot fail a run; defer publication errors to a failing container callback.
    finish(context.getRequiredTestClass());
  }

  static void finish(Class<?> owner) throws Exception {
    Exception failure = null;
    for (java.util.Map.Entry<String, Pending> entry : PENDING.entrySet()) {
      Pending pending = entry.getValue();
      if (pending.owner != owner || !PENDING.remove(entry.getKey(), pending)) {
        continue;
      }
      try {
        if (pending.successful) {
          pending.publish.call();
        }
      } catch (Exception error) {
        if (failure == null) {
          failure = error;
        } else {
          failure.addSuppressed(error);
        }
      } finally {
        pending.discard.run();
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  static void register(String identity, Pending pending) {
    if (PENDING.putIfAbsent(identity, pending) != null) {
      throw new IllegalArgumentException("Duplicate lifecycle test identity: " + identity);
    }
  }
}
