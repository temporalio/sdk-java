# Azure Blob Storage Driver

Temporal's experimental Azure Blob Storage Driver for External Storage. Uses the official
[Azure Storage Blob client library for Java](https://learn.microsoft.com/java/api/overview/azure/storage-blob-readme).

## Usage

Construct the Azure Blob Storage driver:

```java
import com.azure.identity.DefaultAzureCredentialBuilder;
import com.azure.storage.blob.BlobServiceAsyncClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import io.temporal.payload.storage.azureblobdriver.AzureBlobStorageDriver;
import io.temporal.payload.storage.azureblobdriver.azuresdk.AzureBlobStorageClientAdapter;

BlobServiceAsyncClient blobService =
  new BlobServiceClientBuilder()
    .endpoint("https://myaccount.blob.core.windows.net")
    .credential(new DefaultAzureCredentialBuilder().build())
    .buildAsyncClient();

AzureBlobStorageClientAdapter storageClient =
  AzureBlobStorageClientAdapter.newBuilder().setBlobServiceClient(blobService).build();

AzureBlobStorageDriver driver =
  AzureBlobStorageDriver.newBuilder()
    .setClient(storageClient)
    .setContainer("temporal-payloads")
    .build();
```

`DefaultAzureCredentialBuilder` comes from `com.azure:azure-identity`, which this driver does not
depend on. Any credential the Azure client accepts works, including Microsoft Entra Workload
Identity.

To choose a container per payload, use `setContainerResolver` instead of `setContainer`:

```java
AzureBlobStorageDriver driver =
  AzureBlobStorageDriver.newBuilder()
    .setClient(storageClient)
    .setContainerResolver((context, payload) -> "temporal-payloads-" + tenantOf(context))
    .build();
```

Register the driver in external storage config:

```java
import io.temporal.payload.storage.ExternalStorage;

ExternalStorage externalStorage =
  ExternalStorage.newBuilder()
    .setDriver(driver)
    .build();
```

The application owns the Azure client; see [Configuration](#configuration).

## Configuration

The adapter uses the Azure client's asynchronous API and owns no threads or connections, so it
needs no closing. It delivers results to the driver on Reactor's shared bounded elastic scheduler,
so hashing and parsing downloaded payloads never run on the HTTP client's I/O threads. Supply a
different scheduler with `setScheduler(...)`.

Configure credentials, the HTTP client and its connection pool, retries, and timeouts on
`BlobServiceClientBuilder`. Cancelling a store or retrieve cancels its in-flight requests.

Worker slots (`setMaxConcurrentActivityExecutionSize` and
`setMaxConcurrentWorkflowTaskExecutionSize`) only loosely limit concurrent storage calls. Each store
or retrieve sends one request per payload at the same time and holds all of those payloads in
memory, and the SDK can process several batches per task. Local activities, Nexus operations, and
clients also use the driver. Lower slots to reduce peak load and memory.

Create containers first. Grant the
`Microsoft.Storage/storageAccounts/blobServices/containers/blobs/read` and `.../blobs/write` data
actions, for example with the `Storage Blob Data Contributor` role scoped to the container.
References record the container but not the storage account: every client and worker that reads
them must use a `BlobServiceAsyncClient` for the same account.

Payloads up to 256 MiB upload in a single request by default. Larger payloads, or payloads above
the `maxSingleUploadSize` set with `setParallelTransferOptions(...)`, upload as staged blocks.
Staged uploads still never replace an existing blob, but an existing blob is detected only when the
blocks are committed.

Retain blobs for as long as workflow histories may need them, including replay; see
[Temporal's lifecycle guidance](https://docs.temporal.io/external-storage#lifecycle-management-for-external-storage).

Use `setName(...)` for multiple drivers (default: `azure.blobdriver`). Keep names registered on
clients and workers while references exist. The upload threshold defaults to 256 KiB;
`setMaxPayloadSize(...)` limits serialized payloads to 50 MiB by default.

## Blob names and integrity

Blobs store the full Temporal payload, including metadata. Names include the namespace,
available workflow or activity identifiers, and a SHA-256 hash:

```text
v0/ns/{namespace}/wt/{workflow-type}/wi/{workflow-id}/ri/{run-id}/d/sha256/{hex-digest}
v0/ns/{namespace}/at/{activity-type}/ai/{activity-id}/ri/{run-id}/d/sha256/{hex-digest}
v0/ns/{namespace}/d/sha256/{hex-digest}
```

The last form is used when no target is available, with the namespace of the client or worker
performing the store. Empty or missing fields use `null`, including an empty namespace on a
workflow or activity target. Names preserve readable Unicode and percent-encode, within individual
fields:

- `/`, `\`, and `%`;
- control characters, unpaired surrogates, private-use code points, and Unicode noncharacters that
  [Azure blob names](https://learn.microsoft.com/rest/api/storageservices/naming-and-referencing-containers--blobs--and-metadata)
  do not allow or recommend against;
- a trailing `.`, because Azure path segments should not end with a dot.

Names over 1,024 UTF-8 bytes fall back to `v0/ns/{namespace}/d/sha256/{hex-digest}`, retaining
the namespace for access policies. A namespace too long to fit in that name, over about 940 bytes,
makes Azure reject the upload, and the store fails. These names match the Python SDK's
Azure Blob Storage driver.
Identical payload bytes in the same context reuse a blob. The driver checks whether the blob exists
before uploading, so repeated payloads, such as those stored again during replay, are not sent
twice. Uploads never overwrite existing blobs, and downloads verify the hash before decoding.

References record `container`, `blob_name`, `hash_algorithm`, and `hash_value`. Downloads use the
recorded container, so changing the upload container or resolver does not invalidate earlier
references.

## Testing

```bash
./gradlew :temporal-payload-storage-azureblobdriver:test :temporal-payload-storage-azureblobdriver-azuresdk:test
```

Gradle installs [Azurite](https://github.com/Azure/Azurite), Microsoft's Azure Storage emulator,
from npm into `~/.gradle/caches/azurite`. This requires Node.js 22 or later; an `azurite-blob`
executable already on `PATH` is used instead. JUnit starts Azurite with in-memory storage on a free
local port and stops it afterward.
