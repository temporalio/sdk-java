package io.temporal.internal.payload.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.google.protobuf.ByteString;
import com.uber.m3.tally.NoopScope;
import io.temporal.api.common.v1.Payload;
import io.temporal.common.CancellationToken;
import io.temporal.internal.common.AsyncSemaphore;
import io.temporal.internal.concurrent.structured.CancelSource;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.payload.storage.PayloadCache;
import io.temporal.payload.storage.StorageDriver;
import io.temporal.payload.storage.StorageDriverClaim;
import io.temporal.payload.storage.StorageDriverRetrieveContext;
import io.temporal.payload.storage.StorageDriverSelectContext;
import io.temporal.payload.storage.StorageDriverSelector;
import io.temporal.payload.storage.StorageDriverStoreContext;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import io.temporal.payload.storage.StorageDriverWorkflowInfo;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/** Tests external storage payload-list conversion. */
public class ExternalStoragePayloadTransformerTest {

  @Test
  public void storesAndRetrievesRoundTrip() throws Exception {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    ExternalStoragePayloadTransformer transformer = transformer(driver, 0);
    List<Payload> input = Arrays.asList(payload("a"), payload("b"));

    List<Payload> stored = transformer.store(input, null, CancellationToken.none(), limits()).get();

    assertEquals(2, stored.size());
    assertNotNull(ExternalStorageReferences.tryParseReference(stored.get(0)));
    assertNotNull(ExternalStorageReferences.tryParseReference(stored.get(1)));
    assertEquals(Collections.singletonList(2), driver.storeBatchSizes);
    assertEquals(
        input.get(0).getSerializedSize(), stored.get(0).getExternalPayloads(0).getSizeBytes());

    List<Payload> retrieved =
        transformer.retrieve(stored, CancellationToken.none(), limits()).get();
    assertEquals(input, retrieved);
    assertEquals(Collections.singletonList(2), driver.retrieveBatchSizes);
  }

  @Test
  public void aFailedStoreStillContributesItsSpan() {
    TestStorageDriver driver = TestStorageDriver.named("d1").failStores(1);
    ExternalStoragePayloadTransformer transformer = transformer(driver, 0);
    StorageOperationMetrics metrics = new StorageOperationMetrics();

    assertThrows(
        ExecutionException.class,
        () ->
            transformer
                .store(
                    Arrays.asList(payload("a"), payload("b")),
                    null,
                    CancellationToken.none(),
                    limits(),
                    metrics)
                .get());

    // The time was spent even though nothing was stored, so the span is recorded and the
    // counts stay at zero.
    assertTrue(metrics.getTotalDuration().toNanos() >= 0);
    assertEquals(Collections.singletonList("d1"), metrics.getDriverNames());
    assertEquals(0, metrics.getPayloadCount());
    assertEquals(0, metrics.getTotalSizeBytes());
  }

  @Test
  public void aFailedRetrieveStillContributesItsSpan() throws Exception {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    ExternalStoragePayloadTransformer transformer = transformer(driver, 0);
    List<Payload> stored =
        transformer
            .store(Arrays.asList(payload("a")), null, CancellationToken.none(), limits())
            .get();

    driver.failRetrieves(1);
    StorageOperationMetrics metrics = new StorageOperationMetrics();
    assertThrows(
        ExecutionException.class,
        () -> transformer.retrieve(stored, CancellationToken.none(), limits(), metrics).get());

    assertEquals(Collections.singletonList("d1"), metrics.getDriverNames());
    assertEquals(0, metrics.getPayloadCount());
    assertEquals(0, metrics.getTotalSizeBytes());
  }

  @Test
  public void aSuccessfulBatchRecordsWhatMoved() throws Exception {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    ExternalStoragePayloadTransformer transformer = transformer(driver, 0);
    StorageOperationMetrics metrics = new StorageOperationMetrics();
    List<Payload> input = Arrays.asList(payload("a"), payload("b"));

    transformer.store(input, null, CancellationToken.none(), limits(), metrics).get();

    assertEquals(2, metrics.getPayloadCount());
    assertEquals(
        input.get(0).getSerializedSize() + input.get(1).getSerializedSize(),
        metrics.getTotalSizeBytes());
  }

