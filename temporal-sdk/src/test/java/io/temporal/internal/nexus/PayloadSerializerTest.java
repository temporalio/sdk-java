package io.temporal.internal.nexus;

import com.google.common.reflect.TypeToken;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import io.nexusrpc.handler.HandlerException;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.workflowservice.v1.SignalWithStartWorkflowExecutionRequest;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DataConverterException;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.common.converter.EncodedValuesTest;
import io.temporal.common.converter.PayloadValidationException;
import io.temporal.failure.ApplicationFailure;
import io.temporal.internal.nexus.system.SystemNexusDataConverter;
import io.temporal.internal.payload.visitor.SystemNexusPayloads;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.codec.PayloadCodecException;
import io.temporal.workflow.SignalWithStartWorkflowRequest;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.junit.Assert;
import org.junit.Test;

public class PayloadSerializerTest {
  private static final String SYSTEM_MARKER = "__temporal_system_payload";
  static DataConverter dataConverter = DefaultDataConverter.STANDARD_INSTANCE;
  PayloadSerializer payloadSerializer = new PayloadSerializer(dataConverter);

  @Test
  public void testPayload() {
    String original = "test";
    PayloadSerializer.Content content = payloadSerializer.serialize(original);
    Assert.assertEquals(original, payloadSerializer.deserialize(content, String.class));
  }

  @Test
  public void testNull() {
    PayloadSerializer.Content content = payloadSerializer.serialize(null);
    Assert.assertNull(payloadSerializer.deserialize(content, String.class));
  }

  @Test
  public void testInteger() {
    PayloadSerializer.Content content = payloadSerializer.serialize(1);
    Assert.assertEquals(1, payloadSerializer.deserialize(content, Integer.class));
  }

  @Test
  public void testArray() {
    String[] cars = {"test", "nexus", "serialization"};
    PayloadSerializer.Content content = payloadSerializer.serialize(cars);
    Assert.assertArrayEquals(
        cars, (String[]) payloadSerializer.deserialize(content, String[].class));
  }

  @Test
  public void testHashMap() {
    Map<String, EncodedValuesTest.Pair> map =
        Collections.singletonMap("key", new EncodedValuesTest.Pair(1, "hello"));
    PayloadSerializer.Content content = payloadSerializer.serialize(map);
    Map<String, EncodedValuesTest.Pair> newMap =
        (Map<String, EncodedValuesTest.Pair>)
            payloadSerializer.deserialize(
                content, (new TypeToken<Map<String, EncodedValuesTest.Pair>>() {}).getType());
    Assert.assertTrue(newMap.get("key") instanceof EncodedValuesTest.Pair);
  }

  @Test
  public void testProto() {
    WorkflowExecution exec =
        WorkflowExecution.newBuilder().setWorkflowId("id").setRunId("runId").build();
    PayloadSerializer.Content content = payloadSerializer.serialize(exec);
    Assert.assertEquals(exec, payloadSerializer.deserialize(content, WorkflowExecution.class));
  }

  @Test
  public void testDeserializeMalformedPayloadIsNonRetryableBadRequest() {
    // Truncated varint, so these bytes are not a Payload and never will be.
    PayloadSerializer.Content content =
        PayloadSerializer.Content.newBuilder()
            .setData(new byte[] {(byte) 0xff, (byte) 0xff, (byte) 0xff})
            .build();

    HandlerException e =
        Assert.assertThrows(
            HandlerException.class, () -> payloadSerializer.deserialize(content, String.class));
    Assert.assertEquals(HandlerException.ErrorType.BAD_REQUEST, e.getErrorType());
    Assert.assertFalse(e.isRetryable());
    Assert.assertTrue(e.getCause() instanceof InvalidProtocolBufferException);
  }

  @Test
  public void testDeserializeWrongTypeIsNonRetryableBadRequest() {
    PayloadSerializer.Content content = payloadSerializer.serialize("not an integer");

    HandlerException e =
        Assert.assertThrows(
            HandlerException.class, () -> payloadSerializer.deserialize(content, Integer.class));
    Assert.assertEquals(HandlerException.ErrorType.BAD_REQUEST, e.getErrorType());
    Assert.assertFalse(e.isRetryable());
    Assert.assertTrue(e.getCause() instanceof DataConverterException);
  }

  @Test
  public void testDeserializeHandlerExceptionIsPropagatedAsIs() {
    HandlerException original =
        new HandlerException(HandlerException.ErrorType.NOT_FOUND, new RuntimeException("nope"));
    PayloadSerializer serializer = failingSerializer(null, original);
    PayloadSerializer.Content content = payloadSerializer.serialize("test");

    Assert.assertSame(
        original,
        Assert.assertThrows(
            HandlerException.class, () -> serializer.deserialize(content, String.class)));
  }

