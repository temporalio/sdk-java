package io.temporal.payload.storage.azureblobdriver.azuresdk;

import com.azure.core.util.BinaryData;
import com.azure.storage.blob.BlobAsyncClient;
import com.azure.storage.blob.BlobServiceAsyncClient;
import com.azure.storage.blob.models.BlobErrorCode;
import com.azure.storage.blob.models.BlobHttpHeaders;
import com.azure.storage.blob.models.BlobRequestConditions;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.ParallelTransferOptions;
import com.azure.storage.blob.options.BlobParallelUploadOptions;
import io.temporal.common.Experimental;
import io.temporal.payload.storage.azureblobdriver.AzureBlobStorageDriverClient;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import javax.annotation.Nonnull;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * Azure Blob Storage adapter for the asynchronous Azure Storage Blob client. Construct via {@link
 * #newBuilder()}.
 *
 * <p>The application configures credentials, the HTTP client, retries, and timeouts on {@link
 * BlobServiceAsyncClient}, and keeps it usable until Temporal's storage work finishes. The adapter
 * owns no threads or connections, so it has nothing to close.
 *
 * <p>Results are delivered on Reactor's shared bounded elastic scheduler by default, so the
 * driver's hashing and parsing never run on the HTTP client's I/O threads. Supply a different
 * scheduler with {@link Builder#setScheduler(Scheduler)}.
 *
 * <p>Provider failures propagate unchanged. The storage driver adds operation and location context.
 * Cancelling a returned future cancels the underlying request. Cancellation cannot undo an upload.
 */
@Experimental
public final class AzureBlobStorageClientAdapter implements AzureBlobStorageDriverClient {
  private final BlobServiceAsyncClient serviceClient;
  private final ParallelTransferOptions parallelTransferOptions;
  private final Scheduler scheduler;

  private AzureBlobStorageClientAdapter(Builder builder) {
    serviceClient = builder.serviceClient;
    parallelTransferOptions = builder.parallelTransferOptions;
    scheduler = builder.scheduler;
  }

  public static Builder newBuilder() {
    return new Builder();
  }

  @Nonnull
  @Override
  public CompletableFuture<Void> putBlobIfAbsent(
      @Nonnull String container, @Nonnull String blobName, @Nonnull byte[] data) {
    return toFuture(
        () -> {
          BlobParallelUploadOptions options =
              new BlobParallelUploadOptions(BinaryData.fromBytes(data))
                  .setHeaders(new BlobHttpHeaders().setContentType("application/octet-stream"))
                  // Create only if no blob exists. Staged uploads apply this when committing.
                  .setRequestConditions(new BlobRequestConditions().setIfNoneMatch("*"));
          if (parallelTransferOptions != null) {
            options.setParallelTransferOptions(parallelTransferOptions);
          }
          return blob(container, blobName)
              .uploadWithResponse(options)
              .then()
              .onErrorResume(
                  BlobStorageException.class,
                  e ->
                      // Another writer created the content-addressed blob after the driver's check.
                      BlobErrorCode.BLOB_ALREADY_EXISTS.equals(e.getErrorCode())
                          ? Mono.empty()
                          : Mono.error(e));
        });
  }

  @Nonnull
  @Override
  public CompletableFuture<Boolean> blobExists(
      @Nonnull String container, @Nonnull String blobName) {
    // A missing container also reports false; a following upload then fails with
    // ContainerNotFound.
    return toFuture(() -> blob(container, blobName).exists());
  }

  @Nonnull
  @Override
  public CompletableFuture<byte[]> getBlob(@Nonnull String container, @Nonnull String blobName) {
    return toFuture(() -> blob(container, blobName).downloadContent().map(BinaryData::toBytes));
  }

  /** Reports the storage account of the configured client. */
  @Nonnull
  @Override
  public Map<String, String> describe() {
    String accountName = serviceClient.getAccountName();
    if (accountName == null || accountName.isEmpty()) {
      return Collections.emptyMap();
    }
    return Collections.singletonMap("account_name", accountName);
  }

  private BlobAsyncClient blob(String container, String blobName) {
    return serviceClient.getBlobContainerAsyncClient(container).getBlobAsyncClient(blobName);
  }

  private <T> CompletableFuture<T> toFuture(MonoSupplier<T> call) {
    CompletableFuture<T> result = new CompletableFuture<>();
    Disposable subscription;
    try {
      subscription =
          call.get()
              .publishOn(scheduler)
              .subscribe(
                  result::complete, result::completeExceptionally, () -> result.complete(null));
    } catch (Throwable e) {
      // Includes invalid arguments that the Azure client rejects before sending a request.
      result.completeExceptionally(e);
      return result;
    }
    result.whenComplete(
        (value, error) -> {
          if (result.isCancelled()) {
            subscription.dispose();
          }
        });
    return result;
  }

  @FunctionalInterface
  private interface MonoSupplier<T> {
    Mono<T> get();
  }

  @Experimental
  public static final class Builder {
    private BlobServiceAsyncClient serviceClient;
    private ParallelTransferOptions parallelTransferOptions;
    private Scheduler scheduler = Schedulers.boundedElastic();

    private Builder() {}

    /** Required. The Azure Blob Storage client used for all calls. */
    public Builder setBlobServiceClient(@Nonnull BlobServiceAsyncClient serviceClient) {
      this.serviceClient = Objects.requireNonNull(serviceClient, "serviceClient");
      return this;
    }

    /**
     * Upload tuning for large payloads. By default the Azure client uploads payloads up to 256 MiB
     * in a single request. Payloads above {@link
     * ParallelTransferOptions#getMaxSingleUploadSizeLong()} upload as staged blocks, and an
     * existing blob is detected only when the blocks are committed.
     */
    public Builder setParallelTransferOptions(
        @Nonnull ParallelTransferOptions parallelTransferOptions) {
      this.parallelTransferOptions =
          Objects.requireNonNull(parallelTransferOptions, "parallelTransferOptions");
      return this;
    }

    /**
     * Scheduler that delivers results to the storage driver. Defaults to {@link
     * Schedulers#boundedElastic()}. Avoid the HTTP client's I/O threads: the driver hashes and
     * parses downloaded payloads on the delivering thread.
     */
    public Builder setScheduler(@Nonnull Scheduler scheduler) {
      this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
      return this;
    }

    public AzureBlobStorageClientAdapter build() {
      if (serviceClient == null) {
        throw new IllegalStateException("serviceClient is required");
      }
      return new AzureBlobStorageClientAdapter(this);
    }
  }
}