  @Test
  public void payloadBelowThresholdStaysInline() throws Exception {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    ExternalStoragePayloadTransformer transformer = transformer(driver, 100);
    Payload small = payload("x");
    Payload large = payload(repeat("y", 200));

    List<Payload> stored =
        transformer
            .store(Arrays.asList(small, large), null, CancellationToken.none(), limits())
            .get();

    assertNull(ExternalStorageReferences.tryParseReference(stored.get(0)));
    assertEquals(small, stored.get(0));
    assertNotNull(ExternalStorageReferences.tryParseReference(stored.get(1)));
    assertEquals(Collections.singletonList(1), driver.storeBatchSizes);
  }

  @Test
  public void selectorReturningNullKeepsInline() throws Exception {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    ExternalStoragePayloadTransformer transformer =
        ExternalStoragePayloadTransformer.fromOptions(
            ExternalStorage.newBuilder()
                .setDriver(driver)
                .setDriverSelector((context, payload) -> null)
                .setPayloadSizeThreshold(0)
                .build(),
            "default",
            PayloadCache.disabled(),
            new NoopScope());

    List<Payload> stored =
        transformer
            .store(
                Collections.singletonList(payload("a")), null, CancellationToken.none(), limits())
            .get();

    assertEquals(payload("a"), stored.get(0));
    assertTrue(driver.storeBatchSizes.isEmpty());
  }

  @Test
  public void multipleDriversBatchPerDriverAndPreserveOrder() throws Exception {
    TestStorageDriver d1 = TestStorageDriver.named("d1");
    TestStorageDriver d2 = TestStorageDriver.named("d2");
    Map<String, StorageDriver> byPrefix = new HashMap<>();
    byPrefix.put("1", d1);
    byPrefix.put("2", d2);
    StorageDriverSelector selector =
        (context, payload) -> byPrefix.get(payload.getData().toStringUtf8().substring(0, 1));
    ExternalStoragePayloadTransformer transformer =
        ExternalStoragePayloadTransformer.fromOptions(
            ExternalStorage.newBuilder()
                .setDrivers(Arrays.asList(d1, d2))
                .setDriverSelector(selector)
                .setPayloadSizeThreshold(0)
                .build(),
            "default",
            PayloadCache.disabled(),
            new NoopScope());
    List<Payload> input = Arrays.asList(payload("1-a"), payload("2-b"), payload("1-c"));

    List<Payload> stored = transformer.store(input, null, CancellationToken.none(), limits()).get();

    assertEquals(Collections.singletonList(2), d1.storeBatchSizes);
    assertEquals(Collections.singletonList(1), d2.storeBatchSizes);
    assertEquals(input, transformer.retrieve(stored, CancellationToken.none(), limits()).get());
  }

  @Test
  public void selectorReceivesSelectContextCarryingTheTarget() throws Exception {
    AtomicReference<StorageDriverSelectContext> seen = new AtomicReference<>();
    TestStorageDriver driver = TestStorageDriver.named("d1");
    StorageDriverSelector selector =
        (context, payload) -> {
          seen.set(context);
          return driver;
        };
    ExternalStoragePayloadTransformer transformer =
        ExternalStoragePayloadTransformer.fromOptions(
            ExternalStorage.newBuilder()
                .setDriver(driver)
                .setDriverSelector(selector)
                .setPayloadSizeThreshold(0)
                .build(),
            "default",
            PayloadCache.disabled(),
            new NoopScope());
    StorageDriverTargetInfo target =
        new StorageDriverWorkflowInfo("ns", "wf-id", "run-id", "MyWorkflow");

    transformer
        .store(Collections.singletonList(payload("a")), target, CancellationToken.none(), limits())
        .get();

    assertNotNull(seen.get());
    assertSame(target, seen.get().getTarget());
    assertEquals(Collections.singletonList(target), driver.targets);
  }

