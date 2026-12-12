package io.temporal.workflow.nexus;

import static org.junit.Assert.*;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import io.nexusrpc.Operation;
import io.nexusrpc.Service;
import io.nexusrpc.handler.OperationHandler;
import io.nexusrpc.handler.OperationImpl;
import io.nexusrpc.handler.ServiceImpl;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.workflowservice.v1.SignalWithStartWorkflowExecutionRequest;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.common.converter.RawValue;
import io.temporal.failure.ApplicationFailure;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.internal.payload.visitor.SystemNexusPayloads;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.testing.CloudTestExclusion.RequiresCloudProvisioning;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import io.temporal.workflow.NexusOperationOptions;
import io.temporal.workflow.NexusServiceOptions;
import io.temporal.workflow.NexusServiceStub;
import io.temporal.workflow.SignalWithStartWorkflowRequest;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.annotation.Nonnull;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

/**
 * A caller workflow sends a marked system Nexus envelope to an ordinary Nexus endpoint. The handler
 * worker must decode the payloads in the envelope with its own codec and converter. The codec must
 * not receive the envelope.
 */
@CloudTestExclusionNote("Cloud CI does not provision the Nexus endpoint required by this test.")
@Category(RequiresCloudProvisioning.class)
@RunWith(Parameterized.class)
public class SystemPayloadOperationInputTest {
  private static final String SERVICE = "SystemPayloadInputService";
  private static final String OPERATION = "decode";

  @Parameterized.Parameters(name = "externalStorage={0}")
  public static Object[] externalStorageModes() {
    return new Object[] {false, true};
  }

  private final boolean externalStorageEnabled;
  private final TestStorageDriver storageDriver = TestStorageDriver.named("system-input");
  private final DataConverter handlerConverter =
      new CodecDataConverter(
          DefaultDataConverter.STANDARD_INSTANCE,
          Collections.singletonList(new EnvelopeRejectingCodec(new WrappingCodec())));

  @Rule public final SDKTestWorkflowRule rule;

  public SystemPayloadOperationInputTest(boolean externalStorageEnabled) {
    this.externalStorageEnabled = externalStorageEnabled;
    rule =
        SDKTestWorkflowRule.newBuilder()
            .setNexusServiceImplementation(new SystemPayloadInputServiceImpl())
            .setWorkflowClientOptions(
                io.temporal.client.WorkflowClientOptions.newBuilder()
                    .setDataConverter(handlerConverter)
                    .setExternalStorage(
                        externalStorageEnabled
                            ? ExternalStorage.newBuilder()
                                .setDriver(storageDriver)
                                .setPayloadSizeThreshold(0)
                                .build()
                            : null)
                    .build())
            .build();
  }

  @Test
  public void handlerDecodesTheEmbeddedPayloadsOfAMarkedEnvelope() throws Exception {
    // In the real system path, the caller codec encodes each embedded payload and does not encode
    // the envelope. This step does the same work before the workflow starts. The handler converter
    // has the same WrappingCodec as the caller, so the embedded input goes out encoded.
    Payloads embedded = handlerConverter.toPayloads("workflow-input").get();
    Payload envelope =
        SystemNexusPayloads.pack(
            SignalWithStartWorkflowExecutionRequest.newBuilder().setInput(embedded).build());

    // The real system path uses the __temporal_system endpoint, and the server handles it. Thus the
    // caller sends the envelope to a user endpoint as a RawValue. CodecDataConverter encodes a
    // RawValue as one payload, so a caller codec that encodes would hide the system marker. The
    // caller codec only decodes the result and the storage references that the handler encodes.
    WorkflowClient callerClient =
        WorkflowClient.newInstance(
            rule.getWorkflowServiceStubs(),
            rule.getWorkflowClient().getOptions().toBuilder()
                .setDataConverter(
                    new CodecDataConverter(
                        DefaultDataConverter.STANDARD_INSTANCE,
                        Collections.singletonList(new DecodeOnlyCodec(new WrappingCodec()))))
                .build());
    String callerTaskQueue = rule.getTaskQueue() + "-caller";
    WorkerFactory callerFactory = WorkerFactory.newInstance(callerClient);
    Worker callerWorker = callerFactory.newWorker(callerTaskQueue);
    callerWorker.registerWorkflowImplementationTypes(CallerImpl.class);
    callerFactory.start();
    try {
      Caller caller =
          callerClient.newWorkflowStub(
              Caller.class,
              WorkflowOptions.newBuilder()
                  .setTaskQueue(callerTaskQueue)
                  .setWorkflowRunTimeout(Duration.ofSeconds(30))
                  .build());
      assertEquals(
          "handled-workflow-input",
          caller.call(rule.getNexusEndpoint().getSpec().getName(), envelope));
    } finally {
      callerFactory.shutdownNow();
      callerFactory.awaitTermination(10, TimeUnit.SECONDS);
    }

    if (externalStorageEnabled) {
      assertTrue("The caller must store the embedded input", storageDriver.stores.get() > 0);
      assertTrue(
          "The handler must retrieve the embedded input before it decodes it",
          storageDriver.retrieves.get() > 0);
      assertTrue(
          "The storage must contain the encoded embedded input",
          storageDriver.storedData.contains(embedded.getPayloads(0).getData().toStringUtf8()));
      assertFalse(
          "The storage must not contain the envelope",
          storageDriver.storedData.contains(envelope.getData().toStringUtf8()));
    } else {
      assertEquals(0, storageDriver.stores.get());
      assertEquals(0, storageDriver.retrieves.get());
    }
  }

