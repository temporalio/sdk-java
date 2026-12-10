package io.temporal.payload.storage.azureblobdriver.azuresdk;

import static org.junit.Assert.*;

import com.azure.core.util.BinaryData;
import com.azure.storage.blob.BlobServiceAsyncClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.azure.storage.blob.models.BlobErrorCode;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.BlockListType;
import com.azure.storage.blob.models.ParallelTransferOptions;
import com.google.protobuf.ByteString;
import io.temporal.api.common.v1.Payload;
import io.temporal.payload.storage.StorageDriverClaim;
import io.temporal.payload.storage.StorageDriverRetrieveContext;
import io.temporal.payload.storage.StorageDriverStoreContext;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import io.temporal.payload.storage.StorageDriverWorkflowInfo;
import io.temporal.payload.storage.azureblobdriver.AzureBlobStorageDriver;
import io.temporal.payload.storage.azureblobdriver.AzureBlobStorageException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

public class AzureBlobStorageClientAdapterIntegrationTest {
  @ClassRule public static final AzuriteServer SERVER = new AzuriteServer();

  private static final StorageDriverRetrieveContext RETRIEVE_CONTEXT =
      new StorageDriverRetrieveContext() {};

  private BlobServiceAsyncClient service;
  private AzureBlobStorageClientAdapter adapter;
  private AzureBlobStorageDriver driver;
  private String container;

  @Before
  public void setUp() {
    service =
        new BlobServiceClientBuilder()
            .connectionString(SERVER.connectionString())
            .buildAsyncClient();
    adapter = AzureBlobStorageClientAdapter.newBuilder().setBlobServiceClient(service).build();
    container = "temporal-test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    service.createBlobContainer(container).block();
    driver = AzureBlobStorageDriver.newBuilder().setClient(adapter).setContainer(container).build();
  }

  @After
  public void tearDown() {
    service.deleteBlobContainer(container).block();
  }

  @Test
  public void completePayloadRoundTripWithUnicodeNamesAndLargeData() throws Exception {
    Payload payload =
        Payload.newBuilder()
            .putMetadata("encoding", ByteString.copyFromUtf8("binary/plain"))
            .putMetadata("custom", ByteString.copyFrom(new byte[] {0, 1, -1}))
            .setData(ByteString.copyFrom(new byte[6 * 1024 * 1024]))
            .build();
    StorageDriverClaim claim =
        storeOne(
            context(new StorageDriverWorkflowInfo("ns", "日本語 /%+.", "run", "Workflow")), payload);
    String blobName = claim.getClaimData().get("blob_name");
    assertTrue(blobName, blobName.startsWith("v0/ns/ns/wt/Workflow/wi/日本語 %2F%25+%2E/ri/run/"));
    assertEquals(Collections.singletonList(payload), retrieve(claim));
    // Stored in a single request: blobs created by Put Blob have no committed block list.
    assertEquals(0, committedBlockCount(blobName));
  }

  @Test
  public void stagedUploadsCommitOnlyWhenAbsent() throws Exception {
    AzureBlobStorageClientAdapter staged =
        AzureBlobStorageClientAdapter.newBuilder()
            .setBlobServiceClient(service)
            .setParallelTransferOptions(
                new ParallelTransferOptions()
                    .setMaxSingleUploadSizeLong(1024L * 1024)
                    .setBlockSizeLong(1024L * 1024))
            .build();
    byte[] original = new byte[3 * 1024 * 1024 + 1];
    original[0] = 1;
    byte[] replacement = new byte[original.length];
    replacement[0] = 2;
    staged.putBlobIfAbsent(container, "staged", original).get(30, TimeUnit.SECONDS);
    assertEquals(4, committedBlockCount("staged"));
    String etag = etag("staged");
    staged.putBlobIfAbsent(container, "staged", replacement).get(30, TimeUnit.SECONDS);
    assertEquals(etag, etag("staged"));
    assertArrayEquals(original, adapter.getBlob(container, "staged").get(30, TimeUnit.SECONDS));
  }