  @Test
  public void selectAndStoreContextsCarryTheNamespaceWithoutATarget() throws Exception {
    AtomicReference<StorageDriverSelectContext> selectContext = new AtomicReference<>();
    AtomicReference<StorageDriverStoreContext> storeContext = new AtomicReference<>();
    StorageDriver driver =
        new FakeDriver("d1") {
          @Override
          public CompletableFuture<List<StorageDriverClaim>> store(
              StorageDriverStoreContext context, List<Payload> payloads) {
            storeContext.set(context);
            return CompletableFuture.completedFuture(
                Collections.singletonList(
                    new StorageDriverClaim(Collections.singletonMap("k", "v"))));
          }
        };
    ExternalStoragePayloadTransformer transformer =
        ExternalStoragePayloadTransformer.fromOptions(
            ExternalStorage.newBuilder()
                .setDriver(driver)
                .setDriverSelector(
                    (context, payload) -> {
                      selectContext.set(context);
                      return driver;
                    })
                .setPayloadSizeThreshold(0)
                .build(),
            "my-namespace",
            PayloadCache.disabled(),
            new NoopScope());

    transformer
        .store(Collections.singletonList(payload("a")), null, CancellationToken.none(), limits())
        .get();

    assertNull(selectContext.get().getTarget());
    assertEquals("my-namespace", selectContext.get().getNamespace());
    assertNull(storeContext.get().getTarget());
    assertEquals("my-namespace", storeContext.get().getNamespace());
  }

  @Test
  public void arityMismatchFails() {
    StorageDriver driver =
        new FakeDriver("d1") {
          @Override
          public CompletableFuture<List<StorageDriverClaim>> store(
              StorageDriverStoreContext context, List<Payload> payloads) {
            return CompletableFuture.completedFuture(Collections.emptyList());
          }
        };
    ExternalStoragePayloadTransformer transformer = transformer(driver, 0);

    Throwable cause =
        causeOf(
            transformer.store(
                Collections.singletonList(payload("a")), null, CancellationToken.none(), limits()));
    assertTrue(cause instanceof ExternalStorageException);
    assertTrue(cause.getMessage().contains("returned 0 claims for 1 payloads"));
  }

  @Test
  public void nullClaimFromDriverFails() {
    StorageDriver driver =
        new FakeDriver("d1") {
          @Override
          public CompletableFuture<List<StorageDriverClaim>> store(
              StorageDriverStoreContext context, List<Payload> payloads) {
            return CompletableFuture.completedFuture(Collections.singletonList(null));
          }
        };
    ExternalStoragePayloadTransformer transformer = transformer(driver, 0);

    Throwable cause =
        causeOf(
            transformer.store(
                Collections.singletonList(payload("a")), null, CancellationToken.none(), limits()));
    assertTrue(cause instanceof ExternalStorageException);
    assertTrue(cause.getMessage().contains("returned a null claim at index 0"));
  }

  @Test
  public void nullPayloadFromDriverFails() {
    StorageDriver driver =
        new FakeDriver("d1") {
          @Override
          public CompletableFuture<List<Payload>> retrieve(
              StorageDriverRetrieveContext context, List<StorageDriverClaim> claims) {
            return CompletableFuture.completedFuture(Collections.singletonList(null));
          }
        };
    ExternalStoragePayloadTransformer transformer = transformer(driver, 0);
    Payload reference =
        ExternalStorageReferences.toReferencePayload(
            "d1", new StorageDriverClaim(Collections.singletonMap("key", "k")), 1L);

    Throwable cause =
        causeOf(
            transformer.retrieve(
                Collections.singletonList(reference), CancellationToken.none(), limits()));
    assertTrue(cause instanceof ExternalStorageException);
    assertTrue(cause.getMessage().contains("returned a null payload at index 0"));
  }

