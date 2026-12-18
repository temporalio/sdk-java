package io.temporal.payload.storage.gcsdriver;

import static org.junit.Assert.*;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import io.temporal.api.common.v1.Payload;
import io.temporal.common.CancellationToken;
import io.temporal.payload.storage.StorageDriverActivityInfo;
import io.temporal.payload.storage.StorageDriverClaim;
import io.temporal.payload.storage.StorageDriverRetrieveContext;
import io.temporal.payload.storage.StorageDriverStoreContext;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import io.temporal.payload.storage.StorageDriverWorkflowInfo;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class GcsStorageDriverTest {
  private static final StorageDriverStoreContext STORE_CONTEXT = () -> null;
  private static final StorageDriverRetrieveContext RETRIEVE_CONTEXT =
      new StorageDriverRetrieveContext() {};
  private static final String HELLO_HASH =
      "02c64c4d9ab7bb8b5007525541131a945744d299fe58b5f02ae02a3fd659fdf1";

  @Test
  public void defaultsAndCustomName() {
    assertEquals("gcp.gcsdriver", driver(new InMemoryClient()).getName());
    assertEquals("gcp.gcsdriver", driver(new InMemoryClient()).getType());
    GcsStorageDriver custom = builder(new InMemoryClient()).setName("archive").build();
    assertEquals("archive", custom.getName());
    assertEquals("gcp.gcsdriver", custom.getType());
  }

  @Test
  public void requiresClientAndBucket() {
    assertThrows(
        IllegalStateException.class, () -> GcsStorageDriver.newBuilder().setBucket("b").build());
    assertThrows(
        IllegalStateException.class,
        () -> GcsStorageDriver.newBuilder().setClient(new InMemoryClient()).build());
  }

  @Test
  public void rejectsNullConfiguration() {
    assertThrows(NullPointerException.class, () -> GcsStorageDriver.newBuilder().setClient(null));
    assertThrows(NullPointerException.class, () -> GcsStorageDriver.newBuilder().setBucket(null));
    assertThrows(
        NullPointerException.class, () -> GcsStorageDriver.newBuilder().setBucketResolver(null));
    assertThrows(NullPointerException.class, () -> GcsStorageDriver.newBuilder().setName(null));
  }

  @Test
  public void rejectsEmptyBucketAndName() {
    assertThrows(IllegalArgumentException.class, () -> GcsStorageDriver.newBuilder().setBucket(""));
    assertThrows(IllegalArgumentException.class, () -> GcsStorageDriver.newBuilder().setName(""));
  }

  @Test
  public void requiresPositiveUploadLimit() {
    for (int limit : new int[] {0, -1}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> GcsStorageDriver.newBuilder().setMaxPayloadSize(limit));
    }
  }

  @Test
  public void bucketResolverChoosesBucketPerPayload() {
    InMemoryClient client = new InMemoryClient();
    List<StorageDriverStoreContext> contexts = new ArrayList<>();
    GcsStorageDriver driver =
        GcsStorageDriver.newBuilder()
            .setClient(client)
            .setBucketResolver(
                (context, payload) -> {
                  contexts.add(context);
                  return "bucket-" + payload.getData().toStringUtf8();
                })
            .build();
    List<StorageDriverClaim> claims =
        driver.store(STORE_CONTEXT, Arrays.asList(payload("a"), payload("b"))).join();
    assertEquals("bucket-a", claims.get(0).getClaimData().get("bucket"));
    assertEquals("bucket-b", claims.get(1).getClaimData().get("bucket"));
    assertTrue(client.objects.containsKey("bucket-a/" + objectName(claims.get(0))));
    assertTrue(client.objects.containsKey("bucket-b/" + objectName(claims.get(1))));
    assertEquals(Arrays.asList(STORE_CONTEXT, STORE_CONTEXT), contexts);
    assertEquals(
        Arrays.asList(payload("a"), payload("b")),
        driver.retrieve(RETRIEVE_CONTEXT, claims).join());
  }

  @Test
  public void lastBucketSettingWins() {
    InMemoryClient client = new InMemoryClient();
    GcsStorageDriver fixedLast =
        builder(client)
            .setBucketResolver((context, payload) -> "resolved")
            .setBucket("fixed")
            .build();
    GcsStorageDriver resolverLast =
        builder(client).setBucketResolver((context, payload) -> "resolved").build();
    assertEquals("fixed", store(fixedLast, payload("x")).get(0).getClaimData().get("bucket"));
    assertEquals("resolved", store(resolverLast, payload("x")).get(0).getClaimData().get("bucket"));
  }

  @Test
  public void bucketResolverFailuresStartNoRequests() {
    RuntimeException cause = new RuntimeException("no bucket");
    InMemoryClient client = new InMemoryClient();
    CompletionException thrown =
        assertThrows(
            CompletionException.class,
            () ->
                builder(client)
                    .setBucketResolver(
                        (context, payload) -> {
                          throw cause;
                        })
                    .build()
                    .store(STORE_CONTEXT, Collections.singletonList(payload("x")))
                    .join());
    assertSame(cause, thrown.getCause());
    for (String invalid : new String[] {null, ""}) {
      assertTrue(
          failure(
                  builder(client)
                      .setBucketResolver((context, payload) -> invalid)
                      .build()
                      .store(STORE_CONTEXT, Collections.singletonList(payload("x"))))
              .getMessage()
              .contains("empty bucket"));
    }
    assertEquals(0, client.existsAttempts.get());
    assertEquals(0, client.putAttempts.get());
  }

  @Test
  public void storesCompletePayloadAndCanonicalClaim() {
    InMemoryClient client = new InMemoryClient();
    Payload payload = Payload.newBuilder().setData(ByteString.copyFromUtf8("hello")).build();
    StorageDriverClaim claim = store(driver(client), payload).get(0);
    assertEquals(canonicalClaim().getClaimData(), claim.getClaimData());
    assertArrayEquals(
        payload.toByteArray(), client.objects.get("test-bucket/" + objectName(claim)));
    assertEquals(1, client.existsAttempts.get());
    assertEquals(1, client.putAttempts.get());
  }

  @Test
  public void roundTripsDataAndAllMetadata() {
    GcsStorageDriver driver = driver(new InMemoryClient());
    Payload original =
        payload("日本語 data").toBuilder()
            .putMetadata("custom", ByteString.copyFrom(new byte[] {0, 1, -1}))
            .build();
    assertEquals(
        Collections.singletonList(original),
        driver.retrieve(RETRIEVE_CONTEXT, store(driver, original)).join());
  }

  @Test
  public void emptyBatchesMakeNoRequests() {
    InMemoryClient client = new InMemoryClient();
    GcsStorageDriver driver = driver(client);
    assertEquals(
        Collections.emptyList(), driver.store(STORE_CONTEXT, Collections.emptyList()).join());
    assertEquals(
        Collections.emptyList(), driver.retrieve(RETRIEVE_CONTEXT, Collections.emptyList()).join());
    assertEquals(0, client.existsAttempts.get());
    assertEquals(0, client.putAttempts.get());
    assertEquals(0, client.getAttempts.get());
  }

  @Test
  public void repeatedStoresReuseExistingObjectWithoutUploading() {
    InMemoryClient client = new InMemoryClient();
    GcsStorageDriver driver = driver(client);
    Payload payload = payload("duplicate");
    List<StorageDriverClaim> first = store(driver, payload);
    assertEquals(first, store(driver, payload));
    assertEquals(2, client.existsAttempts.get());
    assertEquals(1, client.putAttempts.get());
  }

  @Test
  public void existingObjectFromAnotherWriterIsNotUploaded() {
    InMemoryClient client = new InMemoryClient();
    Payload hello = Payload.newBuilder().setData(ByteString.copyFromUtf8("hello")).build();
    client.objects.put("test-bucket/" + objectName(canonicalClaim()), new byte[] {1});
    assertEquals(canonicalClaim(), store(driver(client), hello).get(0));
    assertEquals(0, client.putAttempts.get());
  }

  @Test
  public void existenceCheckFailureKeepsContextAndSkipsUpload() {
    for (boolean synchronous : new boolean[] {false, true}) {
      RuntimeException cause = new RuntimeException("access denied");
      InMemoryClient client =
          new InMemoryClient() {
            @Override
            public CompletableFuture<Boolean> objectExists(String bucket, String name) {
              if (synchronous) {
                throw cause;
              }
              return CompletableFutures.failedFuture(new CompletionException(cause));
            }
          };
      GcsStorageException error =
          failure(driver(client).store(STORE_CONTEXT, Collections.singletonList(payload("x"))));
      assertTrue(
          error.getMessage(),
          error
              .getMessage()
              .startsWith(
                  "existence check failed [bucket=test-bucket, object_name=v0/ns/null/d/sha256/"));
      assertSame(cause, error.getCause());
      assertEquals(0, client.putAttempts.get());
    }
  }

  @Test
  public void validatesSerializedSizeIncludingMetadataBeforeAnyUpload() {
    InMemoryClient client = new InMemoryClient();
    Payload small = payload("small");
    Payload large =
        small.toBuilder().putMetadata("extra", ByteString.copyFromUtf8("large metadata")).build();
    GcsStorageDriver driver = builder(client).setMaxPayloadSize(small.getSerializedSize()).build();
    assertTrue(
        failure(driver.store(STORE_CONTEXT, Arrays.asList(small, large)))
            .getMessage()
            .contains("exceeds maximum " + small.getSerializedSize()));
    assertEquals(0, client.existsAttempts.get());
    assertEquals(0, client.putAttempts.get());
    assertEquals(1, store(driver, small).size());
  }

  @Test
  public void uploadsUnderANameOverTheLimit() {
    InMemoryClient client = new InMemoryClient();
    String namespace = String.join("", Collections.nCopies(400, "日"));
    StorageDriverStoreContext context =
        () -> new StorageDriverWorkflowInfo(namespace, "id", "run", "type");
    StorageDriverClaim claim =
        driver(client).store(context, Collections.singletonList(payload("x"))).join().get(0);
    assertEquals(
        "v0/ns/" + namespace + "/d/sha256/" + claim.getClaimData().get("hash_value"),
        objectName(claim));
    assertEquals(1, client.putAttempts.get());
  }

  @Test
  public void identicalPayloadsInDifferentTargetsHaveDifferentNames() {
    GcsStorageDriver driver = driver(new InMemoryClient());
    Payload payload = payload("same");
    String workflowName =
        objectName(
            driver
                .store(
                    () -> new StorageDriverWorkflowInfo("ns", "id", "run", "wf"),
                    Collections.singletonList(payload))
                .join()
                .get(0));
    String activityName =
        objectName(
            driver
                .store(
                    () -> new StorageDriverActivityInfo("ns", "id", "run", "act"),
                    Collections.singletonList(payload))
                .join()
                .get(0));
    assertTrue(workflowName.startsWith("v0/ns/ns/wt/wf/wi/id/ri/run/"));
    assertTrue(activityName.startsWith("v0/ns/ns/at/act/ai/id/ri/run/"));
    assertNotEquals(workflowName, activityName);
  }

  @Test
  public void storeWithoutTargetUsesContextNamespace() {
    StorageDriverClaim claim =
        driver(new InMemoryClient())
            .store(storeContext(null, "my/ns"), Collections.singletonList(payload("p")))
            .join()
            .get(0);
    assertEquals(
        "v0/ns/my%2Fns/d/sha256/" + claim.getClaimData().get("hash_value"), objectName(claim));
  }

  @Test
  public void storeTargetNamespaceOverridesContextNamespace() {
    StorageDriverClaim claim =
        driver(new InMemoryClient())
            .store(
                storeContext(
                    new StorageDriverWorkflowInfo("target-ns", "id", "run", "wf"), "other"),
                Collections.singletonList(payload("p")))
            .join()
            .get(0);
    assertTrue(objectName(claim), objectName(claim).startsWith("v0/ns/target-ns/wt/"));
  }

  @Test
  public void outOfOrderUploadsPreserveClaimOrder() {
    ControlledClient client = new ControlledClient();
    List<Payload> inputs = Arrays.asList(payload("a"), payload("b"), payload("c"));
    CompletableFuture<List<StorageDriverClaim>> batch = driver(client).store(STORE_CONTEXT, inputs);
    client.uploads.get(2).complete(null);
    client.uploads.get(0).complete(null);
    assertFalse(batch.isDone());
    client.uploads.get(1).complete(null);
    for (int i = 0; i < inputs.size(); i++) {
      assertEquals(
          PayloadHasher.sha256Hex(inputs.get(i).toByteArray()),
          batch.join().get(i).getClaimData().get("hash_value"));
    }
  }

  @Test
  public void outOfOrderDownloadsPreservePayloadOrder() {
    List<Payload> inputs = Arrays.asList(payload("a"), payload("b"), payload("c"));
    List<StorageDriverClaim> claims =
        driver(new InMemoryClient()).store(STORE_CONTEXT, inputs).join();
    ControlledClient client = new ControlledClient();
    CompletableFuture<List<Payload>> batch = driver(client).retrieve(RETRIEVE_CONTEXT, claims);
    client.downloads.get(2).complete(inputs.get(2).toByteArray());
    client.downloads.get(1).complete(inputs.get(1).toByteArray());
    assertFalse(batch.isDone());
    client.downloads.get(0).complete(inputs.get(0).toByteArray());
    assertEquals(inputs, batch.join());
  }

  @Test
  public void canonicalClaimsReadOriginalBucketAndIgnoreUnknownFields() {
    InMemoryClient client = new InMemoryClient();
    Payload hello = Payload.newBuilder().setData(ByteString.copyFromUtf8("hello")).build();
    client.objects.put("test-bucket/" + objectName(canonicalClaim()), hello.toByteArray());
    GcsStorageDriver driver = builder(client).setBucket("new-upload-bucket").build();
    Map<String, String> data = new HashMap<>(canonicalClaim().getClaimData());
    data.put("future_field", "ignored");
    assertEquals(
        Collections.singletonList(hello),
        driver
            .retrieve(RETRIEVE_CONTEXT, Collections.singletonList(new StorageDriverClaim(data)))
            .join());
  }

  @Test
  public void validatesEveryRequiredClaimFieldBeforeDownloading() {
    InMemoryClient client = new InMemoryClient();
    for (String field : new String[] {"bucket", "object_name", "hash_algorithm", "hash_value"}) {
      for (String invalid : new String[] {null, ""}) {
        Map<String, String> data = new HashMap<>(canonicalClaim().getClaimData());
        if (invalid == null) {
          data.remove(field);
        } else {
          data.put(field, invalid);
        }
        GcsStorageException error =
            failure(
                driver(client)
                    .retrieve(
                        RETRIEVE_CONTEXT,
                        Arrays.asList(canonicalClaim(), new StorageDriverClaim(data))));
        assertTrue(error.getMessage(), error.getMessage().contains(field));
      }
    }
    assertEquals(0, client.getAttempts.get());
  }

  @Test
  public void requiresCanonicalObjectName() {
    InMemoryClient client = new InMemoryClient();
    Map<String, String> data = new HashMap<>(canonicalClaim().getClaimData());
    data.put("key", data.remove("object_name"));
    assertTrue(
        failure(
                driver(client)
                    .retrieve(
                        RETRIEVE_CONTEXT, Collections.singletonList(new StorageDriverClaim(data))))
            .getMessage()
            .contains("object_name"));
    assertEquals(0, client.getAttempts.get());
  }

  @Test
  public void rejectsUnsupportedAlgorithmAndMalformedHashBeforeDownloading() {
    InMemoryClient client = new InMemoryClient();
    for (String[] entry :
        new String[][] {
          {"hash_algorithm", "md5"},
          {"hash_value", "xyz"},
          {"hash_value", HELLO_HASH.toUpperCase(java.util.Locale.ROOT)}
        }) {
      Map<String, String> data = new HashMap<>(canonicalClaim().getClaimData());
      data.put(entry[0], entry[1]);
      failure(
          driver(client)
              .retrieve(
                  RETRIEVE_CONTEXT, Arrays.asList(canonicalClaim(), new StorageDriverClaim(data))));
    }
    assertEquals(0, client.getAttempts.get());
  }

  @Test
  public void corruptedBytesFailIntegrityCheckBeforeProtobufParsing() {
    InMemoryClient client = new InMemoryClient();
    client.objects.put("test-bucket/" + objectName(canonicalClaim()), new byte[] {(byte) 0xff});
    GcsStorageException error =
        failure(
            driver(client).retrieve(RETRIEVE_CONTEXT, Collections.singletonList(canonicalClaim())));
    assertTrue(
        error.getMessage(),
        error
            .getMessage()
            .startsWith(
                "integrity check failed [bucket=test-bucket, object_name=v0/ns/null/d/sha256/"));
    assertFalse(
        error.getMessage(),
        error.getMessage().contains(PayloadHasher.sha256Hex(new byte[] {(byte) 0xff})));
    assertNull(error.getCause());
  }

  @Test
  public void invalidProtobufWithValidChecksumFailsParsing() {
    InMemoryClient client = new InMemoryClient();
    byte[] invalid = {(byte) 0xff};
    client.objects.put("test-bucket/invalid", invalid);
    Map<String, String> data = new HashMap<>(canonicalClaim().getClaimData());
    data.put("object_name", "invalid");
    data.put("hash_value", PayloadHasher.sha256Hex(invalid));
    GcsStorageException error =
        failure(
            driver(client)
                .retrieve(
                    RETRIEVE_CONTEXT, Collections.singletonList(new StorageDriverClaim(data))));
    assertTrue(error.getMessage(), error.getMessage().contains("unmarshal payload"));
    assertTrue(error.getCause() instanceof InvalidProtocolBufferException);
  }

  @Test
  public void missingObjectIsAnErrorWithLocation() {
    GcsStorageException error =
        failure(
            driver(new InMemoryClient())
                .retrieve(RETRIEVE_CONTEXT, Collections.singletonList(canonicalClaim())));
    assertTrue(
        error.getMessage(),
        error.getMessage().contains("download failed [bucket=test-bucket, object_name="));
    assertEquals("not found", error.getCause().getMessage());
  }

  @Test
  public void providerFailuresKeepContextAndOriginalCause() {
    for (boolean synchronous : new boolean[] {false, true}) {
      RuntimeException cause = new RuntimeException("access denied");
      InMemoryClient client =
          new InMemoryClient() {
            @Override
            public CompletableFuture<Void> putObjectIfAbsent(
                String bucket, String name, byte[] bytes) {
              if (synchronous) {
                throw cause;
              }
              return CompletableFutures.failedFuture(new CompletionException(cause));
            }

            @Override
            public CompletableFuture<byte[]> getObject(String bucket, String name) {
              if (synchronous) {
                throw cause;
              }
              return CompletableFutures.failedFuture(new CompletionException(cause));
            }
          };
      GcsStorageException upload =
          failure(driver(client).store(STORE_CONTEXT, Collections.singletonList(payload("x"))));
      GcsStorageException download =
          failure(
              driver(client)
                  .retrieve(RETRIEVE_CONTEXT, Collections.singletonList(canonicalClaim())));
      assertTrue(upload.getMessage().contains("upload failed [bucket=test-bucket, object_name="));
      assertTrue(
          download.getMessage().contains("download failed [bucket=test-bucket, object_name="));
      assertSame(cause, upload.getCause());
      assertSame(cause, download.getCause());
    }
  }

  @Test
  public void requestFailuresIncludeClientDescription() {
    RuntimeException cause = new RuntimeException("access denied");
    InMemoryClient client =
        new InMemoryClient() {
          @Override
          public CompletableFuture<Boolean> objectExists(String bucket, String name) {
            return existenceFails
                ? CompletableFutures.failedFuture(cause)
                : super.objectExists(bucket, name);
          }

          @Override
          public Map<String, String> describe() {
            return Collections.singletonMap("client_project_id", "my-project");
          }
        };
    client.existenceFails = true;
    assertTrue(
        failure(driver(client).store(STORE_CONTEXT, Collections.singletonList(payload("x"))))
            .getMessage()
            .endsWith(", client_project_id=my-project]: access denied"));
    client.existenceFails = false;
    client.putError = cause;
    assertTrue(
        failure(driver(client).store(STORE_CONTEXT, Collections.singletonList(payload("x"))))
            .getMessage()
            .endsWith(", client_project_id=my-project]: access denied"));
    assertTrue(
        failure(
                driver(client)
                    .retrieve(RETRIEVE_CONTEXT, Collections.singletonList(canonicalClaim())))
            .getMessage()
            .endsWith(", client_project_id=my-project]: not found"));
  }

  @Test(timeout = 5000)
  public void uploadStartFailuresFailTheStoreInsteadOfHanging() {
    OutOfMemoryError error = new OutOfMemoryError("unable to create native thread");
    for (boolean returnNull : new boolean[] {false, true}) {
      TestToken token = new TestToken();
      ControlledClient client =
          new ControlledClient() {
            @Override
            public CompletableFuture<Void> putObjectIfAbsent(
                String bucket, String name, byte[] data) {
              if (returnNull) {
                return null;
              }
              throw error;
            }
          };
      client.holdExistenceChecks = true;
      CompletableFuture<List<StorageDriverClaim>> store =
          driver(client).store(storeContext(token), Collections.singletonList(payload("x")));
      client.existenceChecks.get(0).complete(false);
      GcsStorageException failure = failure(store);
      assertTrue(failure.getMessage(), failure.getMessage().startsWith("upload failed [bucket="));
      if (returnNull) {
        assertTrue(
            failure.getMessage(), failure.getMessage().endsWith("client returned a null future"));
      } else {
        assertSame(error, failure.getCause());
      }
      assertNull(token.callback);
    }
  }

  @Test(timeout = 5000)
  public void nullExistenceFutureFailsTheStore() {
    InMemoryClient client =
        new InMemoryClient() {
          @Override
          public CompletableFuture<Boolean> objectExists(String bucket, String name) {
            return null;
          }
        };
    GcsStorageException failure =
        failure(driver(client).store(STORE_CONTEXT, Collections.singletonList(payload("x"))));
    assertTrue(failure.getMessage(), failure.getMessage().startsWith("existence check failed"));
    assertEquals(0, client.putAttempts.get());
  }

  @Test
  public void causesWithoutMessagesAreNamedInFailureMessages() {
    InMemoryClient client = new InMemoryClient();
    client.putError = new RuntimeException((String) null);
    assertTrue(
        failure(driver(client).store(STORE_CONTEXT, Collections.singletonList(payload("x"))))
            .getMessage()
            .endsWith("]: java.lang.RuntimeException"));
  }

  @Test
  public void describeFailuresFailTheFutureAndEmptyBatchesSkipDescribe() {
    RuntimeException cause = new IllegalStateException("describe failed");
    AtomicInteger describeCalls = new AtomicInteger();
    InMemoryClient client =
        new InMemoryClient() {
          @Override
          public Map<String, String> describe() {
            describeCalls.incrementAndGet();
            throw cause;
          }
        };
    GcsStorageDriver driver = driver(client);
    assertEquals(
        Collections.emptyList(), driver.store(STORE_CONTEXT, Collections.emptyList()).join());
    assertEquals(
        Collections.emptyList(), driver.retrieve(RETRIEVE_CONTEXT, Collections.emptyList()).join());
    assertEquals(0, describeCalls.get());
    CompletableFuture<?> store =
        driver.store(STORE_CONTEXT, Collections.singletonList(payload("x")));
    CompletableFuture<?> retrieve =
        driver.retrieve(RETRIEVE_CONTEXT, Collections.singletonList(canonicalClaim()));
    assertSame(cause, assertThrows(CompletionException.class, store::join).getCause());
    assertSame(cause, assertThrows(CompletionException.class, retrieve::join).getCause());
    assertEquals(0, client.existsAttempts.get());
    assertEquals(0, client.getAttempts.get());
  }

  @Test
  public void uploadFailureCancelsPendingUploads() {
    ControlledClient client = new ControlledClient();
    CompletableFuture<?> batch =
        driver(client).store(STORE_CONTEXT, Arrays.asList(payload("a"), payload("b")));
    RuntimeException cause = new RuntimeException("boom");
    client.uploads.get(1).completeExceptionally(cause);
    assertSame(cause, failure(batch).getCause());
    assertTrue(client.uploads.get(0).isCancelled());
  }

  @Test
  public void downloadFailureCancelsPendingDownloads() {
    ControlledClient client = new ControlledClient();
    CompletableFuture<?> batch =
        driver(client)
            .retrieve(RETRIEVE_CONTEXT, Arrays.asList(canonicalClaim(), canonicalClaim()));
    RuntimeException cause = new RuntimeException("boom");
    client.downloads.get(0).completeExceptionally(cause);
    assertSame(cause, failure(batch).getCause());
    assertTrue(client.downloads.get(1).isCancelled());
  }

  @Test
  public void synchronousFailureStopsLaunchingRequests() {
    InMemoryClient client = new InMemoryClient();
    client.putError = new RuntimeException("boom");
    failure(driver(client).store(STORE_CONTEXT, Arrays.asList(payload("a"), payload("b"))));
    assertEquals(1, client.putAttempts.get());
  }

  @Test
  public void cancellingDuringExistenceCheckCancelsItAndSkipsUpload() {
    ControlledClient client = new ControlledClient();
    client.holdExistenceChecks = true;
    CompletableFuture<?> upload =
        driver(client).store(STORE_CONTEXT, Collections.singletonList(payload("a")));
    upload.cancel(true);
    assertTrue(client.existenceChecks.get(0).isCancelled());
    assertTrue(client.uploads.isEmpty());
  }

  @Test
  public void cancellationReachesUploadStartedAfterExistenceCheck() {
    ControlledClient client = new ControlledClient();
    client.holdExistenceChecks = true;
    CompletableFuture<?> upload =
        driver(client).store(STORE_CONTEXT, Collections.singletonList(payload("a")));
    client.existenceChecks.get(0).complete(false);
    assertEquals(1, client.uploads.size());
    upload.cancel(true);
    assertTrue(client.uploads.get(0).isCancelled());
  }

  @Test
  public void cancellationWhileUploadStartsCancelsTheUpload() {
    CompletableFuture<Void> pending = new CompletableFuture<>();
    List<CompletableFuture<?>> batch = new ArrayList<>();
    ControlledClient client =
        new ControlledClient() {
          @Override
          public CompletableFuture<Void> putObjectIfAbsent(
              String bucket, String name, byte[] data) {
            batch.get(0).cancel(true);
            return pending;
          }
        };
    client.holdExistenceChecks = true;
    batch.add(driver(client).store(STORE_CONTEXT, Collections.singletonList(payload("a"))));
    client.existenceChecks.get(0).complete(false);
    assertTrue(batch.get(0).isCancelled());
    assertTrue(pending.isCancelled());
  }

  @Test
  public void cancellingBatchFutureCancelsProviderFutures() {
    ControlledClient client = new ControlledClient();
    CompletableFuture<?> upload =
        driver(client).store(STORE_CONTEXT, Collections.singletonList(payload("a")));
    CompletableFuture<?> download =
        driver(client).retrieve(RETRIEVE_CONTEXT, Collections.singletonList(canonicalClaim()));
    upload.cancel(true);
    download.cancel(true);
    assertTrue(client.uploads.get(0).isCancelled());
    assertTrue(client.downloads.get(0).isCancelled());
  }

  @Test
  public void contextCancellationCancelsOperationsAndClosesRegistrations() {
    ControlledClient client = new ControlledClient();
    TestToken token = new TestToken();
    CompletableFuture<?> upload =
        driver(client).store(storeContext(token), Collections.singletonList(payload("a")));
    assertNotNull(token.callback);
    token.cancel();
    assertTrue(upload.isCancelled());
    assertTrue(client.uploads.get(0).isCancelled());
    assertNull(token.callback);
    TestToken retrieveToken = new TestToken();
    CompletableFuture<?> download =
        driver(client)
            .retrieve(retrieveContext(retrieveToken), Collections.singletonList(canonicalClaim()));
    retrieveToken.cancel();
    assertTrue(download.isCancelled());
    assertTrue(client.downloads.get(0).isCancelled());
    assertNull(retrieveToken.callback);
  }

  @Test
  public void alreadyCancelledContextStartsNoWork() {
    TestToken token = new TestToken();
    token.cancel();
    InMemoryClient client = new InMemoryClient();
    assertTrue(
        driver(client)
            .store(storeContext(token), Collections.singletonList(payload("x")))
            .isCancelled());
    assertTrue(
        driver(client)
            .retrieve(retrieveContext(token), Collections.singletonList(canonicalClaim()))
            .isCancelled());
    assertEquals(0, client.existsAttempts.get());
    assertEquals(0, client.putAttempts.get());
    assertEquals(0, client.getAttempts.get());
    assertNull(token.callback);
  }

  @Test
  public void registrationsCloseOnSuccessAndFailure() {
    TestToken token = new TestToken();
    InMemoryClient client = new InMemoryClient();
    driver(client).store(storeContext(token), Collections.singletonList(payload("x"))).join();
    assertNull(token.callback);
    failure(
        driver(client)
            .retrieve(retrieveContext(token), Collections.singletonList(canonicalClaim())));
    assertNull(token.callback);
  }

  @Test
  public void cancellationRacingWithClientSubmissionCancelsReturnedRequest() {
    TestToken token = new TestToken();
    CompletableFuture<Void> pending = new CompletableFuture<>();
    InMemoryClient client =
        new InMemoryClient() {
          @Override
          public CompletableFuture<Void> putObjectIfAbsent(
              String bucket, String name, byte[] data) {
            token.cancel();
            return pending;
          }
        };
    assertTrue(
        driver(client)
            .store(storeContext(token), Collections.singletonList(payload("x")))
            .isCancelled());
    assertTrue(pending.isCancelled());
    assertNull(token.callback);
  }

  private static Payload payload(String data) {
    return Payload.newBuilder()
        .setData(ByteString.copyFromUtf8(data))
        .putMetadata("encoding", ByteString.copyFromUtf8("binary/plain"))
        .build();
  }

  private static GcsStorageDriver.Builder builder(GcsStorageDriverClient client) {
    return GcsStorageDriver.newBuilder().setClient(client).setBucket("test-bucket");
  }

  private static GcsStorageDriver driver(GcsStorageDriverClient client) {
    return builder(client).build();
  }

  private static List<StorageDriverClaim> store(GcsStorageDriver driver, Payload payload) {
    return driver.store(STORE_CONTEXT, Collections.singletonList(payload)).join();
  }

  private static String objectName(StorageDriverClaim claim) {
    return claim.getClaimData().get("object_name");
  }

  private static StorageDriverClaim canonicalClaim() {
    Map<String, String> claim = new HashMap<>();
    claim.put("bucket", "test-bucket");
    claim.put("object_name", "v0/ns/null/d/sha256/" + HELLO_HASH);
    claim.put("hash_algorithm", "sha256");
    claim.put("hash_value", HELLO_HASH);
    return new StorageDriverClaim(claim);
  }

  private static GcsStorageException failure(CompletableFuture<?> future) {
    CompletionException error = assertThrows(CompletionException.class, future::join);
    assertTrue(String.valueOf(error.getCause()), error.getCause() instanceof GcsStorageException);
    return (GcsStorageException) error.getCause();
  }

  private static StorageDriverStoreContext storeContext(
      StorageDriverTargetInfo target, String namespace) {
    return new StorageDriverStoreContext() {
      @Override
      public StorageDriverTargetInfo getTarget() {
        return target;
      }

      @Override
      public String getNamespace() {
        return namespace;
      }
    };
  }

  private static StorageDriverStoreContext storeContext(TestToken token) {
    return new StorageDriverStoreContext() {
      @Override
      public io.temporal.payload.storage.StorageDriverTargetInfo getTarget() {
        return null;
      }

      @Override
      public CancellationToken<CancellationException> getCancellationToken() {
        return token;
      }
    };
  }

  private static StorageDriverRetrieveContext retrieveContext(TestToken token) {
    return new StorageDriverRetrieveContext() {
      @Override
      public CancellationToken<CancellationException> getCancellationToken() {
        return token;
      }
    };
  }

  private static class InMemoryClient implements GcsStorageDriverClient {
    final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    final AtomicInteger existsAttempts = new AtomicInteger();
    final AtomicInteger putAttempts = new AtomicInteger();
    final AtomicInteger getAttempts = new AtomicInteger();
    RuntimeException putError;
    boolean existenceFails;

    @Override
    public CompletableFuture<Void> putObjectIfAbsent(String bucket, String name, byte[] data) {
      putAttempts.incrementAndGet();
      if (putError != null) {
        return CompletableFutures.failedFuture(putError);
      }
      objects.putIfAbsent(bucket + "/" + name, data.clone());
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Boolean> objectExists(String bucket, String name) {
      existsAttempts.incrementAndGet();
      return CompletableFuture.completedFuture(objects.containsKey(bucket + "/" + name));
    }

    @Override
    public CompletableFuture<byte[]> getObject(String bucket, String name) {
      getAttempts.incrementAndGet();
      byte[] data = objects.get(bucket + "/" + name);
      return data == null
          ? CompletableFutures.failedFuture(new RuntimeException("not found"))
          : CompletableFuture.completedFuture(data.clone());
    }
  }

  private static class ControlledClient extends InMemoryClient {
    final List<CompletableFuture<Boolean>> existenceChecks = new ArrayList<>();
    final List<CompletableFuture<Void>> uploads = new ArrayList<>();
    final List<CompletableFuture<byte[]>> downloads = new ArrayList<>();
    boolean holdExistenceChecks;

    @Override
    public CompletableFuture<Boolean> objectExists(String bucket, String name) {
      if (!holdExistenceChecks) {
        return CompletableFuture.completedFuture(false);
      }
      CompletableFuture<Boolean> result = new CompletableFuture<>();
      existenceChecks.add(result);
      return result;
    }

    @Override
    public CompletableFuture<Void> putObjectIfAbsent(String bucket, String name, byte[] data) {
      CompletableFuture<Void> result = new CompletableFuture<>();
      uploads.add(result);
      return result;
    }

    @Override
    public CompletableFuture<byte[]> getObject(String bucket, String name) {
      CompletableFuture<byte[]> result = new CompletableFuture<>();
      downloads.add(result);
      return result;
    }
  }

  private static final class TestToken implements CancellationToken<CancellationException> {
    boolean cancelled;
    Runnable callback;

    void cancel() {
      cancelled = true;
      if (callback != null) {
        callback.run();
      }
    }

    @Override
    public boolean isCancellationRequested() {
      return cancelled;
    }

    @Override
    public void throwIfCancellationRequested() {
      if (cancelled) {
        throw new CancellationException();
      }
    }

    @Override
    public Registration onCancel(Runnable callback) {
      this.callback = callback;
      if (cancelled) {
        callback.run();
      }
      return () -> this.callback = null;
    }
  }
}
