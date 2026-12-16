package io.temporal.spring.boot.autoconfigure;

import static org.junit.jupiter.api.Assertions.*;

import io.temporal.worker.WorkerFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.support.GenericApplicationContext;

@Timeout(10)
class WorkerFactoryContextFailureTest {
  @Test
  void shutsDownBothFactoriesWhenRefreshFailsBeforeRootLifecycleCreation() {
    AtomicReference<WorkerFactory> root = new AtomicReference<>();
    AtomicReference<WorkerFactory> secondary = new AtomicReference<>();
    AtomicBoolean lifecycleCreated = new AtomicBoolean();
    new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                ServiceStubsAutoConfiguration.class,
                RootNamespaceAutoConfiguration.class,
                NonRootNamespaceAutoConfiguration.class))
        .withPropertyValues(
            "spring.temporal.connection.target=127.0.0.1:7233",
            "spring.temporal.start-workers=false",
            "spring.temporal.workers[0].task-queue=root",
            "spring.temporal.namespaces[0].namespace=secondary")
        .withInitializer(
            context ->
                ((GenericApplicationContext) context)
                    .registerBean(
                        "broken",
                        Object.class,
                        () -> {
                          root.set(context.getBean("temporalWorkerFactory", WorkerFactory.class));
                          secondary.set(
                              context.getBean("secondaryWorkerFactory", WorkerFactory.class));
                          lifecycleCreated.set(
                              context
                                  .getBeanFactory()
                                  .containsSingleton("temporalWorkerFactoryLifecycle"));
                          throw new IllegalStateException("Context initialization failed.");
                        }))
        .run(
            context -> {
              assertNotNull(context.getStartupFailure());
              assertNotNull(root.get());
              assertNotNull(secondary.get());
              assertNotSame(root.get(), secondary.get());
              assertFalse(lifecycleCreated.get(), "Failure must precede root lifecycle creation.");
              assertAll(
                  () -> assertTrue(root.get().isShutdown(), "Root factory must be cleaned up."),
                  () ->
                      assertTrue(
                          secondary.get().isShutdown(), "Non-root factory must be cleaned up."));
            });
  }
}
