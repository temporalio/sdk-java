package io.temporal.internal.nexus.system;

import static org.junit.Assert.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

import com.google.protobuf.ByteString;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.workflowservice.v1.SignalWithStartWorkflowExecutionRequest;
import io.temporal.common.converter.*;
import io.temporal.internal.payload.visitor.SystemNexusPayloads;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.context.SerializationContext;
import io.temporal.payload.context.WorkflowSerializationContext;
import io.temporal.workflow.*;
import io.temporal.workflow.internal.SystemNexusOperations;
import java.lang.reflect.Type;
import java.util.*;
import java.util.stream.Collectors;
import javax.annotation.Nonnull;
import org.junit.Test;

public class SystemNexusDataConverterTest {
  private static final String SERVICE = "temporal.api.workflowservice.v1.WorkflowService";
  private static final String OPERATION = "SignalWithStartWorkflowExecution";

  private static SignalWithStartWorkflowRequest request(String id) {
    return SignalWithStartWorkflowRequest.newBuilder()
        .setNamespace("destination")
        .setWorkflowId(id)
        .setWorkflow("Target")
        .setTaskQueue("queue")
        .setSignal("notify")
        .setArgs(Arrays.asList("workflow", 42))
        .setSignalArgs(Collections.singletonList("signal"))
        .setMemo(Collections.singletonMap("memo", "value"))
        .setHeaders(
            Collections.singletonMap(
                "trace", DefaultDataConverter.STANDARD_INSTANCE.toPayload("trace-value").get()))
        .setUserMetadata(UserMetadata.newBuilder().setStaticSummary("summary").build())
        .build();
  }

  @Test
  public void decodesUnmarkedServerResponse() {
    Payload response =
        SystemNexusPayloads.pack(
                io.temporal.api.workflowservice.v1.SignalWithStartWorkflowExecutionResponse
                    .newBuilder()
                    .setRunId("run")
                    .setStarted(true)
                    .build())
            .toBuilder()
            .removeMetadata("__temporal_system_payload")
            .build();
    assertFalse(SystemNexusPayloads.isSystemPayload(response));
    SignalWithStartWorkflowResponse decoded =
        new SystemNexusDataConverter(DefaultDataConverter.STANDARD_INSTANCE)
            .fromPayload(
                response,
                SignalWithStartWorkflowResponse.class,
                SignalWithStartWorkflowResponse.class);
    assertEquals("run", decoded.getRunId());
    assertEquals(Boolean.TRUE, decoded.getStarted());
  }

  @Test
  public void nestedPayloadsUseDestinationContextAndOuterEnvelopeBypassesCodecs() throws Exception {
    SignalWithStartWorkflowRequest request = request("target");
    WorkflowSerializationContext context =
        (WorkflowSerializationContext)
            SystemNexusOperations.serializationContext(SERVICE, OPERATION, request);
    assertEquals("destination", context.getNamespace());
    assertEquals("target", context.getWorkflowId());
    DataConverter user =
        new CodecDataConverter(
                DefaultDataConverter.STANDARD_INSTANCE,
                Collections.singletonList(new ContextCodec(null)))
            .withContext(context);
    SystemNexusDataConverter converter = new SystemNexusDataConverter(user);
    Payload encoded = converter.toPayload(request).get();
    assertTrue(SystemNexusPayloads.isSystemPayload(encoded));
    assertFalse(encoded.getMetadataMap().containsKey("test-context"));
    SignalWithStartWorkflowExecutionRequest wire =
        SignalWithStartWorkflowExecutionRequest.parseFrom(encoded.getData());
    assertEquals("", wire.getRequestId());
    assertEquals(
        "target", wire.getInput().getPayloads(0).getMetadataOrThrow("test-context").toStringUtf8());
    assertEquals(
        "target",
        wire.getSignalInput().getPayloads(0).getMetadataOrThrow("test-context").toStringUtf8());
    assertEquals(
        "target",
        wire.getMemo().getFieldsOrThrow("memo").getMetadataOrThrow("test-context").toStringUtf8());
    assertArrayEquals(
        request.getArgs().toArray(),
        user.fromPayloads(
            Optional.of(wire.getInput()),
            new Class<?>[] {String.class, Integer.class},
            new Type[] {String.class, Integer.class}));
    assertEquals(
        "signal",
        user.fromPayloads(0, Optional.of(wire.getSignalInput()), String.class, String.class));
    assertEquals(
        "value",
        user.fromPayload(wire.getMemo().getFieldsOrThrow("memo"), String.class, String.class));
    assertEquals(request.getHeaders().get("trace"), wire.getHeader().getFieldsOrThrow("trace"));
    assertEquals(
        "summary",
        user.fromPayload(wire.getUserMetadata().getSummary(), String.class, String.class));
  }