  @WorkflowInterface
  public interface Caller {
    @WorkflowMethod
    String call(String endpoint, Payload envelope);
  }

  public static class CallerImpl implements Caller {
    @Override
    public String call(String endpoint, Payload envelope) {
      NexusServiceStub stub =
          Workflow.newUntypedNexusServiceStub(
              SERVICE,
              NexusServiceOptions.newBuilder()
                  .setEndpoint(endpoint)
                  .setOperationOptions(
                      NexusOperationOptions.newBuilder()
                          .setScheduleToCloseTimeout(Duration.ofSeconds(20))
                          .build())
                  .build());
      return stub.execute(OPERATION, String.class, new RawValue(envelope));
    }
  }

  @Service(name = SERVICE)
  public interface SystemPayloadInputService {
    @Operation(name = OPERATION)
    String decode(SignalWithStartWorkflowRequest input);
  }

  @ServiceImpl(service = SystemPayloadInputService.class)
  public static class SystemPayloadInputServiceImpl {
    @OperationImpl
    public OperationHandler<SignalWithStartWorkflowRequest, String> decode() {
      return OperationHandler.sync(
          (context, details, input) -> "handled-" + input.getArgs().get(0));
    }
  }

  /**
   * Replaces each payload with a payload that contains it. A payload that this codec did not decode
   * keeps an encoding that the default converter does not know.
   */
  private static final class WrappingCodec implements PayloadCodec {
    private static final ByteString ENCODING = ByteString.copyFromUtf8("test/wrapped");

    @Nonnull
    @Override
    public List<Payload> encode(@Nonnull List<Payload> payloads) {
      return payloads.stream()
          .map(
              payload ->
                  Payload.newBuilder()
                      .putMetadata("encoding", ENCODING)
                      .setData(payload.toByteString())
                      .build())
          .collect(Collectors.toList());
    }

    @Nonnull
    @Override
    public List<Payload> decode(@Nonnull List<Payload> payloads) {
      return payloads.stream().map(WrappingCodec::unwrap).collect(Collectors.toList());
    }

    private static Payload unwrap(Payload payload) {
      if (!ENCODING.equals(payload.getMetadataMap().get("encoding"))) {
        return payload;
      }
      try {
        return Payload.parseFrom(payload.getData());
      } catch (InvalidProtocolBufferException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  /** Fails with a non-retryable failure if it receives a marked system Nexus envelope. */
  private static final class EnvelopeRejectingCodec implements PayloadCodec {
    private final PayloadCodec delegate;

    EnvelopeRejectingCodec(PayloadCodec delegate) {
      this.delegate = delegate;
    }

    @Nonnull
    @Override
    public List<Payload> encode(@Nonnull List<Payload> payloads) {
      rejectEnvelopes(payloads);
      return delegate.encode(payloads);
    }

    @Nonnull
    @Override
    public List<Payload> decode(@Nonnull List<Payload> payloads) {
      rejectEnvelopes(payloads);
      return delegate.decode(payloads);
    }

    private static void rejectEnvelopes(List<Payload> payloads) {
      for (Payload payload : payloads) {
        if (SystemNexusPayloads.isSystemPayload(payload)) {
          throw ApplicationFailure.newNonRetryableFailure(
              "The user codec received a system Nexus envelope", "SystemEnvelopeInUserCodec");
        }
      }
    }
  }

  /** Decodes with the delegate and returns each payload without change when it encodes. */
  private static final class DecodeOnlyCodec implements PayloadCodec {
    private final PayloadCodec delegate;

    DecodeOnlyCodec(PayloadCodec delegate) {
      this.delegate = delegate;
    }

    @Nonnull
    @Override
    public List<Payload> encode(@Nonnull List<Payload> payloads) {
      return payloads;
    }

    @Nonnull
    @Override
    public List<Payload> decode(@Nonnull List<Payload> payloads) {
      return delegate.decode(payloads);
    }
  }
}
