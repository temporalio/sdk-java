package io.temporal.payload.storage.azureblobdriver;

import static org.junit.Assert.*;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import io.temporal.api.common.v1.Payload;
import io.temporal.common.CancellationToken;
import io.temporal.payload.storage.StorageDriverActivityInfo;
import io.temporal.payload.storage.StorageDriverClaim;
import io.temporal.payload.storage.StorageDriverRetrieveContext;
import io.temporal.payload.storage.StorageDriverStoreContext;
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

public class AzureBlobStorageDriverTest {
  private static final StorageDriverStoreContext STORE_CONTEXT = () -> null;
  private static final StorageDriverRetrieveContext RETRIEVE_CONTEXT =
      new StorageDriverRetrieveContext() {};
  private static final String HELLO_HASH =
      "02c64c4d9ab7bb8b5007525541131a945744d299fe58b5f02ae02a3fd659fdf1";

  @Test
  public void defaultsAndCustomName() {
    assertEquals("azure.blobdriver", driver(new InMemoryClient()).getName());
    assertEquals("azure.blobdriver", driver(new InMemoryClient()).getType());
    AzureBlobStorageDriver custom = builder(new InMemoryClient()).setName("archive").build();
    assertEquals("archive", custom.getName());
    assertEquals("azure.blobdriver", custom.getType());
  }

  @Test
  public void requiresClientAndContainer() {
    assertThrows(
        IllegalStateException.class,
        () -> AzureBlobStorageDriver.newBuilder().setContainer("b").build());
    assertThrows(
        IllegalStateException.class,
        () -> AzureBlobStorageDriver.newBuilder().setClient(new InMemoryClient()).build());
  }

  @Test
  public void rejectsNullConfiguration() {
    assertThrows(
        NullPointerException.class, () -> AzureBlobStorageDriver.newBuilder().setClient(null));
    assertThrows(
        NullPointerException.class, () -> AzureBlobStorageDriver.newBuilder().setContainer(null));
    assertThrows(
        NullPointerException.class,
        () -> AzureBlobStorageDriver.newBuilder().setContainerResolver(null));
    assertThrows(
        NullPointerException.class, () -> AzureBlobStorageDriver.newBuilder().setName(null));
  }

  @Test
  public void rejectsEmptyContainerAndName() {
    assertThrows(
        IllegalArgumentException.class, () -> AzureBlobStorageDriver.newBuilder().setContainer(""));
    assertThrows(
        IllegalArgumentException.class, () -> AzureBlobStorageDriver.newBuilder().setName(""));
  }