  @Test
  public void customDataConverterReceivesUserValuesWithoutSystemEnvelopeHandling()
      throws Exception {
    SignalWithStartWorkflowRequest request = request("target");
    DataConverter user =
        mock(DataConverter.class, delegatesTo(DefaultDataConverter.STANDARD_INSTANCE));
    SystemNexusDataConverter converter = new SystemNexusDataConverter(user);
    Payload encoded = converter.toPayload(request).get();
    assertTrue(SystemNexusPayloads.isSystemPayload(encoded));
    SignalWithStartWorkflowExecutionRequest wire =
        SignalWithStartWorkflowExecutionRequest.parseFrom(encoded.getData());
    assertEquals("target", wire.getWorkflowId());
    verify(user).toPayloads("workflow", 42);
    verify(user).toPayloads("signal");
    verify(user).toPayload("value");
    verify(user, never()).toPayload(request);
    verify(user, never()).toPayload(isA(com.google.protobuf.Message.class));
    assertEquals(2, wire.getInput().getPayloadsCount());
    assertEquals(1, wire.getSignalInput().getPayloadsCount());
    assertEquals(request.getHeaders().get("trace"), wire.getHeader().getFieldsOrThrow("trace"));
  }

  @Test
  public void requestRoundTripsAndDecodesEachEmbeddedPayloadAsAnObject() {
    SignalWithStartWorkflowRequest request = request("target");
    SystemNexusDataConverter converter =
        new SystemNexusDataConverter(DefaultDataConverter.STANDARD_INSTANCE);
    Payload encoded = converter.toPayload(request).get();

    SignalWithStartWorkflowRequest decoded =
        converter.fromPayload(
            encoded, SignalWithStartWorkflowRequest.class, SignalWithStartWorkflowRequest.class);

    assertEquals(Arrays.asList("workflow", 42), decoded.getArgs());
    assertEquals(Collections.singletonList("signal"), decoded.getSignalArgs());
    assertEquals(Collections.singletonMap("memo", "value"), decoded.getMemo());
    assertEquals(request.getHeaders(), decoded.getHeaders());
    assertEquals("summary", decoded.getUserMetadata().getStaticSummary());
    assertEquals("target", decoded.getWorkflowId());
    assertEquals("destination", decoded.getNamespace());
    assertThrows(IllegalStateException.class, SystemNexusDataConverter::currentDataConverter);
  }

  @Test
  public void userConverterFailureInARequestIsNotWrapped() {
    RuntimeException failure = new IllegalStateException("codec server unavailable");
    DataConverter user =
        mock(DataConverter.class, delegatesTo(DefaultDataConverter.STANDARD_INSTANCE));
    SystemNexusDataConverter converter = new SystemNexusDataConverter(user);
    Payload encoded = converter.toPayload(request("target")).get();
    doThrow(failure).when(user).fromPayload(any(), any(), any());

    assertSame(
        failure,
        assertThrows(
            RuntimeException.class,
            () ->
                converter.fromPayload(
                    encoded,
                    SignalWithStartWorkflowRequest.class,
                    SignalWithStartWorkflowRequest.class)));
  }

  @Test
  public void invalidEnvelopeIsADataConverterException() {
    Payload invalid =
        SystemNexusPayloads.pack(SignalWithStartWorkflowExecutionRequest.getDefaultInstance())
            .toBuilder()
            .setData(ByteString.copyFrom(new byte[] {(byte) 0xff}))
            .build();

    DataConverterException failure =
        assertThrows(
            DataConverterException.class,
            () ->
                new SystemNexusDataConverter(DefaultDataConverter.STANDARD_INSTANCE)
                    .fromPayload(
                        invalid,
                        SignalWithStartWorkflowRequest.class,
                        SignalWithStartWorkflowRequest.class));
    assertTrue(
        failure.getCause() instanceof io.temporal.internal.payload.visitor.SystemPayloadException);
  }

  @Test
  public void responseAndRawValuesRoundTripAndConverterScopesRestore() {
    SystemNexusDataConverter converter =
        new SystemNexusDataConverter(DefaultDataConverter.STANDARD_INSTANCE);
    SignalWithStartWorkflowResponse response =
        SignalWithStartWorkflowResponse.newBuilder().setRunId("run").setStarted(true).build();
    Payload encoded = converter.toPayload(response).get();
    assertEquals(
        "run",
        converter
            .fromPayload(
                encoded,
                SignalWithStartWorkflowResponse.class,
                SignalWithStartWorkflowResponse.class)
            .getRunId());
    assertSame(encoded, converter.toPayload(new RawValue(encoded)).get());
    assertThrows(IllegalStateException.class, SystemNexusDataConverter::currentDataConverter);
  }

