package io.temporal.payload.storage.azureblobdriver.azuresdk;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.azure.core.http.HttpHeaderName;
import com.azure.core.http.HttpHeaders;
import com.azure.core.http.HttpResponse;
import com.azure.core.util.BinaryData;
import com.azure.storage.blob.BlobAsyncClient;
import com.azure.storage.blob.BlobContainerAsyncClient;
import com.azure.storage.blob.BlobServiceAsyncClient;
import com.azure.storage.blob.models.BlobErrorCode;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.ParallelTransferOptions;
import com.azure.storage.blob.options.BlobParallelUploadOptions;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

public class AzureBlobStorageClientAdapterTest {
  private BlobServiceAsyncClient service;
  private BlobAsyncClient blob;
  private Scheduler scheduler;

  @Before
  public void setUp() {
    service = mock(BlobServiceAsyncClient.class);
    BlobContainerAsyncClient container = mock(BlobContainerAsyncClient.class);
    blob = mock(BlobAsyncClient.class);
    when(service.getBlobContainerAsyncClient("container")).thenReturn(container);
    when(container.getBlobAsyncClient("blob")).thenReturn(blob);
    scheduler = Schedulers.newSingle("azure-adapter-test");
  }

  @After
  public void tearDown() {
    scheduler.dispose();
  }

  private AzureBlobStorageClientAdapter adapter() {
    return AzureBlobStorageClientAdapter.newBuilder()
        .setBlobServiceClient(service)
        .setScheduler(scheduler)
        .build();
  }

  @Test
  public void builderValidatesConfiguration() {
    assertThrows(
        IllegalStateException.class, () -> AzureBlobStorageClientAdapter.newBuilder().build());
    assertThrows(
        NullPointerException.class,
        () -> AzureBlobStorageClientAdapter.newBuilder().setBlobServiceClient(null));
    assertThrows(
        NullPointerException.class,
        () -> AzureBlobStorageClientAdapter.newBuilder().setParallelTransferOptions(null));
    assertThrows(
        NullPointerException.class,
        () -> AzureBlobStorageClientAdapter.newBuilder().setScheduler(null));
  }

  @Test
  public void uploadsBinaryBlockBlobOnlyWhenAbsent() throws Exception {
    when(blob.uploadWithResponse(any(BlobParallelUploadOptions.class))).thenReturn(Mono.empty());
    adapter().putBlobIfAbsent("container", "blob", new byte[] {1, 2}).get(5, TimeUnit.SECONDS);
    ArgumentCaptor<BlobParallelUploadOptions> options =
        ArgumentCaptor.forClass(BlobParallelUploadOptions.class);
    verify(blob).uploadWithResponse(options.capture());
    assertEquals("*", options.getValue().getRequestConditions().getIfNoneMatch());
    assertEquals("application/octet-stream", options.getValue().getHeaders().getContentType());
    assertArrayEquals(
        new byte[] {1, 2}, BinaryData.fromFlux(options.getValue().getDataFlux()).block().toBytes());
    assertNull(options.getValue().getParallelTransferOptions());
  }

  @Test
  public void appliesConfiguredTransferOptions() throws Exception {
    ParallelTransferOptions transfer = new ParallelTransferOptions().setBlockSizeLong(1024L);
    when(blob.uploadWithResponse(any(BlobParallelUploadOptions.class))).thenReturn(Mono.empty());
    AzureBlobStorageClientAdapter.newBuilder()
        .setBlobServiceClient(service)
        .setParallelTransferOptions(transfer)
        .build()
        .putBlobIfAbsent("container", "blob", new byte[] {1})
        .get(5, TimeUnit.SECONDS);
    ArgumentCaptor<BlobParallelUploadOptions> options =
        ArgumentCaptor.forClass(BlobParallelUploadOptions.class);
    verify(blob).uploadWithResponse(options.capture());
    assertSame(transfer, options.getValue().getParallelTransferOptions());
  }

  @Test
  public void blobAlreadyExistsIsSuccessfulDeduplication() throws Exception {
    BlobStorageException exists = storageError(BlobErrorCode.BLOB_ALREADY_EXISTS);
    when(blob.uploadWithResponse(any(BlobParallelUploadOptions.class)))
        .thenReturn(Mono.error(exists));
    assertNull(
        adapter().putBlobIfAbsent("container", "blob", new byte[] {1}).get(5, TimeUnit.SECONDS));
  }