  @Test
  public void testDeserializeApplicationFailureIsPropagatedAsIs() {
    ApplicationFailure original = ApplicationFailure.newNonRetryableFailure("bad", "TestFailure");
    PayloadSerializer serializer = failingSerializer(null, original);
    PayloadSerializer.Content content = payloadSerializer.serialize("test");

    Assert.assertSame(
        original,
        Assert.assertThrows(
            ApplicationFailure.class, () -> serializer.deserialize(content, String.class)));
  }

  @Test
  public void testDeserializeNonRetryablePayloadValidationErrorIsNonRetryableBadRequest() {
    // The converter understood the input and rejected it, which makes this the caller's fault.
    ApplicationFailure original =
        PayloadValidationException.newPayloadValidationException(
            Collections.singletonList(Collections.singletonMap("name", "must not be empty")));
    PayloadSerializer serializer = failingSerializer(null, original);
    PayloadSerializer.Content content = payloadSerializer.serialize("test");

    HandlerException e =
        Assert.assertThrows(
            HandlerException.class, () -> serializer.deserialize(content, String.class));
    Assert.assertEquals(HandlerException.ErrorType.BAD_REQUEST, e.getErrorType());
    Assert.assertFalse(e.isRetryable());
    Assert.assertEquals("invalid operation input", e.getMessage());
    // The converter's own message is not in the wrapper, so it has to survive on the cause.
    Assert.assertTrue(
        "expected an ApplicationFailure cause, got " + e.getCause(),
        e.getCause() instanceof ApplicationFailure);
    ApplicationFailure causeFailure = (ApplicationFailure) e.getCause();
    Assert.assertSame(original, causeFailure);
    Assert.assertEquals(PayloadSerializer.PAYLOAD_VALIDATION_ERROR_TYPE, causeFailure.getType());
    Assert.assertTrue(causeFailure.isNonRetryable());
    Assert.assertEquals("Payload validation failed", causeFailure.getOriginalMessage());
    Assert.assertEquals(1, causeFailure.getDetails().getSize());
  }

  @Test
  public void testDeserializeNonRetryableOtherApplicationFailureTypeIsPropagatedAsIs() {
    // Only the PayloadValidationError type opts into BAD_REQUEST, everything else keeps the
    // non-retryable INTERNAL handling NexusTaskHandlerImpl applies.
    ApplicationFailure original =
        ApplicationFailure.newNonRetryableFailure("invalid input", "SomeOtherValidationError");
    PayloadSerializer serializer = failingSerializer(null, original);
    PayloadSerializer.Content content = payloadSerializer.serialize("test");

    Assert.assertSame(
        original,
        Assert.assertThrows(
            ApplicationFailure.class, () -> serializer.deserialize(content, String.class)));
  }

  @Test
  public void testDeserializeRetryablePayloadValidationErrorIsPropagatedAsIs() {
    // A retryable failure may succeed on a retry, so the type alone must not make it a
    // non-retryable BAD_REQUEST.
    ApplicationFailure original =
        ApplicationFailure.newFailure(
            "invalid input", PayloadSerializer.PAYLOAD_VALIDATION_ERROR_TYPE);
    PayloadSerializer serializer = failingSerializer(null, original);
    PayloadSerializer.Content content = payloadSerializer.serialize("test");

    Assert.assertSame(
        original,
        Assert.assertThrows(
            ApplicationFailure.class, () -> serializer.deserialize(content, String.class)));
  }

  @Test
  public void testDeserializeTransientFailureIsNotTranslated() {
    // A payload codec outage is not the caller's fault and may succeed on a retry, so it must not
    // be flattened into a non-retryable BAD_REQUEST.
    PayloadCodecException original = new PayloadCodecException("codec server unavailable");
    PayloadSerializer serializer = failingSerializer(null, original);
    PayloadSerializer.Content content = payloadSerializer.serialize("test");

    Assert.assertSame(
        original,
        Assert.assertThrows(
            PayloadCodecException.class, () -> serializer.deserialize(content, String.class)));
  }

