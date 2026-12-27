package io.temporal.nexus;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.google.common.reflect.TypeToken;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.common.v1.WorkflowType;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.failure.ApplicationFailure;
import io.temporal.internal.nexus.system.SystemNexusDataConverter;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.payload.visitor.SystemNexusPayloads;
import io.temporal.payload.codec.PayloadCodec;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.annotation.Nonnull;
import org.junit.Test;

public class NotificationModelsTest {
  private static final ByteString WRAPPED = ByteString.copyFromUtf8("test/wrapped");
  private static final DataConverter USER_CONVERTER =
      new CodecDataConverter(
          DefaultDataConverter.STANDARD_INSTANCE, Collections.singletonList(new WrappingCodec()));
  private static final DataConverter SYSTEM_CONVERTER =
      new SystemNexusDataConverter(USER_CONVERTER);
  private static final Type REQUEST_TYPE =
      new TypeToken<OnCompleteRequest<TestOutput, TestSourceContext>>() {}.getType();

  @Test
  public void successAndSourceContextUseTheUserConverter() {
    OnCompleteRequest<TestOutput, TestSourceContext> request =
        OnCompleteRequest.<TestOutput, TestSourceContext>newBuilder()
            .setResult(OnCompleteRequestResult.success(new TestOutput(42)))
            .setSourceContext(new TestSourceContext("source"))
            .build();

    Payload payload = encodeRequest(request);
    io.temporal.api.notificationservice.v1.OnCompleteRequest wire = wireRequest(payload);
    assertEquals(WRAPPED, wire.getSuccess().getMetadataOrThrow("encoding"));
    assertEquals(WRAPPED, wire.getSourceContext().getMetadataOrThrow("encoding"));

    OnCompleteRequest<TestOutput, TestSourceContext> decoded = decode(payload, REQUEST_TYPE);
    assertEquals(OnCompleteRequestResult.Tag.SUCCESS, decoded.getResult().getTag());
    assertEquals(42, ((TestOutput) decoded.getResult().getValue()).count);
    assertEquals("source", decoded.getSourceContext().caller);
  }

  @Test
  public void failureUsesTheUserFailureConverter() {
    OnCompleteRequest<TestOutput, TestSourceContext> request =
        OnCompleteRequest.<TestOutput, TestSourceContext>newBuilder()
            .setResult(
                OnCompleteRequestResult.failure(
                    ApplicationFailure.newFailure("operation failed", "CompletionFailure")))
            .setSourceContext(new TestSourceContext("source"))
            .build();

    Payload payload = encodeRequest(request);
    assertEquals("operation failed", wireRequest(payload).getFailure().getMessage());

    OnCompleteRequest<TestOutput, TestSourceContext> decoded = decode(payload, REQUEST_TYPE);
    assertEquals(OnCompleteRequestResult.Tag.FAILURE, decoded.getResult().getTag());
    assertTrue(decoded.getResult().getValue() instanceof ApplicationFailure);
    assertEquals(
        "CompletionFailure", ((ApplicationFailure) decoded.getResult().getValue()).getType());
    assertEquals("source", decoded.getSourceContext().caller);
  }

  @Test
  public void sourceContextIsOptional() {
    OnCompleteRequest<TestOutput, TestSourceContext> request =
        OnCompleteRequest.<TestOutput, TestSourceContext>newBuilder()
            .setResult(OnCompleteRequestResult.success(new TestOutput(42)))
            .build();

    Payload payload = encodeRequest(request);
    assertFalse(wireRequest(payload).hasSourceContext());

    OnCompleteRequest<TestOutput, TestSourceContext> decoded = decode(payload, REQUEST_TYPE);
    assertEquals(42, ((TestOutput) decoded.getResult().getValue()).count);
    assertNull(decoded.getSourceContext());
  }

  @Test
  public void byteArraySourceContextDecodes() {
    OnCompleteRequest<TestOutput, byte[]> decoded =
        decodeSourceContext(
            "source".getBytes(UTF_8),
            new TypeToken<OnCompleteRequest<TestOutput, byte[]>>() {}.getType(),
            "binary/plain");
    assertArrayEquals("source".getBytes(UTF_8), decoded.getSourceContext());
  }

  @Test
  public void protoSourceContextDecodes() {
    WorkflowType sourceContext = WorkflowType.newBuilder().setName("source").build();
    OnCompleteRequest<TestOutput, WorkflowType> decoded =
        decodeSourceContext(
            sourceContext,
            new TypeToken<OnCompleteRequest<TestOutput, WorkflowType>>() {}.getType(),
            "json/protobuf");
    assertEquals(sourceContext, decoded.getSourceContext());
  }