  @Test
  public void unknownDriverOnRetrieveFails() {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    ExternalStoragePayloadTransformer transformer = transformer(driver, 0);
    Payload reference =
        ExternalStorageReferences.toReferencePayload(
            "ghost", new StorageDriverClaim(Collections.singletonMap("key", "k")), 1L);

    Throwable cause =
        causeOf(
            transformer.retrieve(
                Collections.singletonList(reference), CancellationToken.none(), limits()));
    assertTrue(cause instanceof ExternalStorageException);
    assertTrue(cause.getMessage().contains("No storage driver registered with name 'ghost'"));
  }

  @Test
  public void selectorReturningUnregisteredDriverFails() {
    TestStorageDriver registered = TestStorageDriver.named("d1");
    TestStorageDriver stranger = TestStorageDriver.named("d2");
    ExternalStoragePayloadTransformer transformer =
        ExternalStoragePayloadTransformer.fromOptions(
            ExternalStorage.newBuilder()
                .setDriver(registered)
                .setDriverSelector((context, payload) -> stranger)
                .setPayloadSizeThreshold(0)
                .build(),
            "default",
            PayloadCache.disabled(),
            new NoopScope());

    Throwable cause =
        causeOf(
            transformer.store(
                Collections.singletonList(payload("a")), null, CancellationToken.none(), limits()));
    assertTrue(cause instanceof ExternalStorageException);
    assertTrue(cause.getMessage().contains("not registered"));
  }

  @Test
  public void selectorFailureIsAStorageFailure() {
    RuntimeException selectorError = new RuntimeException("no route");
    ExternalStoragePayloadTransformer transformer =
        transformerWithSelector(
            (context, payload) -> {
              throw selectorError;
            });

    Throwable cause =
        causeOf(
            transformer.store(
                Collections.singletonList(payload("a")), null, CancellationToken.none(), limits()));
    assertTrue(cause instanceof ExternalStorageException);
    assertEquals("Storage driver selector failed", cause.getMessage());
    assertSame(selectorError, cause.getCause());
  }

  @Test
  public void selectorCancellationIsNotAStorageFailure() {
    CancellationException cancelled = new CancellationException("stopping");
    ExternalStoragePayloadTransformer transformer =
        transformerWithSelector(
            (context, payload) -> {
              throw cancelled;
            });

    CompletableFuture<List<Payload>> result =
        transformer.store(
            Collections.singletonList(payload("a")), null, CancellationToken.none(), limits());
    assertThrows(CancellationException.class, result::get);
    // From JDK 23, get() throws a new CancellationException that has the original as its cause.
    assertSame(cancelled, result.handle((payloads, failure) -> failure).join());
  }

  @Test
  public void driverFailuresAreStorageFailures() {
    RuntimeException storeError = new RuntimeException("store boom");
    RuntimeException retrieveError = new RuntimeException("retrieve boom");
    StorageDriver failing =
        new FakeDriver("d1") {
          @Override
          public CompletableFuture<List<StorageDriverClaim>> store(
              StorageDriverStoreContext context, List<Payload> payloads) {
            return failedFuture(storeError);
          }

          @Override
          public CompletableFuture<List<Payload>> retrieve(
              StorageDriverRetrieveContext context, List<StorageDriverClaim> claims) {
            throw retrieveError;
          }
        };
    ExternalStoragePayloadTransformer transformer = transformer(failing, 0);
    Payload reference =
        ExternalStorageReferences.toReferencePayload(
            "d1", new StorageDriverClaim(Collections.singletonMap("key", "k")), 1L);

    Throwable stored =
        causeOf(
            transformer.store(
                Collections.singletonList(payload("a")), null, CancellationToken.none(), limits()));
    assertTrue(stored instanceof ExternalStorageException);
    assertEquals("External storage store failed", stored.getMessage());
    assertSame(storeError, stored.getCause());

    Throwable retrieved =
        causeOf(
            transformer.retrieve(
                Collections.singletonList(reference), CancellationToken.none(), limits()));
    assertTrue(retrieved instanceof ExternalStorageException);
    assertEquals("External storage retrieve failed", retrieved.getMessage());
    assertSame(retrieveError, retrieved.getCause());
  }

