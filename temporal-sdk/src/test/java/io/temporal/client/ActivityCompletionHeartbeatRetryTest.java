package io.temporal.client;

import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.uber.m3.tally.NoopScope;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.api.workflowservice.v1.GetSystemInfoResponse;
import io.temporal.api.workflowservice.v1.RecordActivityTaskHeartbeatByIdResponse;
import io.temporal.api.workflowservice.v1.RecordActivityTaskHeartbeatResponse;
import io.temporal.api.workflowservice.v1.WorkflowServiceGrpc;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.internal.client.external.ManualActivityCompletionClientFactory;
import io.temporal.serviceclient.RpcRetryOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import java.time.Duration;
import java.util.Optional;
import org.junit.Before;
import org.junit.Test;

public class ActivityCompletionHeartbeatRetryTest {
  private final WorkflowServiceGrpc.WorkflowServiceBlockingStub stub =
      mock(WorkflowServiceGrpc.WorkflowServiceBlockingStub.class);
  private ActivityCompletionClient client;

  @Before
  public void setUp() {
    WorkflowServiceStubs service = mock(WorkflowServiceStubs.class);
    when(service.getServerCapabilities())
        .thenReturn(() -> GetSystemInfoResponse.Capabilities.getDefaultInstance());
    RpcRetryOptions options =
        RpcRetryOptions.newBuilder()
            .setInitialInterval(Duration.ofMillis(1))
            .setCongestionInitialInterval(Duration.ofMillis(1))
            .setMaximumAttempts(3)
            .validateBuildWithDefaults();
    when(service.getOptions())
        .thenReturn(
            WorkflowServiceStubsOptions.newBuilder()
                .setRpcRetryOptions(options)
                .validateAndBuildWithDefaults());
    when(service.blockingStub()).thenReturn(stub);
    when(stub.withOption(any(), any())).thenReturn(stub);
    client =
        new ActivityCompletionClientImpl(
            ManualActivityCompletionClientFactory.newFactory(
                service, "namespace", "identity", DefaultDataConverter.newDefaultInstance()),
            () -> {},
            new NoopScope(),
            null);
  }

  @Test
  public void retriesTransientErrorsByTaskToken() {
    when(stub.recordActivityTaskHeartbeat(any()))
        .thenThrow(Status.RESOURCE_EXHAUSTED.asRuntimeException())
        .thenThrow(Status.DEADLINE_EXCEEDED.asRuntimeException())
        .thenReturn(RecordActivityTaskHeartbeatResponse.getDefaultInstance());

    client.heartbeat(new byte[] {1}, "progress");

    verify(stub, times(3)).recordActivityTaskHeartbeat(any());
  }

  @Test
  public void retriesTransientErrorsByActivityId() {
    when(stub.recordActivityTaskHeartbeatById(any()))
        .thenThrow(Status.UNAVAILABLE.asRuntimeException())
        .thenReturn(RecordActivityTaskHeartbeatByIdResponse.getDefaultInstance());

    client.heartbeat("workflow", Optional.of("run"), "activity", "progress");

    verify(stub, times(2)).recordActivityTaskHeartbeatById(any());
  }

  @Test
  public void doesNotRetryMissingActivity() {
    when(stub.recordActivityTaskHeartbeat(any())).thenThrow(Status.NOT_FOUND.asRuntimeException());

    assertThrows(
        ActivityNotExistsException.class, () -> client.heartbeat(new byte[] {1}, "progress"));

    verify(stub).recordActivityTaskHeartbeat(any());
  }

  @Test
  public void doesNotRetryOversizedHeartbeat() {
    when(stub.recordActivityTaskHeartbeatById(any()))
        .thenThrow(
            Status.RESOURCE_EXHAUSTED
                .withDescription("grpc: received message larger than max")
                .asRuntimeException());

    assertThrows(
        ActivityCompletionFailureException.class,
        () -> client.heartbeatStandalone("activity", Optional.empty(), "progress"));

    verify(stub).recordActivityTaskHeartbeatById(any());
  }

  @Test
  public void respectsTheConfiguredAttemptLimit() {
    StatusRuntimeException unavailable = Status.UNAVAILABLE.asRuntimeException();
    when(stub.recordActivityTaskHeartbeat(any())).thenThrow(unavailable);

    ActivityCompletionFailureException failure =
        assertThrows(
            ActivityCompletionFailureException.class,
            () -> client.heartbeat(new byte[] {1}, "progress"));

    assertSame(unavailable, failure.getCause());
    verify(stub, times(3)).recordActivityTaskHeartbeat(any());
  }
}