  @Test
  public void concurrentCreatesPreserveTheFirstBlob() throws Exception {
    List<CompletableFuture<Void>> creates = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      creates.add(adapter.putBlobIfAbsent(container, "shared", new byte[] {(byte) i}));
    }
    CompletableFuture.allOf(creates.toArray(new CompletableFuture[0])).get(30, TimeUnit.SECONDS);
    byte[] stored = adapter.getBlob(container, "shared").get(30, TimeUnit.SECONDS);
    assertEquals(1, stored.length);
    String etag = etag("shared");
    adapter.putBlobIfAbsent(container, "shared", new byte[] {42}).get(30, TimeUnit.SECONDS);
    assertEquals(etag, etag("shared"));
    assertArrayEquals(stored, adapter.getBlob(container, "shared").get(30, TimeUnit.SECONDS));
  }

  @Test
  public void existenceCheckReportsPresentAndMissingBlobs() throws Exception {
    assertFalse(adapter.blobExists(container, "日本語 blob").get(30, TimeUnit.SECONDS));
    adapter.putBlobIfAbsent(container, "日本語 blob", new byte[] {1}).get(30, TimeUnit.SECONDS);
    assertTrue(adapter.blobExists(container, "日本語 blob").get(30, TimeUnit.SECONDS));
    assertFalse(adapter.blobExists(container + "-missing", "blob").get(30, TimeUnit.SECONDS));
  }

  @Test
  public void repeatedStoreLeavesExistingBlobUntouched() throws Exception {
    Payload payload = Payload.newBuilder().setData(ByteString.copyFromUtf8("repeat")).build();
    StorageDriverClaim first = storeOne(context(null), payload);
    String etag = etag(first.getClaimData().get("blob_name"));
    assertEquals(first, storeOne(context(null), payload));
    assertEquals(etag, etag(first.getClaimData().get("blob_name")));
  }

  @Test
  public void missingBlobsAndContainersPropagateNotFound() {
    assertErrorCode(BlobErrorCode.BLOB_NOT_FOUND, adapter.getBlob(container, "missing"));
    assertErrorCode(
        BlobErrorCode.CONTAINER_NOT_FOUND, adapter.getBlob(container + "-missing", "blob"));
    assertErrorCode(
        BlobErrorCode.CONTAINER_NOT_FOUND,
        adapter.putBlobIfAbsent(container + "-missing", "blob", new byte[] {1}));
  }

  @Test
  public void retrievesCanonicalClaimFromAnotherWriter() throws Exception {
    Payload payload = Payload.newBuilder().setData(ByteString.copyFromUtf8("external")).build();
    String blobName = "existing/日本語 blob";
    service
        .getBlobContainerAsyncClient(container)
        .getBlobAsyncClient(blobName)
        .upload(BinaryData.fromBytes(payload.toByteArray()))
        .block();
    Map<String, String> data = new HashMap<>();
    data.put("container", container);
    data.put("blob_name", blobName);
    data.put("hash_algorithm", "sha256");
    data.put("hash_value", sha256Hex(payload.toByteArray()));
    AzureBlobStorageDriver otherContainer =
        AzureBlobStorageDriver.newBuilder().setClient(adapter).setContainer("unused").build();
    assertEquals(
        Collections.singletonList(payload),
        otherContainer
            .retrieve(RETRIEVE_CONTEXT, Collections.singletonList(new StorageDriverClaim(data)))
            .get(30, TimeUnit.SECONDS));
  }

  @Test
  public void namesAtTheLimitAndLongNamesRoundTrip() throws Exception {
    Payload payload = Payload.newBuilder().setData(ByteString.copyFromUtf8("limit")).build();
    String suffix = "/ri/run/d/sha256/" + sha256Hex(payload.toByteArray());
    String prefix = "v0/ns/ns/wt/Type/wi/";
    int remaining = 1024 - prefix.length() - suffix.length();
    String atLimit =
        String.join("", Collections.nCopies(remaining / 3, "日"))
            + String.join("", Collections.nCopies(remaining % 3, "x"));
    StorageDriverClaim limit =
        storeOne(context(new StorageDriverWorkflowInfo("ns", atLimit, "run", "Type")), payload);
    assertEquals(prefix + atLimit + suffix, limit.getClaimData().get("blob_name"));
    assertEquals(Collections.singletonList(payload), retrieve(limit));

    String tooLong = String.join("", Collections.nCopies(400, "日"));
    StorageDriverClaim fallback =
        storeOne(context(new StorageDriverWorkflowInfo("ns /%.", tooLong, "run", "Type")), payload);
    assertEquals(
        "v0/ns/ns %2F%25%2E/d/sha256/" + sha256Hex(payload.toByteArray()),
        fallback.getClaimData().get("blob_name"));
    assertEquals(Collections.singletonList(payload), retrieve(fallback));
  }

  @Test
  public void corruptionFailsIntegrityCheck() throws Exception {
    Payload payload = Payload.newBuilder().setData(ByteString.copyFromUtf8("original")).build();
    StorageDriverClaim claim = storeOne(context(null), payload);
    service
        .getBlobContainerAsyncClient(container)
        .getBlobAsyncClient(claim.getClaimData().get("blob_name"))
        .upload(BinaryData.fromBytes(new byte[] {1, 2, 3}), true)
        .block();
    ExecutionException error =
        assertThrows(
            ExecutionException.class,
            () ->
                driver
                    .retrieve(RETRIEVE_CONTEXT, Collections.singletonList(claim))
                    .get(30, TimeUnit.SECONDS));
    assertTrue(error.getCause() instanceof AzureBlobStorageException);
    assertTrue(error.getCause().getMessage().startsWith("integrity check failed"));
  }

  @Test
  public void describesTheStorageAccount() {
    assertEquals(
        Collections.singletonMap("account_name", AzuriteServer.ACCOUNT_NAME), adapter.describe());
  }

  private StorageDriverClaim storeOne(StorageDriverStoreContext context, Payload payload)
      throws Exception {
    return driver
        .store(context, Collections.singletonList(payload))
        .get(30, TimeUnit.SECONDS)
        .get(0);
  }

  private List<Payload> retrieve(StorageDriverClaim claim) throws Exception {
    return driver
        .retrieve(RETRIEVE_CONTEXT, Collections.singletonList(claim))
        .get(30, TimeUnit.SECONDS);
  }

  private int committedBlockCount(String blobName) {
    return service
        .getBlobContainerAsyncClient(container)
        .getBlobAsyncClient(blobName)
        .getBlockBlobAsyncClient()
        .listBlocks(BlockListType.COMMITTED)
        .block()
        .getCommittedBlocks()
        .size();
  }

  private String etag(String blobName) {
    return service
        .getBlobContainerAsyncClient(container)
        .getBlobAsyncClient(blobName)
        .getProperties()
        .block()
        .getETag();
  }

  private static void assertErrorCode(BlobErrorCode expected, CompletableFuture<?> future) {
    ExecutionException error =
        assertThrows(ExecutionException.class, () -> future.get(30, TimeUnit.SECONDS));
    assertTrue(String.valueOf(error.getCause()), error.getCause() instanceof BlobStorageException);
    assertEquals(expected, ((BlobStorageException) error.getCause()).getErrorCode());
  }

  private static StorageDriverStoreContext context(StorageDriverTargetInfo target) {
    return new StorageDriverStoreContext() {
      @Override
      public StorageDriverTargetInfo getTarget() {
        return target;
      }

      @Override
      public String getNamespace() {
        return "ambient";
      }
    };
  }

  private static String sha256Hex(byte[] data) throws Exception {
    StringBuilder hex = new StringBuilder();
    for (byte b : java.security.MessageDigest.getInstance("SHA-256").digest(data)) {
      hex.append(String.format("%02x", b));
    }
    return hex.toString();
  }
}