  @Test
  public void requestWithoutAResultIsRejected() {
    Payload payload =
        SystemNexusPayloads.pack(
            io.temporal.api.notificationservice.v1.OnCompleteRequest.getDefaultInstance());

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> decode(payload, REQUEST_TYPE));
    assertEquals("missing required field OnCompleteRequest.result", e.getMessage());
  }

  @Test
  public void acknowledgementRoundTrips() throws InvalidProtocolBufferException {
    Payload payload =
        encode(
            OnCompleteResponse.newBuilder().build(),
            "temporal.api.notificationservice.v1.OnCompleteResponse");
    io.temporal.api.notificationservice.v1.OnCompleteResponse.parseFrom(payload.getData());

    assertNotNull(
        SYSTEM_CONVERTER.fromPayload(payload, OnCompleteResponse.class, OnCompleteResponse.class));
  }

  private static <T, U> OnCompleteRequest<T, U> decodeSourceContext(
      Object sourceContext, Type type, String encoding) {
    Payload context = USER_CONVERTER.toPayload(sourceContext).get();
    assertEquals(encoding, innerEncoding(context));
    Payload payload =
        SystemNexusPayloads.pack(
            io.temporal.api.notificationservice.v1.OnCompleteRequest.newBuilder()
                .setSuccess(USER_CONVERTER.toPayload(new TestOutput(42)).get())
                .setSourceContext(context)
                .build());

    OnCompleteRequest<T, U> decoded = decode(payload, type);
    assertNotNull(decoded.getSourceContext());
    Payload encoded = encodeRequest(decoded);
    assertEquals(encoding, innerEncoding(wireRequest(encoded).getSourceContext()));
    return decoded;
  }

  private static Payload encodeRequest(OnCompleteRequest<?, ?> request) {
    return encode(request, "temporal.api.notificationservice.v1.OnCompleteRequest");
  }

  /** Encodes {@code value} as a system Nexus envelope and checks it as a worker does. */
  private static Payload encode(Object value, String messageType) {
    Payload payload = SYSTEM_CONVERTER.toPayload(value).get();
    assertTrue(SystemNexusPayloads.isSystemPayload(payload));
    assertEquals("binary/protobuf", payload.getMetadataOrThrow("encoding").toStringUtf8());
    assertEquals(messageType, payload.getMetadataOrThrow("messageType").toStringUtf8());
    // A worker visits each inbound payload. The visit fails for an envelope of an unknown type.
    ExternalStorageRunner.throwIfContainsReference(
        Payloads.newBuilder().addPayloads(payload).build());
    return payload;
  }

  @SuppressWarnings("unchecked")
  private static <T> T decode(Payload payload, Type type) {
    Class<T> rawType = (Class<T>) TypeToken.of(type).getRawType();
    return SYSTEM_CONVERTER.fromPayload(payload, rawType, type);
  }

  private static io.temporal.api.notificationservice.v1.OnCompleteRequest wireRequest(
      Payload payload) {
    try {
      return io.temporal.api.notificationservice.v1.OnCompleteRequest.parseFrom(payload.getData());
    } catch (InvalidProtocolBufferException e) {
      throw new AssertionError(e);
    }
  }

  /** Returns the encoding of the payload that {@link WrappingCodec} wraps. */
  private static String innerEncoding(Payload payload) {
    assertEquals(WRAPPED, payload.getMetadataOrThrow("encoding"));
    try {
      return Payload.parseFrom(payload.getData()).getMetadataOrThrow("encoding").toStringUtf8();
    } catch (InvalidProtocolBufferException e) {
      throw new AssertionError(e);
    }
  }

  /**
   * A test output of the source operation.
   *
   * <p>The data converter uses Jackson to decode the test classes. Jackson calls the no-argument
   * constructor and then sets the private fields. A test class must be static, because Jackson
   * cannot make an instance of an inner class without an instance of the outer class.
   */
  private static final class TestOutput {
    private int count;

    // Jackson calls this constructor.
    TestOutput() {}

    TestOutput(int count) {
      this.count = count;
    }
  }

  /** A test source context that the caller gave to the source invocation. */
  private static final class TestSourceContext {
    private String caller;

    // Jackson calls this constructor.
    TestSourceContext() {}

    TestSourceContext(String caller) {
      this.caller = caller;
    }
  }

  /** Wraps each payload, so that a test can see which payloads went through the codec. */
  private static final class WrappingCodec implements PayloadCodec {
    @Nonnull
    @Override
    public List<Payload> encode(@Nonnull List<Payload> payloads) {
      List<Payload> result = new ArrayList<>(payloads.size());
      for (Payload payload : payloads) {
        assertFalse(SystemNexusPayloads.isSystemPayload(payload));
        result.add(
            Payload.newBuilder()
                .putMetadata("encoding", WRAPPED)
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
        assertFalse(SystemNexusPayloads.isSystemPayload(payload));
        if (!WRAPPED.equals(payload.getMetadataOrDefault("encoding", null))) {
          result.add(payload);
          continue;
        }
        try {
          result.add(Payload.parseFrom(payload.getData()));
        } catch (InvalidProtocolBufferException e) {
          throw new IllegalStateException(e);
        }
      }
      return result;
    }
  }
}