  @Test
  public void requiresPositiveUploadLimit() {
    for (int limit : new int[] {0, -1}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> AzureBlobStorageDriver.newBuilder().setMaxPayloadSize(limit));
    }
  }

  @Test
  public void containerResolverChoosesContainerPerPayload() {
    InMemoryClient client = new InMemoryClient();
    List<StorageDriverStoreContext> contexts = new ArrayList<>();
    AzureBlobStorageDriver driver =
        AzureBlobStorageDriver.newBuilder()
            .setClient(client)
            .setContainerResolver(
                (context, payload) -> {
                  contexts.add(context);
                  return "container-" + payload.getData().toStringUtf8();
                })
            .build();
    List<StorageDriverClaim> claims =
        driver.store(STORE_CONTEXT, Arrays.asList(payload("a"), payload("b"))).join();
    assertEquals("container-a", claims.get(0).getClaimData().get("container"));
    assertEquals("container-b", claims.get(1).getClaimData().get("container"));
    assertTrue(client.blobs.containsKey("container-a/" + blobName(claims.get(0))));
    assertTrue(client.blobs.containsKey("container-b/" + blobName(claims.get(1))));
    assertEquals(Arrays.asList(STORE_CONTEXT, STORE_CONTEXT), contexts);
    assertEquals(
        Arrays.asList(payload("a"), payload("b")),
        driver.retrieve(RETRIEVE_CONTEXT, claims).join());
  }

  @Test
  public void lastContainerSettingWins() {
    InMemoryClient client = new InMemoryClient();
    AzureBlobStorageDriver fixedLast =
        builder(client)
            .setContainerResolver((context, payload) -> "resolved")
            .setContainer("fixed")
            .build();
    AzureBlobStorageDriver resolverLast =
        builder(client).setContainerResolver((context, payload) -> "resolved").build();
    assertEquals("fixed", store(fixedLast, payload("x")).get(0).getClaimData().get("container"));
    assertEquals(
        "resolved", store(resolverLast, payload("x")).get(0).getClaimData().get("container"));
  }

  @Test
  public void containerResolverFailuresStartNoRequests() {
    RuntimeException cause = new RuntimeException("no container");
    InMemoryClient client = new InMemoryClient();
    CompletionException thrown =
        assertThrows(
            CompletionException.class,
            () ->
                builder(client)
                    .setContainerResolver(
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
                      .setContainerResolver((context, payload) -> invalid)
                      .build()
                      .store(STORE_CONTEXT, Collections.singletonList(payload("x"))))
              .getMessage()
              .contains("empty container"));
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
    assertArrayEquals(payload.toByteArray(), client.blobs.get("test-container/" + blobName(claim)));
    assertEquals(1, client.existsAttempts.get());
    assertEquals(1, client.putAttempts.get());
  }

  @Test
  public void roundTripsDataAndAllMetadata() {
    AzureBlobStorageDriver driver = driver(new InMemoryClient());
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
    AzureBlobStorageDriver driver = driver(client);
    assertEquals(
        Collections.emptyList(), driver.store(STORE_CONTEXT, Collections.emptyList()).join());
    assertEquals(
        Collections.emptyList(), driver.retrieve(RETRIEVE_CONTEXT, Collections.emptyList()).join());
    assertEquals(0, client.existsAttempts.get());
    assertEquals(0, client.putAttempts.get());
    assertEquals(0, client.getAttempts.get());
  }

  @Test
  public void repeatedStoresReuseExistingBlobWithoutUploading() {
    InMemoryClient client = new InMemoryClient();
    AzureBlobStorageDriver driver = driver(client);
    Payload payload = payload("duplicate");
    List<StorageDriverClaim> first = store(driver, payload);
    assertEquals(first, store(driver, payload));
    assertEquals(2, client.existsAttempts.get());
    assertEquals(1, client.putAttempts.get());
  }

  @Test
  public void existingBlobFromAnotherWriterIsNotUploaded() {
    InMemoryClient client = new InMemoryClient();
    Payload hello = Payload.newBuilder().setData(ByteString.copyFromUtf8("hello")).build();
    client.blobs.put("test-container/" + blobName(canonicalClaim()), new byte[] {1});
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
            public CompletableFuture<Boolean> blobExists(String container, String name) {
              if (synchronous) {
                throw cause;
              }
              return CompletableFutures.failedFuture(new CompletionException(cause));
            }
          };
      AzureBlobStorageException error =
          failure(driver(client).store(STORE_CONTEXT, Collections.singletonList(payload("x"))));
      assertTrue(
          error.getMessage(),
          error
              .getMessage()
              .startsWith(
                  "existence check failed [container=test-container, blob_name=v0/ns/null/d/sha256/"));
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
    AzureBlobStorageDriver driver =
        builder(client).setMaxPayloadSize(small.getSerializedSize()).build();
    assertTrue(
        failure(driver.store(STORE_CONTEXT, Arrays.asList(small, large)))
            .getMessage()
            .contains("exceeds maximum " + small.getSerializedSize()));
    assertEquals(0, client.existsAttempts.get());
    assertEquals(0, client.putAttempts.get());
    assertEquals(1, store(driver, small).size());
  }

  @Test
  public void longNamespaceFallsBackInsteadOfFailing() {
    InMemoryClient client = new InMemoryClient();
    AzureBlobStorageDriver driver = driver(client);
    String namespace = String.join("", Collections.nCopies(400, "日"));
    StorageDriverStoreContext context =
        () -> new StorageDriverWorkflowInfo(namespace, "id", "run", "type");
    Payload payload = payload("x");
    StorageDriverClaim claim =
        driver.store(context, Collections.singletonList(payload)).join().get(0);
    assertEquals(
        "v0/ns/" + namespace + "/d/sha256/" + PayloadHasher.sha256Hex(payload.toByteArray()),
        blobName(claim));
    assertEquals(
        Collections.singletonList(payload),
        driver.retrieve(RETRIEVE_CONTEXT, Collections.singletonList(claim)).join());
  }

  @Test
  public void namespaceComesFromTargetOrStoreContext() {
    AzureBlobStorageDriver driver = driver(new InMemoryClient());
    Payload payload = payload("x");
    String digest = "/d/sha256/" + PayloadHasher.sha256Hex(payload.toByteArray());
    assertEquals(
        "v0/ns/ambient %2F%25" + digest, blobName(storeIn(driver, null, "ambient /%", payload)));
    assertEquals("v0/ns/null" + digest, blobName(storeIn(driver, null, "", payload)));
    assertEquals(
        "v0/ns/target/wt/wf/wi/id/ri/run" + digest,
        blobName(
            storeIn(
                driver,
                new StorageDriverWorkflowInfo("target", "id", "run", "wf"),
                "ambient",
                payload)));
    assertEquals(
        "v0/ns/null/at/act/ai/id/ri/null" + digest,
        blobName(
            storeIn(
                driver, new StorageDriverActivityInfo("", "id", null, "act"), "ambient", payload)));
  }

  private static StorageDriverClaim storeIn(
      AzureBlobStorageDriver driver,
      io.temporal.payload.storage.StorageDriverTargetInfo target,
      String namespace,
      Payload payload) {
    StorageDriverStoreContext context =
        new StorageDriverStoreContext() {
          @Override
          public io.temporal.payload.storage.StorageDriverTargetInfo getTarget() {
            return target;
          }

          @Override
          public String getNamespace() {
            return namespace;
          }
        };
    return driver.store(context, Collections.singletonList(payload)).join().get(0);
  }

  @Test
  public void identicalPayloadsInDifferentTargetsHaveDifferentNames() {
    AzureBlobStorageDriver driver = driver(new InMemoryClient());
    Payload payload = payload("same");
    String workflowName =
        blobName(
            driver
                .store(
                    () -> new StorageDriverWorkflowInfo("ns", "id", "run", "wf"),
                    Collections.singletonList(payload))
                .join()
                .get(0));
    String activityName =
        blobName(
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
  public void canonicalClaimsReadOriginalContainerAndIgnoreUnknownFields() {
    InMemoryClient client = new InMemoryClient();
    Payload hello = Payload.newBuilder().setData(ByteString.copyFromUtf8("hello")).build();
    client.blobs.put("test-container/v0/ns/null/d/sha256/" + HELLO_HASH, hello.toByteArray());
    AzureBlobStorageDriver driver = builder(client).setContainer("new-upload-container").build();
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
    for (String field : new String[] {"container", "blob_name", "hash_algorithm", "hash_value"}) {
      for (String invalid : new String[] {null, ""}) {
        Map<String, String> data = new HashMap<>(canonicalClaim().getClaimData());
        if (invalid == null) {
          data.remove(field);
        } else {
          data.put(field, invalid);
        }
        AzureBlobStorageException error =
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
  public void requiresCanonicalBlobName() {
    InMemoryClient client = new InMemoryClient();
    Map<String, String> data = new HashMap<>(canonicalClaim().getClaimData());
    data.put("key", data.remove("blob_name"));
    assertTrue(
        failure(
                driver(client)
                    .retrieve(
                        RETRIEVE_CONTEXT, Collections.singletonList(new StorageDriverClaim(data))))
            .getMessage()
            .contains("blob_name"));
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
    client.blobs.put("test-container/" + blobName(canonicalClaim()), new byte[] {(byte) 0xff});
    AzureBlobStorageException error =
        failure(
            driver(client).retrieve(RETRIEVE_CONTEXT, Collections.singletonList(canonicalClaim())));
    assertTrue(
        error.getMessage(),
        error
            .getMessage()
            .startsWith(
                "integrity check failed [container=test-container, blob_name=v0/ns/null/d/sha256/"));
    assertNull(error.getCause());
  }

  @Test
  public void invalidProtobufWithValidChecksumFailsParsing() {
    InMemoryClient client = new InMemoryClient();
    byte[] invalid = {(byte) 0xff};
    client.blobs.put("test-container/invalid", invalid);
    Map<String, String> data = new HashMap<>(canonicalClaim().getClaimData());
    data.put("blob_name", "invalid");
    data.put("hash_value", PayloadHasher.sha256Hex(invalid));
    AzureBlobStorageException error =
        failure(
            driver(client)
                .retrieve(
                    RETRIEVE_CONTEXT, Collections.singletonList(new StorageDriverClaim(data))));
    assertTrue(error.getMessage(), error.getMessage().contains("unmarshal payload"));
    assertTrue(error.getCause() instanceof InvalidProtocolBufferException);
  }

  @Test
  public void missingBlobIsAnErrorWithLocation() {
    AzureBlobStorageException error =
        failure(
            driver(new InMemoryClient())
                .retrieve(RETRIEVE_CONTEXT, Collections.singletonList(canonicalClaim())));
    assertTrue(
        error.getMessage(),
        error.getMessage().contains("download failed [container=test-container, blob_name="));
    assertEquals("not found", error.getCause().getMessage());
  }

  @Test
  public void providerFailuresKeepContextAndOriginalCause() {
    for (boolean synchronous : new boolean[] {false, true}) {
      RuntimeException cause = new RuntimeException("access denied");
      InMemoryClient client =
          new InMemoryClient() {
            @Override
            public CompletableFuture<Void> putBlobIfAbsent(
                String container, String name, byte[] bytes) {
              if (synchronous) {
                throw cause;
              }
              return CompletableFutures.failedFuture(new CompletionException(cause));
            }

            @Override
            public CompletableFuture<byte[]> getBlob(String container, String name) {
              if (synchronous) {
                throw cause;
              }
              return CompletableFutures.failedFuture(new CompletionException(cause));
            }
          };
      AzureBlobStorageException upload =
          failure(driver(client).store(STORE_CONTEXT, Collections.singletonList(payload("x"))));
      AzureBlobStorageException download =
          failure(
              driver(client)
                  .retrieve(RETRIEVE_CONTEXT, Collections.singletonList(canonicalClaim())));
      assertTrue(
          upload.getMessage().contains("upload failed [container=test-container, blob_name="));
      assertTrue(
          download.getMessage().contains("download failed [container=test-container, blob_name="));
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
          public CompletableFuture<Boolean> blobExists(String container, String name) {
            return existenceFails
                ? CompletableFutures.failedFuture(cause)
                : super.blobExists(container, name);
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
            public CompletableFuture<Void> putBlobIfAbsent(
                String container, String name, byte[] data) {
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
      AzureBlobStorageException failure = failure(store);
      assertTrue(
          failure.getMessage(), failure.getMessage().startsWith("upload failed [container="));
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
          public CompletableFuture<Boolean> blobExists(String container, String name) {
            return null;
          }
        };
    AzureBlobStorageException failure =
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
    AzureBlobStorageDriver driver = driver(client);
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
          public CompletableFuture<Void> putBlobIfAbsent(
              String container, String name, byte[] data) {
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
          public CompletableFuture<Void> putBlobIfAbsent(
              String container, String name, byte[] data) {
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

  private static AzureBlobStorageDriver.Builder builder(AzureBlobStorageDriverClient client) {
    return AzureBlobStorageDriver.newBuilder().setClient(client).setContainer("test-container");
  }

  private static AzureBlobStorageDriver driver(AzureBlobStorageDriverClient client) {
    return builder(client).build();
  }

  private static List<StorageDriverClaim> store(AzureBlobStorageDriver driver, Payload payload) {
    return driver.store(STORE_CONTEXT, Collections.singletonList(payload)).join();
  }

  private static String blobName(StorageDriverClaim claim) {
    return claim.getClaimData().get("blob_name");
  }

  private static StorageDriverClaim canonicalClaim() {
    Map<String, String> claim = new HashMap<>();
    claim.put("container", "test-container");
    claim.put("blob_name", "v0/ns/null/d/sha256/" + HELLO_HASH);
    claim.put("hash_algorithm", "sha256");
    claim.put("hash_value", HELLO_HASH);
    return new StorageDriverClaim(claim);
  }

  private static AzureBlobStorageException failure(CompletableFuture<?> future) {
    CompletionException error = assertThrows(CompletionException.class, future::join);
    assertTrue(
        String.valueOf(error.getCause()), error.getCause() instanceof AzureBlobStorageException);
    return (AzureBlobStorageException) error.getCause();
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

  private static class InMemoryClient implements AzureBlobStorageDriverClient {
    final Map<String, byte[]> blobs = new ConcurrentHashMap<>();
    final AtomicInteger existsAttempts = new AtomicInteger();
    final AtomicInteger putAttempts = new AtomicInteger();
    final AtomicInteger getAttempts = new AtomicInteger();
    RuntimeException putError;
    boolean existenceFails;

    @Override
    public CompletableFuture<Void> putBlobIfAbsent(String container, String name, byte[] data) {
      putAttempts.incrementAndGet();
      if (putError != null) {
        return CompletableFutures.failedFuture(putError);
      }
      blobs.putIfAbsent(container + "/" + name, data.clone());
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Boolean> blobExists(String container, String name) {
      existsAttempts.incrementAndGet();
      return CompletableFuture.completedFuture(blobs.containsKey(container + "/" + name));
    }

    @Override
    public CompletableFuture<byte[]> getBlob(String container, String name) {
      getAttempts.incrementAndGet();
      byte[] data = blobs.get(container + "/" + name);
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
    public CompletableFuture<Boolean> blobExists(String container, String name) {
      if (!holdExistenceChecks) {
        return CompletableFuture.completedFuture(false);
      }
      CompletableFuture<Boolean> result = new CompletableFuture<>();
      existenceChecks.add(result);
      return result;
    }

    @Override
    public CompletableFuture<Void> putBlobIfAbsent(String container, String name, byte[] data) {
      CompletableFuture<Void> result = new CompletableFuture<>();
      uploads.add(result);
      return result;
    }

    @Override
    public CompletableFuture<byte[]> getBlob(String container, String name) {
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