  @Test
  public void converterScopesRestoreAfterNestedFailure() {
    DataConverter outer = DefaultDataConverter.STANDARD_INSTANCE;
    DataConverter inner = new DefaultDataConverter();
    assertThrows(IllegalStateException.class, SystemNexusDataConverter::currentDataConverter);
    SystemNexusDataConverter.withDataConverter(
        outer,
        () -> {
          assertSame(outer, SystemNexusDataConverter.currentDataConverter());
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  SystemNexusDataConverter.withDataConverter(
                      inner,
                      () -> {
                        assertSame(inner, SystemNexusDataConverter.currentDataConverter());
                        throw new IllegalArgumentException("test");
                      }));
          assertSame(outer, SystemNexusDataConverter.currentDataConverter());
          return null;
        });
    assertThrows(IllegalStateException.class, SystemNexusDataConverter::currentDataConverter);
  }

  @Test
  public void transferConversionRequiresActiveUserConverter() {
    SignalWithStartWorkflowRequest.Converter converter =
        new SignalWithStartWorkflowRequest.Converter();
    IllegalStateException encodeFailure =
        assertThrows(
            IllegalStateException.class, () -> converter.toTransferType(request("target")));
    assertEquals("System Nexus user converter context is not active", encodeFailure.getMessage());
    assertThrows(
        IllegalStateException.class,
        () ->
            converter.fromTransferType(
                SignalWithStartWorkflowExecutionRequest.getDefaultInstance(),
                SignalWithStartWorkflowRequest.class));
  }

  @Test
  public void operationsEncodeUsingIndependentDestinationConverters() {
    SignalWithStartWorkflowRequest first = request("first");
    SignalWithStartWorkflowRequest second = request("second");
    DataConverter base =
        new CodecDataConverter(
            DefaultDataConverter.STANDARD_INSTANCE,
            Collections.singletonList(new ContextCodec(null)));
    SystemNexusDataConverter firstConverter =
        new SystemNexusDataConverter(
            base.withContext(
                SystemNexusOperations.serializationContext(SERVICE, OPERATION, first)));
    SystemNexusDataConverter secondConverter =
        new SystemNexusDataConverter(
            base.withContext(
                SystemNexusOperations.serializationContext(SERVICE, OPERATION, second)));
    Payload firstPayload = firstConverter.toPayload(first).get();
    Payload secondPayload = secondConverter.toPayload(second).get();
    SignalWithStartWorkflowExecutionRequest firstWire =
        firstConverter.fromPayload(
            firstPayload,
            SignalWithStartWorkflowExecutionRequest.class,
            SignalWithStartWorkflowExecutionRequest.class);
    SignalWithStartWorkflowExecutionRequest secondWire =
        secondConverter.fromPayload(
            secondPayload,
            SignalWithStartWorkflowExecutionRequest.class,
            SignalWithStartWorkflowExecutionRequest.class);
    assertEquals("first", firstWire.getWorkflowId());
    assertEquals("second", secondWire.getWorkflowId());
    assertEquals(
        "first",
        firstWire.getInput().getPayloads(0).getMetadataOrThrow("test-context").toStringUtf8());
    assertEquals(
        "second",
        secondWire.getInput().getPayloads(0).getMetadataOrThrow("test-context").toStringUtf8());
    assertThrows(IllegalStateException.class, SystemNexusDataConverter::currentDataConverter);
  }

  @Test
  public void failuresAndEncodedAttributesUseTheDestinationConverter() {
    DataConverter user =
        new CodecDataConverter(
                DefaultDataConverter.STANDARD_INSTANCE,
                Collections.singletonList(new ContextCodec(null)),
                true)
            .withContext(new WorkflowSerializationContext("destination", "target"));
    SystemNexusDataConverter converter = new SystemNexusDataConverter(user);
    io.temporal.api.failure.v1.Failure failure =
        converter.exceptionToFailure(
            io.temporal.failure.ApplicationFailure.newFailure("message", "type", "details"));
    io.temporal.failure.ApplicationFailure decoded =
        (io.temporal.failure.ApplicationFailure) converter.failureToException(failure);
    assertEquals("message", decoded.getOriginalMessage());
    assertEquals("details", decoded.getDetails().get(0, String.class));
  }

  private static final class ContextCodec implements PayloadCodec {
    private final String id;

    private ContextCodec(String id) {
      this.id = id;
    }

    @Nonnull
    @Override
    public PayloadCodec withContext(@Nonnull SerializationContext context) {
      assertTrue(context instanceof WorkflowSerializationContext);
      return new ContextCodec(((WorkflowSerializationContext) context).getWorkflowId());
    }

    @Nonnull
    @Override
    public List<Payload> encode(@Nonnull List<Payload> values) {
      assertNotNull(id);
      return values.stream()
          .map(
              value -> {
                assertFalse(SystemNexusPayloads.isSystemPayload(value));
                assertFalse(
                    "Payload was encoded twice",
                    value.getMetadataMap().containsKey("test-context"));
                return value.toBuilder()
                    .putMetadata("test-context", ByteString.copyFromUtf8(id))
                    .build();
              })
          .collect(Collectors.toList());
    }

    @Nonnull
    @Override
    public List<Payload> decode(@Nonnull List<Payload> values) {
      return values.stream()
          .map(
              value -> {
                assertEquals(id, value.getMetadataOrThrow("test-context").toStringUtf8());
                return value.toBuilder().removeMetadata("test-context").build();
              })
          .collect(Collectors.toList());
    }
  }
}