  @Test
  public void firstErrorRequestsCancellationOfOutstandingDriverCalls() {
    CompletableFuture<List<StorageDriverClaim>> inFlight = new CompletableFuture<>();
    CompletableFuture<List<StorageDriverClaim>> failing = new CompletableFuture<>();
    AtomicBoolean cancellationRequested = new AtomicBoolean(false);
    StorageDriver slow =
        new FakeDriver("d1") {
          @Override
          public CompletableFuture<List<StorageDriverClaim>> store(
              StorageDriverStoreContext context, List<Payload> payloads) {
            context.getCancellationToken().onCancel(() -> cancellationRequested.set(true));
            return inFlight;
          }
        };
    StorageDriver doomed = controlledStore("d2", failing);
    Map<String, StorageDriver> byPrefix = new HashMap<>();
    byPrefix.put("1", slow);
    byPrefix.put("2", doomed);
    ExternalStoragePayloadTransformer transformer =
        ExternalStoragePayloadTransformer.fromOptions(
            ExternalStorage.newBuilder()
                .setDrivers(Arrays.asList(slow, doomed))
                .setDriverSelector(
                    (context, payload) ->
                        byPrefix.get(payload.getData().toStringUtf8().substring(0, 1)))
                .setPayloadSizeThreshold(0)
                .build(),
            "default",
            PayloadCache.disabled(),
            new NoopScope());

    CompletableFuture<List<Payload>> result =
        transformer.store(
            Arrays.asList(payload("1-a"), payload("2-b")),
            null,
            CancellationToken.none(),
            limits());
    assertFalse(result.isDone());

    failing.completeExceptionally(new RuntimeException("boom"));

    assertTrue(result.isCompletedExceptionally());
    assertTrue(cancellationRequested.get());
    assertTrue(inFlight.isCancelled());
  }

  @Test
  public void callerCancellationRequestsCancellationOfInFlightStore() {
    CompletableFuture<List<StorageDriverClaim>> inFlight = new CompletableFuture<>();
    AtomicBoolean cancellationRequested = new AtomicBoolean(false);
    StorageDriver slow =
        new FakeDriver("d1") {
          @Override
          public CompletableFuture<List<StorageDriverClaim>> store(
              StorageDriverStoreContext context, List<Payload> payloads) {
            context.getCancellationToken().onCancel(() -> cancellationRequested.set(true));
            return inFlight;
          }
        };
    CancelSource<CancellationException> caller = new CancelSource<>(CancellationException::new);

    CompletableFuture<List<Payload>> result =
        transformer(slow, 0)
            .store(Collections.singletonList(payload("a")), null, caller.token(), limits());
    assertFalse(result.isDone());

    caller.cancel();

    assertTrue(cancellationRequested.get());
    assertTrue(inFlight.isCancelled());
    assertTrue(result.isCompletedExceptionally());
    assertThrows(CancellationException.class, result::get);
  }

  @Test
  public void callerCancellationRequestsCancellationOfInFlightRetrieve() {
    CompletableFuture<List<Payload>> inFlight = new CompletableFuture<>();
    AtomicBoolean cancellationRequested = new AtomicBoolean(false);
    StorageDriver slow =
        new FakeDriver("d1") {
          @Override
          public CompletableFuture<List<Payload>> retrieve(
              StorageDriverRetrieveContext context, List<StorageDriverClaim> claims) {
            context.getCancellationToken().onCancel(() -> cancellationRequested.set(true));
            return inFlight;
          }
        };
    CancelSource<CancellationException> caller = new CancelSource<>(CancellationException::new);
    Payload reference =
        ExternalStorageReferences.toReferencePayload(
            "d1", new StorageDriverClaim(Collections.singletonMap("key", "k")), 1L);

    CompletableFuture<List<Payload>> result =
        transformer(slow, 0)
            .retrieve(Collections.singletonList(reference), caller.token(), limits());
    assertFalse(result.isDone());

    caller.cancel();

    assertTrue(cancellationRequested.get());
    assertTrue(inFlight.isCancelled());
    assertTrue(result.isCompletedExceptionally());
    assertThrows(CancellationException.class, result::get);
  }

