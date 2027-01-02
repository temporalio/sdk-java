package io.temporal.internal.worker;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class ShutdownManagerTest {

  @Test(expected = IllegalArgumentException.class)
  public void zeroPeriodIsRejected() {
    new ShutdownManager(0);
  }

  @Test(expected = IllegalArgumentException.class)
  public void negativePeriodIsRejected() {
    new ShutdownManager(-1);
  }

  @Test
  public void shutdownExecutorAfterRunsQueuedTasksOfTheFutureBeforeTheShutdown() throws Exception {
    ExecutorService executor = newExecutorDroppingQueuedTasksOnShutdown();
    CountDownLatch release = new CountDownLatch(1);
    executor.execute(
        () -> {
          try {
            release.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    // Queued behind the blocked task, so a shutdown before it ran would drop it.
    CompletableFuture<Void> beforeShutdown = CompletableFuture.runAsync(() -> {}, executor);

    try (ShutdownManager shutdownManager = new ShutdownManager(10)) {
      CompletableFuture<Void> shutdown =
          shutdownManager.shutdownExecutorAfter(
              beforeShutdown, executor, "test-executor", Duration.ofSeconds(5));
      assertFalse(executor.isShutdown());

      release.countDown();
      shutdown.get(5, TimeUnit.SECONDS);
    }

    assertTrue(beforeShutdown.isDone());
    assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
  }

  @Test
  public void shutdownExecutorAfterDoesNotWaitForTheFuturePastTheTimeout() throws Exception {
    ExecutorService executor = newExecutorDroppingQueuedTasksOnShutdown();

    try (ShutdownManager shutdownManager = new ShutdownManager(10)) {
      shutdownManager
          .shutdownExecutorAfter(
              new CompletableFuture<>(), executor, "test-executor", Duration.ofMillis(200))
          .get(5, TimeUnit.SECONDS);
    }

    assertTrue(executor.isShutdown());
    assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
  }

  /** Drops the queued tasks on shutdown, like ScheduledThreadPoolExecutor does on Java 8. */
  private static ExecutorService newExecutorDroppingQueuedTasksOnShutdown() {
    return new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()) {
      @Override
      public void shutdown() {
        super.shutdown();
        getQueue().clear();
      }
    };
  }
}
