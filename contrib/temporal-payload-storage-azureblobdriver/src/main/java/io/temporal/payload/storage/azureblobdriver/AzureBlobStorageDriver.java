package io.temporal.payload.storage.azureblobdriver;

import com.google.protobuf.InvalidProtocolBufferException;
import io.temporal.api.common.v1.Payload;
import io.temporal.common.Experimental;
import io.temporal.payload.storage.StorageDriver;
import io.temporal.payload.storage.StorageDriverClaim;
import io.temporal.payload.storage.StorageDriverRetrieveContext;
import io.temporal.payload.storage.StorageDriverStoreContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.annotation.Nonnull;

/**
 * Stores complete serialized Temporal payloads as Azure block blobs using conditional creation and
 * SHA-256 content addressing. Downloads are verified before parsing.
 *
 * <p>Construct via {@link #newBuilder()}. The application owns the provider client and its
 * resources.
 */
@Experimental
public final class AzureBlobStorageDriver implements StorageDriver {
  private static final String DRIVER_TYPE = "azure.blobdriver";
  private static final String HASH_ALGORITHM = "sha256";
  private static final int DEFAULT_MAX_PAYLOAD_SIZE = 50 * 1024 * 1024;
  private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-f]{64}");

  private final AzureBlobStorageDriverClient client;
  private final ContainerResolver containerResolver;
  private final String name;
  private final int maxPayloadSize;

  private AzureBlobStorageDriver(Builder builder) {
    client = builder.client;
    containerResolver = builder.containerResolver;
    name = builder.name;
    maxPayloadSize = builder.maxPayloadSize;
  }

  public static Builder newBuilder() {
    return new Builder();
  }

  @Nonnull
  @Override
  public String getName() {
    return name;
  }

  @Nonnull
  @Override
  public String getType() {
    return DRIVER_TYPE;
  }

  @Nonnull
  @Override
  public CompletableFuture<List<StorageDriverClaim>> store(
      @Nonnull StorageDriverStoreContext context, @Nonnull List<Payload> payloads) {
    List<PreparedPayload> prepared = new ArrayList<>(payloads.size());
    String describeSuffix;
    try {
      for (Payload payload : payloads) {
        int size = payload.getSerializedSize();
        if (size > maxPayloadSize) {
          throw new AzureBlobStorageException(
              "payload size " + size + " exceeds maximum " + maxPayloadSize);
        }
      }
      for (Payload payload : payloads) {
        String container = containerResolver.resolveContainer(context, payload);
        if (container == null || container.isEmpty()) {
          throw new AzureBlobStorageException("container resolver returned an empty container");
        }
        byte[] data = payload.toByteArray();
        String hash = PayloadHasher.sha256Hex(data);
        String blobName =
            AzureBlobStorageKey.forPayload(context.getTarget(), context.getNamespace(), hash);
        prepared.add(new PreparedPayload(container, data, blobName, hash));
      }
      describeSuffix = prepared.isEmpty() ? "" : describeSuffix();
    } catch (RuntimeException e) {
      return CompletableFutures.failedFuture(e);
    }
    return CompletableFutures.mapAsync(
        prepared,
        context.getCancellationToken(),
        payload -> uploadIfMissing(payload, describeSuffix));
  }

  /**
   * Uploads a payload unless its object already exists, which is common during replay. Cancelling
   * the returned future cancels whichever request is in flight.
   */
  private CompletableFuture<StorageDriverClaim> uploadIfMissing(
      PreparedPayload payload, String describeSuffix) {
    String container = payload.container;
    String location = requestLocation(container, payload.blobName, describeSuffix);
    StorageDriverClaim claim = claimFor(container, payload.blobName, payload.hash);
    CompletableFuture<StorageDriverClaim> result = new CompletableFuture<>();
    CompletableFuture<Boolean> existenceCheck =
        request(
            () -> client.blobExists(container, payload.blobName),
            "existence check failed " + location,
            Function.identity());
    AtomicReference<CompletableFuture<?>> inFlight = new AtomicReference<>(existenceCheck);
    result.whenComplete(
        (value, error) -> {
          if (result.isCancelled()) {
            inFlight.get().cancel(true);
          }
        });
    existenceCheck.whenComplete(
        (exists, error) -> {
          if (error != null) {
            result.completeExceptionally(CompletableFutures.unwrap(error));
            return;
          }
          if (Boolean.TRUE.equals(exists)) {
            result.complete(claim);
            return;
          }
          if (result.isDone()) {
            // The batch was cancelled or failed while the existence check was finishing.
            return;
          }
          CompletableFuture<StorageDriverClaim> upload =
              request(
                  () -> client.putBlobIfAbsent(container, payload.blobName, payload.data),
                  "upload failed " + location,
                  ignored -> claim);
          inFlight.set(upload);
          // The result may have been cancelled before the upload was recorded as in flight.
          if (result.isCancelled()) {
            upload.cancel(true);
          }
          upload.whenComplete(
              (value, uploadError) -> {
                if (uploadError == null) {
                  result.complete(value);
                } else {
                  result.completeExceptionally(CompletableFutures.unwrap(uploadError));
                }
              });
        });
    return result;
  }

  @Nonnull
  @Override
  public CompletableFuture<List<Payload>> retrieve(
      @Nonnull StorageDriverRetrieveContext context, @Nonnull List<StorageDriverClaim> claims) {
    List<Map<String, String>> validated = new ArrayList<>(claims.size());
    String describeSuffix;
    try {
      for (StorageDriverClaim claim : claims) {
        Map<String, String> data = new HashMap<>(claim.getClaimData());
        String claimContainer = requiredField(data, "container");
        String blobName = requiredField(data, "blob_name");
        String algorithm = requiredField(data, "hash_algorithm");
        if (!HASH_ALGORITHM.equals(algorithm)) {
          throw new AzureBlobStorageException("unsupported hash algorithm \"" + algorithm + "\"");
        }
        String hash = requiredField(data, "hash_value");
        if (!SHA256_HEX.matcher(hash).matches()) {
          throw new AzureBlobStorageException(
              "invalid SHA-256 hash_value " + location(claimContainer, blobName));
        }
        validated.add(data);
      }
      describeSuffix = validated.isEmpty() ? "" : describeSuffix();
    } catch (RuntimeException e) {
      return CompletableFutures.failedFuture(e);
    }
    return CompletableFutures.mapAsync(
        validated,
        context.getCancellationToken(),
        claim -> {
          String claimContainer = claim.get("container");
          String blobName = claim.get("blob_name");
          return request(
              () -> client.getBlob(claimContainer, blobName),
              "download failed " + requestLocation(claimContainer, blobName, describeSuffix),
              data -> verifyAndParse(data, claim));
        });
  }

  private static StorageDriverClaim claimFor(String container, String blobName, String hash) {
    Map<String, String> data = new HashMap<>();
    data.put("container", container);
    data.put("blob_name", blobName);
    data.put("hash_algorithm", HASH_ALGORITHM);
    data.put("hash_value", hash);
    return new StorageDriverClaim(data);
  }

  private static String requiredField(Map<String, String> claim, String field) {
    String value = claim.get(field);
    if (value == null || value.isEmpty()) {
      throw new AzureBlobStorageException("claim missing or empty field \"" + field + "\"");
    }
    return value;
  }

  private static Payload verifyAndParse(byte[] data, Map<String, String> claim) {
    String location = location(claim.get("container"), claim.get("blob_name"));
    String actualHash = PayloadHasher.sha256Hex(data);
    String expectedHash = claim.get("hash_value");
    if (!actualHash.equals(expectedHash)) {
      throw new AzureBlobStorageException(
          "integrity check failed "
              + location
              + ": expected hash "
              + expectedHash
              + ", got "
              + actualHash);
    }
    try {
      return Payload.parseFrom(data);
    } catch (InvalidProtocolBufferException e) {
      throw new AzureBlobStorageException("failed to unmarshal payload " + location, e);
    }
  }

  private static String location(String container, String blobName) {
    return requestLocation(container, blobName, "");
  }

  private static String requestLocation(String container, String blobName, String describeSuffix) {
    return "[container=" + container + ", blob_name=" + blobName + describeSuffix + "]";
  }

  /**
   * Renders {@link AzureBlobStorageDriverClient#describe()} as a {@code ", k=v"} suffix for request
   * failure messages.
   */
  private String describeSuffix() {
    Map<String, String> describe = client.describe();
    if (describe == null || describe.isEmpty()) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    for (Map.Entry<String, String> entry : describe.entrySet()) {
      sb.append(", ").append(entry.getKey()).append("=").append(entry.getValue());
    }
    return sb.toString();
  }

  private static <I, O> CompletableFuture<O> request(
      Supplier<CompletableFuture<I>> start, String failureMessage, Function<I, O> transform) {
    CompletableFuture<I> request;
    try {
      request = start.get();
    } catch (Throwable e) {
      // Errors must fail the future too; otherwise a caller inside a callback would never finish.
      return CompletableFutures.failedFuture(withContext(failureMessage, e));
    }
    if (request == null) {
      return CompletableFutures.failedFuture(
          new AzureBlobStorageException(failureMessage + ": client returned a null future"));
    }
    CompletableFuture<O> result =
        request.handle(
            (value, error) -> {
              if (error != null) {
                throw withContext(failureMessage, error);
              }
              return transform.apply(value);
            });
    result.whenComplete(
        (value, error) -> {
          if (result.isCancelled()) {
            request.cancel(true);
          }
        });
    return result;
  }

  private static AzureBlobStorageException withContext(String message, Throwable error) {
    Throwable cause = CompletableFutures.unwrap(error);
    String causeMessage = cause.getMessage() != null ? cause.getMessage() : cause.toString();
    return new AzureBlobStorageException(message + ": " + causeMessage, cause);
  }

  private static final class PreparedPayload {
    final String container;
    final byte[] data;
    final String blobName;
    final String hash;

    PreparedPayload(String container, byte[] data, String blobName, String hash) {
      this.container = container;
      this.data = data;
      this.blobName = blobName;
      this.hash = hash;
    }
  }

  @Experimental
  public static final class Builder {
    private AzureBlobStorageDriverClient client;
    private ContainerResolver containerResolver;
    private String name = DRIVER_TYPE;
    private int maxPayloadSize = DEFAULT_MAX_PAYLOAD_SIZE;

    private Builder() {}

    /** Required. The client used for storage operations. */
    public Builder setClient(@Nonnull AzureBlobStorageDriverClient client) {
      this.client = Objects.requireNonNull(client, "client");
      return this;
    }

    /**
     * Stores every payload in a fixed, nonempty container. Convenience for a {@link
     * ContainerResolver} that always returns {@code container}. The last of {@code
     * setContainer}/{@code setContainerResolver} wins.
     */
    public Builder setContainer(@Nonnull String container) {
      String fixed = nonempty(container, "container");
      this.containerResolver = (context, payload) -> fixed;
      return this;
    }

    /**
     * Selects the upload container per payload. Downloads use the container recorded in each
     * reference, in the storage account of the client performing the download. The last of {@code
     * setContainer}/{@code setContainerResolver} wins.
     */
    public Builder setContainerResolver(@Nonnull ContainerResolver containerResolver) {
      this.containerResolver = Objects.requireNonNull(containerResolver, "containerResolver");
      return this;
    }

    /**
     * Nonempty, stable identifier for this driver. Defaults to {@code "azure.blobdriver"}. Keep the
     * name registered on clients and workers for as long as stored references exist.
     */
    public Builder setName(@Nonnull String name) {
      this.name = nonempty(name, "name");
      return this;
    }

    /** Maximum serialized upload size in bytes. Must be positive; defaults to 50 MiB. */
    public Builder setMaxPayloadSize(int maxPayloadSize) {
      if (maxPayloadSize <= 0) {
        throw new IllegalArgumentException(
            "maxPayloadSize must be positive, got " + maxPayloadSize);
      }
      this.maxPayloadSize = maxPayloadSize;
      return this;
    }

    public AzureBlobStorageDriver build() {
      if (client == null) {
        throw new IllegalStateException("client is required");
      }
      if (containerResolver == null) {
        throw new IllegalStateException("a container or container resolver is required");
      }
      return new AzureBlobStorageDriver(this);
    }

    private static String nonempty(String value, String field) {
      Objects.requireNonNull(value, field);
      if (value.isEmpty()) {
        throw new IllegalArgumentException(field + " must not be empty");
      }
      return value;
    }
  }
}