  @Test
  public void testDeserializeUnsupportedTypeIsNonRetryableInternal() {
    PayloadSerializer.Content content = payloadSerializer.serialize("test");
    Type unsupported =
        new GenericArrayType() {
          @Override
          public Type getGenericComponentType() {
            return String.class;
          }
        };

    HandlerException e =
        Assert.assertThrows(
            HandlerException.class, () -> payloadSerializer.deserialize(content, unsupported));
    // A handler definition problem, so not reported as the caller's fault, but still permanent.
    Assert.assertEquals(HandlerException.ErrorType.INTERNAL, e.getErrorType());
    Assert.assertFalse(e.isRetryable());
  }

  @Test
  public void testSerializeFailureIsPropagatedAsIs() {
    // Result serialization failures are not translated, so they keep the default retryable
    // INTERNAL handling applied by NexusTaskHandlerImpl.
    RuntimeException original = new RuntimeException("cannot serialize");
    PayloadSerializer serializer = failingSerializer(original, null);

    Assert.assertSame(
        original, Assert.assertThrows(RuntimeException.class, () -> serializer.serialize("test")));
  }

  @Test
  public void testSerializeApplicationFailureIsPropagatedAsIs() {
    // Result serialization is not translated either, which means a converter can still pick the
    // outcome: NexusTaskHandlerImpl turns this into a non-retryable INTERNAL handler error.
    ApplicationFailure original = ApplicationFailure.newNonRetryableFailure("bad", "TestFailure");
    PayloadSerializer serializer = failingSerializer(original, null);

    Assert.assertSame(
        original,
        Assert.assertThrows(ApplicationFailure.class, () -> serializer.serialize("test")));
  }

  @Test
  public void testSystemPayloadConverterFailuresAreReportedAsForOtherPayloads() {
    List<RuntimeException> failures =
        Arrays.asList(
            new HandlerException(
                HandlerException.ErrorType.NOT_FOUND, new RuntimeException("nope")),
            ApplicationFailure.newNonRetryableFailure("bad", "TestFailure"),
            PayloadValidationException.newPayloadValidationException(
                Collections.singletonList(Collections.singletonMap("name", "must not be empty"))),
            ApplicationFailure.newFailure(
                "invalid input", PayloadSerializer.PAYLOAD_VALIDATION_ERROR_TYPE),
            new PayloadCodecException("codec server unavailable"),
            new DataConverterException("cannot convert"));
    PayloadSerializer.Content content = payloadSerializer.serialize("test");
    PayloadSerializer.Content systemContent =
        systemContent(dataConverter, signalWithStart(Collections.singletonList("test")));

    for (RuntimeException failure : failures) {
      PayloadSerializer serializer = failingSerializer(null, failure);
      RuntimeException expected =
          Assert.assertThrows(
              RuntimeException.class, () -> serializer.deserialize(content, String.class));
      RuntimeException actual =
          Assert.assertThrows(
              RuntimeException.class,
              () -> serializer.deserialize(systemContent, SignalWithStartWorkflowRequest.class));

      String name = failure.toString();
      if (expected == failure) {
        Assert.assertSame(name, failure, actual);
        continue;
      }
      Assert.assertTrue(name, expected instanceof HandlerException);
      Assert.assertTrue(name, actual instanceof HandlerException);
      HandlerException expectedHandler = (HandlerException) expected;
      HandlerException actualHandler = (HandlerException) actual;
      Assert.assertEquals(name, expectedHandler.getErrorType(), actualHandler.getErrorType());
      Assert.assertEquals(
          name, expectedHandler.getRetryBehavior(), actualHandler.getRetryBehavior());
      Assert.assertEquals(name, expectedHandler.getMessage(), actualHandler.getMessage());
      Assert.assertSame(name, failure, actualHandler.getCause());
    }
  }

  @Test
  public void testPayloadWithoutTheExactSystemMarkerUsesTheUserConverter() {
    for (String marker : Arrays.asList("", "false", "TRUE")) {
      Payload payload =
          dataConverter.toPayload("input").get().toBuilder()
              .putMetadata(SYSTEM_MARKER, ByteString.copyFromUtf8(marker))
              .build();
      PayloadSerializer.Content content =
          PayloadSerializer.Content.newBuilder().setData(payload.toByteArray()).build();

      Assert.assertEquals(marker, "input", payloadSerializer.deserialize(content, String.class));
    }
  }

