package io.temporal.internal.worker;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.temporal.internal.logging.PrefixedMdc;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public class PollTaskExecutorTest {

  @Test
  public void testContextClassLoaderInherited() throws Exception {
    PollerOptions pollerOptions =
        PollerOptions.newBuilder().setPollThreadNamePrefix("test").build();

    ClassLoader originalClassLoader = Thread.currentThread().getContextClassLoader();
    ClassLoader testClassLoader = new ClassLoader() {};
    Thread.currentThread().setContextClassLoader(testClassLoader);

    AtomicReference<ClassLoader> executedClassLoader = new AtomicReference<>();

    try {
      PollTaskExecutor<String> executor =
          new PollTaskExecutor<>(
              "namespace",
              "taskQueue",
              "identity",
              new PollTaskExecutor.TaskHandler<String>() {
                @Override
                public void handle(String task) {
                  executedClassLoader.set(Thread.currentThread().getContextClassLoader());
                }

                @Override
                public Throwable wrapFailure(String task, Throwable failure) {
                  return failure;
                }
              },
              pollerOptions,
              1,
              false,
              new PrefixedMdc(null),
              new ThreadPoolExecutor.AbortPolicy());

      // Execute on a different thread with a different context class loader to simulate
      // ForkJoinPool
      CompletableFuture<Void> future = new CompletableFuture<>();
      Thread triggerThread =
          new Thread(
              () -> {
                Thread.currentThread().setContextClassLoader(null);
                executor.process("task");
                future.complete(null);
              });
      triggerThread.start();
      future.get(5, TimeUnit.SECONDS);

      // Wait for task completion
      executor.shutdown(new ShutdownManager(), false).get(5, TimeUnit.SECONDS);

      assertEquals(testClassLoader, executedClassLoader.get());
    } finally {
      Thread.currentThread().setContextClassLoader(originalClassLoader);
    }
  }

  @Test(timeout = 30_000)
  public void blockCallerPolicyBlocksCallerWhenExecutorSaturated() throws Exception {
    PollerOptions pollerOptions =
        PollerOptions.newBuilder().setPollThreadNamePrefix("test").build();
    CountDownLatch taskStarted = new CountDownLatch(1);
    CountDownLatch releaseTask = new CountDownLatch(1);
    CompletableFuture<Void> secondProcessReturned = new CompletableFuture<>();

    PollTaskExecutor<String> executor =
        new PollTaskExecutor<>(
            "namespace",
            "taskQueue",
            "identity",
            new PollTaskExecutor.TaskHandler<String>() {
              @Override
              public void handle(String task) {
                taskStarted.countDown();
                try {
                  releaseTask.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }

              @Override
              public Throwable wrapFailure(String task, Throwable failure) {
                return failure;
              }
            },
            pollerOptions,
            1,
            false,
            new PrefixedMdc(null),
            new BlockCallerPolicy());
    try {
      executor.process("first");
      assertTrue(taskStarted.await(10, TimeUnit.SECONDS));
      // The second submission must block the caller inside the rejection policy until the
      // first task finishes and the worker returns to take().
      Thread second =
          new Thread(
              () -> {
                executor.process("second");
                secondProcessReturned.complete(null);
              });
      second.start();
      Thread.sleep(500);
      assertFalse(
          "caller must remain blocked while the only worker is busy",
          secondProcessReturned.isDone());
      releaseTask.countDown();
      secondProcessReturned.get(10, TimeUnit.SECONDS);
    } finally {
      releaseTask.countDown();
      executor.shutdown(new ShutdownManager(), true).get(10, TimeUnit.SECONDS);
    }
  }
}
