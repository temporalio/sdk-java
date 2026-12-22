package io.temporal.internal.worker;

import static org.junit.Assert.assertEquals;

import com.uber.m3.tally.NoopScope;
import io.temporal.api.namespace.v1.NamespaceInfo.Capabilities;
import io.temporal.worker.tuning.PollerBehaviorSimpleMaximum;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nonnull;
import org.junit.Test;

public class PollLoopShutdownTest {

  private static final ShutdownableTaskExecutor<String> NO_TASKS =
      new ShutdownableTaskExecutor<String>() {
        @Override
        public void process(@Nonnull String task) {}

        @Override
        public boolean isShutdown() {
          return false;
        }

        @Override
        public boolean isTerminated() {
          return false;
        }

        @Override
        public CompletableFuture<Void> shutdown(
            ShutdownManager shutdownManager, boolean interruptTasks) {
          return CompletableFuture.completedFuture(null);
        }

        @Override
        public void awaitTermination(long timeout, TimeUnit unit) {}
      };

  @Test(timeout = 30_000)
  public void pollLoopRacingShutdownIsNotReportedAsUncaught() throws Exception {
    NamespaceCapabilities capabilities = new NamespaceCapabilities();
    capabilities.setFromCapabilities(
        Capabilities.newBuilder().setWorkerPollCompleteOnShutdown(true).build());
    List<Throwable> uncaught = new CopyOnWriteArrayList<>();

    for (int i = 0; i < 100 && uncaught.isEmpty(); i++) {
      MultiThreadedPoller<String> poller =
          new MultiThreadedPoller<>(
              "test-identity",
              () -> null,
              NO_TASKS,
              PollerOptions.newBuilder()
                  .setPollerBehavior(new PollerBehaviorSimpleMaximum(5))
                  .setPollThreadNamePrefix("test-poller")
                  .setUncaughtExceptionHandler((t, e) -> uncaught.add(e))
                  .build(),
              new NoopScope(),
              capabilities);
      poller.start();
      ShutdownManager shutdownManager = new ShutdownManager();
      poller.shutdown(shutdownManager, false).get(5, TimeUnit.SECONDS);
      shutdownManager.close();
    }

    assertEquals(Collections.emptyList(), uncaught);
  }
}