  @Test
  public void testSystemPayloadDecodesEachEmbeddedPayloadWithTheUserConverter() {
    SignalWithStartWorkflowRequest request =
        SignalWithStartWorkflowRequest.newBuilder()
            .setWorkflow("workflow")
            .setWorkflowId("workflow-id")
            .setNamespace("namespace")
            .setTaskQueue("task-queue")
            .setSignal("signal")
            .setArgs(Arrays.asList("first", "second"))
            .setSignalArgs(Collections.singletonList("signal-input"))
            .build();
    AtomicInteger decodes = new AtomicInteger();
    PayloadSerializer serializer =
        new PayloadSerializer(
            new DelegatingConverter() {
              @Override
              public <T> T fromPayload(Payload payload, Class<T> valueClass, Type valueType) {
                Assert.assertFalse(SystemNexusPayloads.isSystemPayload(payload));
                Assert.assertEquals(Object.class, valueClass);
                decodes.incrementAndGet();
                return valueClass.cast(
                    "converted-" + dataConverter.fromPayload(payload, String.class, String.class));
              }
            });

    SignalWithStartWorkflowRequest result =
        (SignalWithStartWorkflowRequest)
            serializer.deserialize(
                systemContent(dataConverter, request), SignalWithStartWorkflowRequest.class);

    Assert.assertEquals(3, decodes.get());
    Assert.assertEquals(Arrays.asList("converted-first", "converted-second"), result.getArgs());
    Assert.assertEquals(
        Collections.singletonList("converted-signal-input"), result.getSignalArgs());
    Assert.assertEquals("workflow", result.getWorkflow());
    Assert.assertEquals("workflow-id", result.getWorkflowId());
    Assert.assertEquals("namespace", result.getNamespace());
    Assert.assertEquals("task-queue", result.getTaskQueue());
    Assert.assertEquals("signal", result.getSignal());
  }

  @Test
  public void testSystemPayloadCodecGetsOneEmbeddedPayloadPerCall() {
    Payload replacement = dataConverter.toPayload("decoded-input").get();
    AtomicInteger decodes = new AtomicInteger();
    PayloadCodec codec =
        new PayloadCodec() {
          @Nonnull
          @Override
          public List<Payload> encode(@Nonnull List<Payload> payloads) {
            return payloads;
          }

          @Nonnull
          @Override
          public List<Payload> decode(@Nonnull List<Payload> payloads) {
            Assert.assertEquals(1, payloads.size());
            Assert.assertFalse(SystemNexusPayloads.isSystemPayload(payloads.get(0)));
            decodes.incrementAndGet();
            return Collections.singletonList(replacement);
          }
        };
    PayloadSerializer serializer =
        new PayloadSerializer(
            new CodecDataConverter(dataConverter, Collections.singletonList(codec)));

    SignalWithStartWorkflowRequest result =
        (SignalWithStartWorkflowRequest)
            serializer.deserialize(
                systemContent(dataConverter, signalWithStart(Collections.singletonList("input"))),
                SignalWithStartWorkflowRequest.class);

    Assert.assertEquals(Collections.singletonList("decoded-input"), result.getArgs());
    Assert.assertEquals(1, decodes.get());
  }

  @Test
  public void testSystemPayloadRoundTripsThroughAUserCodec() {
    DataConverter converter =
        new CodecDataConverter(
            dataConverter, Collections.singletonList(new EnvelopeRejectingCodec()));
    PayloadSerializer serializer = new PayloadSerializer(converter);

    SignalWithStartWorkflowRequest result =
        (SignalWithStartWorkflowRequest)
            serializer.deserialize(
                systemContent(converter, signalWithStart(Collections.singletonList("input"))),
                SignalWithStartWorkflowRequest.class);

    Assert.assertEquals(Collections.singletonList("input"), result.getArgs());
  }

  /**
   * The worker checks the envelope before the serializer runs. If the serializer gets an invalid
   * envelope, it must not give the envelope to the user codec and it must report a bad request.
   */
  @Test
  public void testInvalidSystemPayloadIsABadRequest() {
    String knownType = SignalWithStartWorkflowExecutionRequest.getDescriptor().getFullName();
    List<Payload> envelopes =
        Arrays.asList(
            invalidEnvelope("json/plain", knownType, ByteString.EMPTY),
            invalidEnvelope(
                "binary/protobuf", knownType, ByteString.copyFrom(new byte[] {(byte) 0xff})));
    PayloadSerializer serializer =
        new PayloadSerializer(
            new CodecDataConverter(
                dataConverter,
                Collections.singletonList(
                    new PayloadCodec() {
                      @Nonnull
                      @Override
                      public List<Payload> encode(@Nonnull List<Payload> payloads) {
                        throw new AssertionError("an invalid envelope must not reach the codec");
                      }

                      @Nonnull
                      @Override
                      public List<Payload> decode(@Nonnull List<Payload> payloads) {
                        throw new AssertionError("an invalid envelope must not reach the codec");
                      }
                    })));

    for (Payload envelope : envelopes) {
      PayloadSerializer.Content content =
          PayloadSerializer.Content.newBuilder().setData(envelope.toByteArray()).build();
      HandlerException e =
          Assert.assertThrows(
              HandlerException.class,
              () -> serializer.deserialize(content, SignalWithStartWorkflowRequest.class));
      Assert.assertEquals(HandlerException.ErrorType.BAD_REQUEST, e.getErrorType());
      Assert.assertFalse(e.isRetryable());
    }
  }

