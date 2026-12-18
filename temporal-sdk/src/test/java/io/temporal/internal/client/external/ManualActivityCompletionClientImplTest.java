package io.temporal.internal.client.external;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.uber.m3.tally.NoopScope;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.workflowservice.v1.GetSystemInfoResponse;
import io.temporal.client.ActivityCompletionFailureException;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.failure.ApplicationFailure;
import io.temporal.internal.payload.storage.ExternalStorageException;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.payload.context.NexusSerializationContext;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.payload.storage.PayloadCache;
import io.temporal.payload.storage.StorageDriver;
import io.temporal.payload.storage.StorageDriverActivityInfo;
import io.temporal.payload.storage.StorageDriverClaim;
import io.temporal.payload.storage.StorageDriverNexusInfo;
import io.temporal.payload.storage.StorageDriverRetrieveContext;
import io.temporal.payload.storage.StorageDriverStoreContext;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.Before;
import org.junit.Test;

public class ManualActivityCompletionClientImplTest {
  private final RuntimeException storageFailure = new RuntimeException("storage failed");
  private final List<StorageDriverTargetInfo> targets = new CopyOnWriteArrayList<>();
  private WorkflowServiceStubs service;
  private ExternalStorageRunner externalStorage;

  @Before
  public void setUp() {
    service = mock(WorkflowServiceStubs.class);
    when(service.getServerCapabilities())
        .thenReturn(() -> GetSystemInfoResponse.Capabilities.getDefaultInstance());
    when(service.getOptions()).thenReturn(WorkflowServiceStubsOptions.getDefaultInstance());
    externalStorage =
        ExternalStorageRunner.create(
            ExternalStorage.newBuilder()
                .setDriver(new FailingDriver())
                .setPayloadSizeThreshold(0)
                .setMaxConcurrentPayloadVisits(1)
                .build(),
            "default",
            PayloadCache.disabled(),
            new NoopScope());
  }

  @Test
  public void taskTokenCompletionWrapsStorageFailure() {
    ManualActivityCompletionClientImpl client = taskTokenClient();

    ActivityCompletionFailureException failure =
        assertThrows(ActivityCompletionFailureException.class, () -> client.complete("result"));

    assertTrue(failure.getCause() instanceof ExternalStorageException);
    assertSame(storageFailure, failure.getCause().getCause());
    verify(service, never()).blockingStub();
  }

  @Test
  public void byIdFailureWrapsStorageFailure() {
    ManualActivityCompletionClientImpl client = byIdClient();

    ActivityCompletionFailureException failure =
        assertThrows(
            ActivityCompletionFailureException.class,
            () -> client.fail(ApplicationFailure.newFailure("activity failed", "test", "details")));

    assertTrue(failure.getCause() instanceof ExternalStorageException);
    assertSame(storageFailure, failure.getCause().getCause());
    verify(service, never()).blockingStub();
  }

  @Test
  public void taskTokenCancellationIgnoresStorageFailure() {
    taskTokenClient().reportCancellation("details");

    verify(service, never()).blockingStub();
  }

  @Test
  public void byIdCancellationIgnoresStorageFailure() {
    byIdClient().reportCancellation("details");

    verify(service, never()).blockingStub();
  }

  @Test
  public void anOutcomeForANexusCallerTargetsTheOperationAndAHeartbeatTheActivity() {
    StorageDriverActivityInfo activity =
        new StorageDriverActivityInfo(
            "test-namespace", "activity-id", "activity-run-id", "activity-type");
    StorageDriverNexusInfo operation = new StorageDriverNexusInfo("endpoint", "svc", "op");
    ManualActivityCompletionClientImpl client =
        new ManualActivityCompletionClientImpl(
            service,
            "test-namespace",
            "test-identity",
            DefaultDataConverter.newDefaultInstance(),
            new NoopScope(),
            null,
            WorkflowExecution.newBuilder().setRunId("activity-run-id").build(),
            "activity-id",
            new NexusSerializationContext("endpoint", "svc", "op"),
            activity,
            externalStorage);

    assertThrows(ActivityCompletionFailureException.class, () -> client.complete("result"));
    assertThrows(
        ActivityCompletionFailureException.class,
        () -> client.fail(ApplicationFailure.newFailure("activity failed", "test", "details")));
    client.reportCancellation("details");
    assertThrows(ActivityCompletionFailureException.class, () -> client.recordHeartbeat("beat"));

    assertEquals(Arrays.asList(operation, operation, operation, activity), targets);
  }

  private ManualActivityCompletionClientImpl taskTokenClient() {
    return new ManualActivityCompletionClientImpl(
        service,
        "test-namespace",
        "test-identity",
        DefaultDataConverter.newDefaultInstance(),
        new NoopScope(),
        new byte[] {1, 2, 3},
        null,
        null,
        null,
        new StorageDriverActivityInfo(
            "test-namespace", "activity-id", "activity-run-id", "activity-type"),
        externalStorage);
  }

  private ManualActivityCompletionClientImpl byIdClient() {
    return new ManualActivityCompletionClientImpl(
        service,
        "test-namespace",
        "test-identity",
        DefaultDataConverter.newDefaultInstance(),
        new NoopScope(),
        null,
        WorkflowExecution.newBuilder().setRunId("activity-run-id").build(),
        "activity-id",
        null,
        new StorageDriverActivityInfo(
            "test-namespace", "activity-id", "activity-run-id", "activity-type"),
        externalStorage);
  }

  private final class FailingDriver implements StorageDriver {
    @Override
    public String getName() {
      return "test";
    }

    @Override
    public String getType() {
      return "test";
    }

    @Override
    public CompletableFuture<List<StorageDriverClaim>> store(
        StorageDriverStoreContext context, List<Payload> payloads) {
      targets.add(context.getTarget());
      CompletableFuture<List<StorageDriverClaim>> result = new CompletableFuture<>();
      result.completeExceptionally(storageFailure);
      return result;
    }

    @Override
    public CompletableFuture<List<Payload>> retrieve(
        StorageDriverRetrieveContext context, List<StorageDriverClaim> claims) {
      throw new UnsupportedOperationException();
    }
  }
}