  @Test
  public void selectorObservesCallerCancellationToken() {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    CancelSource<CancellationException> caller = new CancelSource<>(CancellationException::new);
    AtomicReference<CancellationToken<CancellationException>> observed = new AtomicReference<>();
    ExternalStoragePayloadTransformer transformer =
        ExternalStoragePayloadTransformer.fromOptions(
            ExternalStorage.newBuilder()
                .setDriver(driver)
                .setDriverSelector(
                    (context, payload) -> {
                      observed.set(context.getCancellationToken());
                      return driver;
                    })
                .setPayloadSizeThreshold(0)
                .build(),
            "default",
            PayloadCache.disabled(),
            new NoopScope());

    transformer.store(Collections.singletonList(payload("a")), null, caller.token(), limits());

    assertSame(caller.token(), observed.get());
  }

  private static ExternalStoragePayloadTransformer transformerWithSelector(
      StorageDriverSelector selector) {
    return ExternalStoragePayloadTransformer.fromOptions(
        ExternalStorage.newBuilder()
            .setDriver(TestStorageDriver.named("d1"))
            .setDriverSelector(selector)
            .setPayloadSizeThreshold(0)
            .build(),
        "default",
        PayloadCache.disabled(),
        new NoopScope());
  }

  private static <T> CompletableFuture<T> failedFuture(Throwable error) {
    CompletableFuture<T> future = new CompletableFuture<>();
    future.completeExceptionally(error);
    return future;
  }

  private static ExternalStoragePayloadTransformer transformer(
      StorageDriver driver, int threshold) {
    return ExternalStoragePayloadTransformer.fromOptions(
        ExternalStorage.newBuilder().setDriver(driver).setPayloadSizeThreshold(threshold).build(),
        "default",
        PayloadCache.disabled(),
        new NoopScope());
  }

  private static Payload payload(String data) {
    return Payload.newBuilder().setData(ByteString.copyFromUtf8(data)).build();
  }

  private static String repeat(String s, int n) {
    StringBuilder sb = new StringBuilder(s.length() * n);
    for (int i = 0; i < n; i++) {
      sb.append(s);
    }
    return sb.toString();
  }

  private static Throwable causeOf(CompletableFuture<?> future) {
    try {
      future.get();
      fail("expected failure");
      return null;
    } catch (ExecutionException e) {
      return e.getCause();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RuntimeException(e);
    }
  }

  private static StorageDriver controlledStore(
      String name, CompletableFuture<List<StorageDriverClaim>> future) {
    return new FakeDriver(name) {
      @Override
      public CompletableFuture<List<StorageDriverClaim>> store(
          StorageDriverStoreContext context, List<Payload> payloads) {
        return future;
      }
    };
  }

  private static class FakeDriver implements StorageDriver {
    private final String name;

    FakeDriver(String name) {
      this.name = name;
    }

    @Override
    public String getName() {
      return name;
    }

    @Override
    public String getType() {
      return "test.fake";
    }

    @Override
    public CompletableFuture<List<StorageDriverClaim>> store(
        StorageDriverStoreContext context, List<Payload> payloads) {
      throw new UnsupportedOperationException();
    }

    @Override
    public CompletableFuture<List<Payload>> retrieve(
        StorageDriverRetrieveContext context, List<StorageDriverClaim> claims) {
      throw new UnsupportedOperationException();
    }
  }

  /** A fresh per-message limit, generous enough not to bound these tests. */
  private static MessageStorageLimits limits() {
    return new MessageStorageLimits(64, new AsyncSemaphore(64));
  }
}
