package io.temporal.testUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Predicate;
import java.util.function.Supplier;

public class Eventually {
  public static void assertEventually(Duration timeout, Runnable command) {
    assertEventually(timeout, t -> true, command);
  }

  public static <T> T assertEventually(Duration timeout, Supplier<T> command) {
    return assertEventually(timeout, t -> true, command);
  }

  /** Retries only failures that {@code retryable} accepts and rethrows any other immediately. */
  public static void assertEventually(
      Duration timeout, Predicate<Throwable> retryable, Runnable command) {
    assertEventually(
        timeout,
        retryable,
        () -> {
          command.run();
          return null;
        });
  }

  /** Retries only failures that {@code retryable} accepts and rethrows any other immediately. */
  public static <T> T assertEventually(
      Duration timeout, Predicate<Throwable> retryable, Supplier<T> command) {
    final Instant start = Instant.now();
    final Instant deadline = start.plus(timeout);

    while (true) {
      try {
        return command.get();
      } catch (Throwable t) {
        if (!retryable.test(t) || Instant.now().isAfter(deadline)) {
          throw t;
        }
        // Try again after a short nap
        try {
          Thread.sleep(100);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new RuntimeException(e);
        }
      }
    }
  }
}