  private static SignalWithStartWorkflowRequest signalWithStart(List<Object> args) {
    return SignalWithStartWorkflowRequest.newBuilder().setArgs(args).build();
  }

  /** The content of a system Nexus envelope with payloads that {@code converter} encodes. */
  private static PayloadSerializer.Content systemContent(
      DataConverter converter, SignalWithStartWorkflowRequest request) {
    Payload envelope = new SystemNexusDataConverter(converter).toPayload(request).get();
    Assert.assertTrue(SystemNexusPayloads.isSystemPayload(envelope));
    return PayloadSerializer.Content.newBuilder().setData(envelope.toByteArray()).build();
  }

  private static Payload invalidEnvelope(String encoding, String messageType, ByteString data) {
    return Payload.newBuilder()
        .putMetadata(SYSTEM_MARKER, ByteString.copyFromUtf8("true"))
        .putMetadata("encoding", ByteString.copyFromUtf8(encoding))
        .putMetadata("messageType", ByteString.copyFromUtf8(messageType))
        .setData(data)
        .build();
  }

  /** A codec that wraps each payload. It fails if it gets a system Nexus envelope. */
  private static final class EnvelopeRejectingCodec implements PayloadCodec {
    private static final ByteString ENCODING = ByteString.copyFromUtf8("test/wrapped");

    @Nonnull
    @Override
    public List<Payload> encode(@Nonnull List<Payload> payloads) {
      List<Payload> result = new ArrayList<>(payloads.size());
      for (Payload payload : payloads) {
        Assert.assertFalse(SystemNexusPayloads.isSystemPayload(payload));
        result.add(
            Payload.newBuilder()
                .putMetadata("encoding", ENCODING)
                .setData(payload.toByteString())
                .build());
      }
      return result;
    }

    @Nonnull
    @Override
    public List<Payload> decode(@Nonnull List<Payload> payloads) {
      List<Payload> result = new ArrayList<>(payloads.size());
      for (Payload payload : payloads) {
        Assert.assertFalse(SystemNexusPayloads.isSystemPayload(payload));
        Assert.assertEquals(ENCODING, payload.getMetadataOrThrow("encoding"));
        try {
          result.add(Payload.parseFrom(payload.getData()));
        } catch (InvalidProtocolBufferException e) {
          throw new IllegalStateException(e);
        }
      }
      return result;
    }
  }

  /** A converter that delegates every call to the standard converter. */
  private abstract static class DelegatingConverter implements DataConverter {
    @Override
    public <T> Optional<Payload> toPayload(T value) {
      return dataConverter.toPayload(value);
    }

    @Override
    public Optional<Payloads> toPayloads(Object... values) {
      return dataConverter.toPayloads(values);
    }

    @Override
    public <T> T fromPayloads(
        int index, Optional<Payloads> content, Class<T> valueType, Type valueGenericType) {
      return dataConverter.fromPayloads(index, content, valueType, valueGenericType);
    }
  }

  /** A serializer whose underlying data converter fails in the requested direction. */
  private static PayloadSerializer failingSerializer(
      @Nullable RuntimeException onSerialize, @Nullable RuntimeException onDeserialize) {
    return new PayloadSerializer(
        new DataConverter() {
          @Override
          public <T> Optional<Payload> toPayload(T value) {
            if (onSerialize != null) {
              throw onSerialize;
            }
            return dataConverter.toPayload(value);
          }

          @Override
          public <T> T fromPayload(Payload payload, Class<T> valueClass, Type valueType) {
            if (onDeserialize != null) {
              throw onDeserialize;
            }
            return dataConverter.fromPayload(payload, valueClass, valueType);
          }

          @Override
          public Optional<Payloads> toPayloads(Object... values) {
            return dataConverter.toPayloads(values);
          }

          @Override
          public <T> T fromPayloads(
              int index, Optional<Payloads> content, Class<T> valueType, Type valueGenericType) {
            return dataConverter.fromPayloads(index, content, valueType, valueGenericType);
          }
        });
  }
}