  @Test
  public void otherUploadErrorsPropagateUnchanged() {
    for (Throwable error :
        new Throwable[] {
          storageError(BlobErrorCode.CONTAINER_NOT_FOUND),
          storageError(BlobErrorCode.AUTHORIZATION_PERMISSION_MISMATCH),
          storageError(BlobErrorCode.LEASE_ID_MISSING),
          new IllegalStateException("network")
        }) {
      when(blob.uploadWithResponse(any(BlobParallelUploadOptions.class)))
          .thenReturn(Mono.error(error));
      assertSame(error, failure(adapter().putBlobIfAbsent("container", "blob", new byte[] {1})));
    }
  }

  @Test
  public void existenceCheckReportsTheClientResult() throws Exception {
    when(blob.exists()).thenReturn(Mono.just(true), Mono.just(false));
    assertTrue(adapter().blobExists("container", "blob").get(5, TimeUnit.SECONDS));
    assertFalse(adapter().blobExists("container", "blob").get(5, TimeUnit.SECONDS));
    BlobStorageException error = storageError(BlobErrorCode.AUTHORIZATION_FAILURE);
    when(blob.exists()).thenReturn(Mono.error(error));
    assertSame(error, failure(adapter().blobExists("container", "blob")));
  }

  @Test
  public void downloadsBlobContent() throws Exception {
    when(blob.downloadContent()).thenReturn(Mono.just(BinaryData.fromBytes(new byte[] {0, -1})));
    assertArrayEquals(
        new byte[] {0, -1}, adapter().getBlob("container", "blob").get(5, TimeUnit.SECONDS));
    BlobStorageException error = storageError(BlobErrorCode.BLOB_NOT_FOUND);
    when(blob.downloadContent()).thenReturn(Mono.error(error));
    assertSame(error, failure(adapter().getBlob("container", "blob")));
  }

  @Test
  public void clientExceptionsBeforeTheRequestFailTheFuture() {
    IllegalArgumentException error = new IllegalArgumentException("invalid name");
    when(service.getBlobContainerAsyncClient("bad")).thenThrow(error);
    assertSame(error, failure(adapter().getBlob("bad", "blob")));
    assertSame(error, failure(adapter().blobExists("bad", "blob")));
    assertSame(error, failure(adapter().putBlobIfAbsent("bad", "blob", new byte[] {1})));
  }

  @Test
  public void cancellingTheFutureCancelsTheRequest() {
    AtomicBoolean cancelled = new AtomicBoolean();
    when(blob.downloadContent())
        .thenReturn(Mono.<BinaryData>never().doOnCancel(() -> cancelled.set(true)));
    CompletableFuture<byte[]> download = adapter().getBlob("container", "blob");
    assertTrue(download.cancel(true));
    assertTrue(cancelled.get());
  }

  @Test
  public void resultsArriveOnTheConfiguredScheduler() throws Exception {
    when(blob.exists()).thenReturn(Mono.just(true).delaySubscription(Duration.ofMillis(50)));
    String thread =
        adapter()
            .blobExists("container", "blob")
            .thenApply(exists -> Thread.currentThread().getName())
            .get(5, TimeUnit.SECONDS);
    assertTrue(thread, thread.startsWith("azure-adapter-test"));
  }

  @Test
  public void describesTheStorageAccount() {
    when(service.getAccountName()).thenReturn("myaccount");
    assertEquals(Collections.singletonMap("account_name", "myaccount"), adapter().describe());
    when(service.getAccountName()).thenReturn(null);
    assertEquals(Collections.emptyMap(), adapter().describe());
  }

  private static BlobStorageException storageError(BlobErrorCode code) {
    HttpResponse response = mock(HttpResponse.class);
    when(response.getHeaders())
        .thenReturn(
            new HttpHeaders().set(HttpHeaderName.fromString("x-ms-error-code"), code.toString()));
    when(response.getStatusCode()).thenReturn(409);
    return new BlobStorageException(code.toString(), response, null);
  }

  private static Throwable failure(CompletableFuture<?> future) {
    ExecutionException error =
        assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
    return error.getCause();
  }
}
