package io.temporal.worker;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.uber.m3.tally.Gauge;
import com.uber.m3.tally.Scope;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Test;

public class ActiveThreadReportingExecutorTest {
  private final ExecutorService pool = Executors.newCachedThreadPool();

  @After
  public void tearDown() {
    pool.shutdownNow();
  }

  @Test
  public void aThreadStartingWhileAnotherFinishesIsStillReported() throws Exception {
    PausingGauge gauge = new PausingGauge();
    Scope scope = mock(Scope.class);
    when(scope.gauge(MetricsType.WORKFLOW_ACTIVE_THREAD_COUNT)).thenReturn(gauge);
    ActiveThreadReportingExecutor executor = new ActiveThreadReportingExecutor(pool, scope);

    Future<?> finishing = executor.submit(() -> {});
    await(gauge.reportingZero);

    CountDownLatch running = new CountDownLatch(1);
    CountDownLatch finish = new CountDownLatch(1);
    Future<?> starting =
        executor.submit(
            () -> {
              running.countDown();
              await(finish);
            });
    await(running);
    gauge.resume.countDown();
    finishing.get(10, TimeUnit.SECONDS);

    assertEquals(1, gauge.value, 0);

    finish.countDown();
    starting.get(10, TimeUnit.SECONDS);
    assertEquals(0, gauge.value, 0);
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(10, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }
  }

  /** Holds the first report of zero until {@link #resume}, before it takes effect. */
  private static class PausingGauge implements Gauge {
    final CountDownLatch reportingZero = new CountDownLatch(1);
    final CountDownLatch resume = new CountDownLatch(1);
    volatile double value;

    @Override
    public void update(double newValue) {
      if (newValue == 0) {
        reportingZero.countDown();
        await(resume);
      }
      value = newValue;
    }
  }
}
