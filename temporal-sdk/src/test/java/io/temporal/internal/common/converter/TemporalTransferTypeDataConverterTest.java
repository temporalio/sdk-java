package io.temporal.internal.common.converter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.reflect.TypeToken;
import com.google.protobuf.StringValue;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.failure.v1.Failure;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DataConverterException;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.common.converter.FailureConverter;
import io.temporal.common.converter.PayloadConverter;
import io.temporal.common.converter.RawValue;
import io.temporal.common.converter.TransferTypeConverter;
import io.temporal.common.converter.TransferTypeConvertible;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.DefaultFailureConverter;
import io.temporal.payload.context.SerializationContext;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockito.ArgumentCaptor;

@RunWith(Parameterized.class)
public class TemporalTransferTypeDataConverterTest {
  @Parameterized.Parameters(name = "wrapped={0}")
  public static List<Object[]> converterModes() {
    return Arrays.asList(new Object[] {false}, new Object[] {true});
  }

  private final boolean wrapped;
  private DataConverter converter;

  public TemporalTransferTypeDataConverterTest(boolean wrapped) {
    this.wrapped = wrapped;
  }

  @Before
  public void setUp() {
    DataConverter standard = DefaultDataConverter.newDefaultInstance();
    converter =
        wrapped
            ? TemporalTransferTypeDataConverter.wrap(
                new CodecDataConverter(standard, Collections.emptyList()))
            : standard;
    assertEquals(wrapped, converter instanceof TemporalTransferTypeDataConverter);
  }

  @Test
  public void protobufTransferTypeRoundTripsWithoutTransferMetadata() {
    Payload payload = converter.toPayload(new Model("value")).get();

    assertEquals("json/protobuf", payload.getMetadataOrThrow("encoding").toStringUtf8());
    assertFalse(payload.getMetadataMap().containsKey("temporal-transfer-type"));
    assertEquals(new Model("value"), converter.fromPayload(payload, Model.class, Model.class));
  }

  @Test
  public void defaultConverterIsTransferAwareForDirectAndContextualUse() {
    DefaultDataConverter standard = DefaultDataConverter.newDefaultInstance();
    assertSame(standard, TemporalTransferTypeDataConverter.wrap(standard));

    Payload payload = standard.toPayload(new Model("direct")).get();
    assertEquals("json/protobuf", payload.getMetadataOrThrow("encoding").toStringUtf8());
    assertEquals(new Model("direct"), standard.fromPayload(payload, Model.class, Model.class));
    Failure failure =
        standard.exceptionToFailure(
            ApplicationFailure.newFailure("message", "type", new Model("direct")));
    assertEquals(payload, failure.getApplicationFailureInfo().getDetails().getPayloads(0));

    DataConverter contextual = standard.withContext(mock(SerializationContext.class));
    assertSame(contextual, TemporalTransferTypeDataConverter.wrap(contextual));
    Optional<Payloads> values = contextual.toPayloads(new Model("context"));
    assertEquals(
        new Model("context"), contextual.fromPayloads(0, values, Model.class, Model.class));
    assertEquals(
        new Model("context"),
        contextual.fromPayloads(values, new Class<?>[] {Model.class}, new Type[] {Model.class})[0]);
  }

  @Test
  public void defaultConverterOverridesRemainEffectiveAfterTransferConversion() {
    DefaultDataConverter standard = DefaultDataConverter.newDefaultInstance();
    PayloadConverter override = mock(PayloadConverter.class);
    Payload payload = Payload.getDefaultInstance();
    when(override.getEncodingType()).thenReturn("json/protobuf");
    when(override.toData(any())).thenReturn(Optional.of(payload));
    standard.withPayloadConverterOverrides(override);

    assertSame(payload, standard.toPayload(new Model("value")).get());
    verify(override).toData(StringValue.of("value"));
  }

  @Test
  public void failureDetailsUseTransferTypesOnBothSides() {
    Failure failure =
        converter.exceptionToFailure(
            ApplicationFailure.newFailure("message", "type", new Model("detail")));

    assertEquals(
        "json/protobuf",
        failure
            .getApplicationFailureInfo()
            .getDetails()
            .getPayloads(0)
            .getMetadataOrThrow("encoding")
            .toStringUtf8());
    ApplicationFailure restored = (ApplicationFailure) converter.failureToException(failure);
    assertEquals(new Model("detail"), restored.getDetails().get(0, Model.class, Model.class));
  }

  @Test
  public void defaultConverterUsesTransferTypesForFailureDetails() {
    DataConverter unwrapped = DefaultDataConverter.newDefaultInstance();
    Failure failure =
        unwrapped.exceptionToFailure(
            ApplicationFailure.newFailure("message", "type", new Model("detail")));

    assertEquals(
        "json/protobuf",
        failure
            .getApplicationFailureInfo()
            .getDetails()
            .getPayloads(0)
            .getMetadataOrThrow("encoding")
            .toStringUtf8());
    ApplicationFailure restored = (ApplicationFailure) unwrapped.failureToException(failure);
    assertEquals(new Model("detail"), restored.getDetails().get(0, Model.class, Model.class));
  }

  @Test
  public void configuredFailureConverterReceivesTransferAwareDetailsConverter() {
    FailureConverter failureConverter =
        new FailureConverter() {
          private final DefaultFailureConverter standard = new DefaultFailureConverter();

          @Override
          public RuntimeException failureToException(
              Failure failure, DataConverter detailsConverter) {
            assertEquals(
                new Model("detail"),
                detailsConverter.fromPayload(
                    failure.getApplicationFailureInfo().getDetails().getPayloads(0),
                    Model.class,
                    Model.class));
            return standard.failureToException(failure, detailsConverter);
          }

          @Override
          public Failure exceptionToFailure(Throwable throwable, DataConverter detailsConverter) {
            assertEquals(
                "json/protobuf",
                detailsConverter
                    .toPayload(new Model("detail"))
                    .get()
                    .getMetadataOrThrow("encoding")
                    .toStringUtf8());
            return standard.exceptionToFailure(throwable, detailsConverter);
          }
        };
    converter =
        TemporalTransferTypeDataConverter.wrap(
            DefaultDataConverter.newDefaultInstance().withFailureConverter(failureConverter));

    Failure failure =
        converter.exceptionToFailure(
            ApplicationFailure.newFailure("message", "type", new Model("detail")));
    ApplicationFailure restored = (ApplicationFailure) converter.failureToException(failure);

    assertEquals(new Model("detail"), restored.getDetails().get(0, Model.class, Model.class));
  }

  @Test
  public void wrapperIsIdempotentAndReusesConverterInstances() {
    assertSame(converter, TemporalTransferTypeDataConverter.wrap(converter));

    converter.toPayload(new ReuseModel("one"));
    converter.toPayload(new ReuseModel("two"));
    assertEquals(1, ReuseModelConverter.instances.get());
  }

  @Test
  public void classValueCachesNullResults() {
    AtomicInteger computations = new AtomicInteger();
    ClassValue<Object> absentValue =
        new ClassValue<Object>() {
          @Override
          protected Object computeValue(Class<?> type) {
            computations.incrementAndGet();
            return null;
          }
        };

    assertNull(absentValue.get(String.class));
    assertNull(absentValue.get(String.class));
    assertEquals(1, computations.get());
  }

  @Test
  public void nullRawAndUnannotatedValuesPassThrough() {
    assertEquals(
        DefaultDataConverter.STANDARD_PAYLOAD_CONVERTERS[0].getEncodingType(),
        converter.toPayload(null).get().getMetadataOrThrow("encoding").toStringUtf8());

    Payload rawPayload = DefaultDataConverter.newDefaultInstance().toPayload("raw").get();
    assertEquals(rawPayload, converter.toPayload(new RawValue(rawPayload)).get());
    assertEquals(
        rawPayload, converter.fromPayload(rawPayload, RawValue.class, RawValue.class).getPayload());
    assertEquals(
        "plain",
        converter.fromPayload(converter.toPayload("plain").get(), String.class, String.class));
  }

  @Test
  public void nullTransferValueIsReconstructed() {
    Payload payload = converter.toPayload(new NullRepresentationModel()).get();

    NullRepresentationModel restored =
        converter.fromPayload(
            payload, NullRepresentationModel.class, NullRepresentationModel.class);

    assertEquals(
        DefaultDataConverter.STANDARD_PAYLOAD_CONVERTERS[0].getEncodingType(),
        payload.getMetadataOrThrow("encoding").toStringUtf8());
    assertTrue(restored.reconstructed);
  }

  @Test
  public void mixedBatchesPreserveOrderAndMissingValues() {
    Optional<Payloads> payloads = converter.toPayloads(new Model("one"), "two", new Model("three"));
    Object[] values =
        converter.fromPayloads(
            payloads,
            new Class<?>[] {Model.class, String.class, Model.class, Model.class},
            new Type[] {Model.class, String.class, Model.class, Model.class});

    assertEquals(new Model("one"), values[0]);
    assertEquals("two", values[1]);
    assertEquals(new Model("three"), values[2]);
    assertNull(values[3]);
    assertNull(converter.fromPayloads(4, payloads, Model.class, Model.class));
  }

  @Test
  public void annotationIsExactAndDerivedClassMayOwnItsConverter() {
    Payload inherited = converter.toPayload(new DerivedWithoutAnnotation("value")).get();
    assertEquals("json/plain", inherited.getMetadataOrThrow("encoding").toStringUtf8());

    Payload own = converter.toPayload(new DerivedWithAnnotation("value")).get();
    assertEquals("json/protobuf", own.getMetadataOrThrow("encoding").toStringUtf8());
    assertEquals(
        new DerivedWithAnnotation("value"),
        converter.fromPayload(own, DerivedWithAnnotation.class, DerivedWithAnnotation.class));
  }

  @Test
  public void inboundLookupDoesNotInheritBaseConverter() {
    DataConverter delegate = mock(DataConverter.class);
    DataConverter transferAware = TemporalTransferTypeDataConverter.wrap(delegate);
    Payload payload = Payload.getDefaultInstance();
    DerivedWithoutAnnotation expected = new DerivedWithoutAnnotation("value");
    when(delegate.fromPayload(
            payload, DerivedWithoutAnnotation.class, DerivedWithoutAnnotation.class))
        .thenReturn(expected);

    DerivedWithoutAnnotation actual =
        transferAware.fromPayload(
            payload, DerivedWithoutAnnotation.class, DerivedWithoutAnnotation.class);

    assertSame(expected, actual);
    verify(delegate)
        .fromPayload(payload, DerivedWithoutAnnotation.class, DerivedWithoutAnnotation.class);
  }

  @Test
  public void nestedValuesAreNotTransferConverted() {
    NestedModelConverter.invocations.set(0);

    OrdinaryContainer container =
        converter.fromPayload(
            converter.toPayload(new OrdinaryContainer(new NestedModel("two"))).get(),
            OrdinaryContainer.class,
            OrdinaryContainer.class);

    assertEquals("two", container.value.value);
    assertEquals(0, NestedModelConverter.invocations.get());
  }

  @Test
  public void genericConverterClassIsAcceptedAndReceivesRequestedType() {
    assertEquals(1, GenericValueConverter.class.getTypeParameters().length);
    Type stringType = new TypeToken<GenericValue<String>>() {}.getType();
    Type integerType = new TypeToken<GenericValue<Integer>>() {}.getType();

    Payload stringPayload = converter.toPayload(new GenericValue<String>("text")).get();
    Payload integerPayload = converter.toPayload(new GenericValue<Integer>(12)).get();
    GenericValue<String> stringValue =
        converter.fromPayload(stringPayload, GenericValue.class, stringType);
    GenericValue<Integer> integerValue =
        converter.fromPayload(integerPayload, GenericValue.class, integerType);

    assertEquals("text", stringValue.value);
    assertEquals(Integer.valueOf(12), integerValue.value);
    assertSame(integerType, GenericValueConverter.lastRequestedType);
  }

  @Test
  public void classIsUsedWhenRequestedTypeIsAbsent() {
    Payload payload = converter.toPayload(new Model("value")).get();

    assertEquals(new Model("value"), converter.fromPayload(payload, Model.class, null));
    assertSame(Model.class, ModelConverter.lastTransferTypeRequest);
    assertSame(Model.class, ModelConverter.lastConversionRequest);

    Optional<Payloads> payloads = converter.toPayloads(new Model("value"));
    assertEquals(new Model("value"), converter.fromPayloads(0, payloads, Model.class, null));
    assertSame(Model.class, ModelConverter.lastTransferTypeRequest);
    assertSame(Model.class, ModelConverter.lastConversionRequest);

    Object[] values =
        converter.fromPayloads(payloads, new Class<?>[] {Model.class}, new Type[] {null});
    assertEquals(new Model("value"), values[0]);
    assertSame(Model.class, ModelConverter.lastTransferTypeRequest);
    assertSame(Model.class, ModelConverter.lastConversionRequest);
  }

  @Test
  public void parameterizedTransferTypeIsPassedIntact() {
    Type modelType = new TypeToken<ListModel<String>>() {}.getType();
    ListModel<String> value =
        converter.fromPayload(
            converter.toPayload(new ListModel<String>(Arrays.asList("one", "two"))).get(),
            ListModel.class,
            modelType);

    assertEquals("one", value.values.get(0));
    assertEquals("two", value.values.get(1));
    assertTrue(ListModelConverter.lastTransferType instanceof ParameterizedType);
  }

  @Test
  public void arrayDecodeAcceptsClassArrayForParameterizedTransferType()
      throws NoSuchMethodException {
    Optional<Payloads> payloads =
        converter.toPayloads(new ListModel<String>(Arrays.asList("one", "two")));
    Type[] genericParameterTypes =
        RawListModelMethod.class
            .getDeclaredMethod("accept", ListModel.class)
            .getGenericParameterTypes();
    assertSame(Class[].class, genericParameterTypes.getClass());

    Object[] values =
        converter.fromPayloads(payloads, new Class<?>[] {ListModel.class}, genericParameterTypes);

    assertEquals(Arrays.asList("one", "two"), ((ListModel<?>) values[0]).values);
  }

  private static class RawListModelMethod {
    void accept(ListModel value) {}
  }

  @Test
  public void invalidDeclarationsFailAsDataConverterExceptions() {
    assertInvalid(AbstractModel.class);
    assertTrue(
        assertInvalid(MissingPublicConstructorModel.class)
            .getMessage()
            .contains("must have an accessible public no-argument constructor"));
    assertTrue(
        assertInvalid(NonPublicConverterModel.class)
            .getMessage()
            .contains("must be a public class"));
    DataConverterException constructorFailure = assertInvalid(ThrowingConstructorModel.class);
    assertTrue(constructorFailure.getMessage().contains("constructor threw an exception"));
    assertEquals("constructor", constructorFailure.getCause().getMessage());

    Payload payload = DefaultDataConverter.newDefaultInstance().toPayload("value").get();
    assertThrows(
        DataConverterException.class,
        () -> converter.fromPayload(payload, NullTransferModel.class, NullTransferModel.class));
  }

  @Test
  public void mismatchedConverterResultFailsAtTheArrayDecodeBoundary() {
    Payload payload = DefaultDataConverter.newDefaultInstance().toPayload("value").get();
    Optional<Payloads> payloads = Optional.of(Payloads.newBuilder().addPayloads(payload).build());

    assertMismatchedResult(
        assertThrows(
            DataConverterException.class,
            () -> converter.fromPayload(payload, MismatchedModel.class, MismatchedModel.class)));
    assertMismatchedResult(
        assertThrows(
            DataConverterException.class,
            () ->
                converter.fromPayloads(0, payloads, MismatchedModel.class, MismatchedModel.class)));
    assertMismatchedResult(
        assertThrows(
            DataConverterException.class,
            () ->
                converter.fromPayloads(
                    payloads,
                    new Class<?>[] {MismatchedModel.class},
                    new Type[] {MismatchedModel.class})));
  }

  @Test
  public void conversionCallbackFailuresPropagateWithoutAWrapper() {
    Payload payload = DefaultDataConverter.newDefaultInstance().toPayload("value").get();

    assertEquals(
        "callback",
        assertThrows(CallbackException.class, () -> converter.toPayload(new FailingModel()))
            .getMessage());
    assertEquals(
        "callback",
        assertThrows(
                CallbackException.class,
                () -> converter.fromPayload(payload, FailingModel.class, FailingModel.class))
            .getMessage());
  }

  @Test
  public void transferTypeLookupFailureIsWrappedWithItsCause() {
    Payload payload = DefaultDataConverter.newDefaultInstance().toPayload("value").get();

    assertCallbackFailure(
        () ->
            converter.fromPayload(
                payload, FailingTransferTypeModel.class, FailingTransferTypeModel.class));
  }

  @Test
  public void dataConverterExceptionFromCallbackPassesThrough() {
    assertSame(
        ExistingFailureConverter.FAILURE,
        assertThrows(
            DataConverterException.class, () -> converter.toPayload(new ExistingFailureModel())));
  }

  @Test
  public void configuredConverterRemainsAuthoritativeAndReceivesContext() {
    DataConverter delegate = mock(DataConverter.class);
    DataConverter contextualDelegate = mock(DataConverter.class);
    SerializationContext context = mock(SerializationContext.class);
    Payload payload = Payload.getDefaultInstance();
    when(delegate.withContext(context)).thenReturn(contextualDelegate);
    when(contextualDelegate.toPayload(any())).thenReturn(Optional.of(payload));

    DataConverter contextual =
        TemporalTransferTypeDataConverter.wrap(delegate).withContext(context);
    assertSame(payload, contextual.toPayload(new Model("value")).get());

    ArgumentCaptor<Object> transferred = ArgumentCaptor.forClass(Object.class);
    verify(contextualDelegate).toPayload(transferred.capture());
    assertEquals(StringValue.of("value"), transferred.getValue());
    verify(delegate, never()).toPayload(any());
  }

  private DataConverterException assertInvalid(Class<?> modelClass) {
    DataConverterException exception =
        assertThrows(
            DataConverterException.class,
            () -> converter.toPayload(modelClass.getDeclaredConstructor().newInstance()));
    assertTrue(exception.getMessage().contains(modelClass.getName()));
    return exception;
  }

  private void assertCallbackFailure(Runnable call) {
    DataConverterException failure = assertThrows(DataConverterException.class, call::run);
    assertTrue(failure.getCause() instanceof CallbackException);
    assertEquals("callback", failure.getCause().getMessage());
  }

  private void assertMismatchedResult(DataConverterException exception) {
    assertTrue(exception.getMessage().contains(MismatchedConverter.class.getName()));
    assertTrue(exception.getMessage().contains(MismatchedModel.class.getName()));
    assertTrue(exception.getMessage().contains(String.class.getName()));
  }

  @TransferTypeConvertible(ModelConverter.class)
  public static class Model {
    public final String value;

    public Model(String value) {
      this.value = value;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Model && value.equals(((Model) other).value);
    }

    @Override
    public int hashCode() {
      return value.hashCode();
    }
  }

  public static final class ModelConverter implements TransferTypeConverter<Model> {
    static Type lastTransferTypeRequest;
    static Type lastConversionRequest;

    public ModelConverter() {}

    @Override
    public Type getTransferType(Type valueType) {
      lastTransferTypeRequest = valueType;
      return StringValue.class;
    }

    @Override
    public Object toTransferType(Model value) {
      return StringValue.of(value.value);
    }

    @Override
    public Model fromTransferType(Object value, Type valueType) {
      lastConversionRequest = valueType;
      return new Model(((StringValue) value).getValue());
    }
  }

  @TransferTypeConvertible(ReuseModelConverter.class)
  public static final class ReuseModel extends Model {
    public ReuseModel(String value) {
      super(value);
    }
  }

  public static final class ReuseModelConverter implements TransferTypeConverter<ReuseModel> {
    static final AtomicInteger instances = new AtomicInteger();

    public ReuseModelConverter() {
      instances.incrementAndGet();
    }

    @Override
    public Type getTransferType(Type valueType) {
      return StringValue.class;
    }

    @Override
    public Object toTransferType(ReuseModel value) {
      return StringValue.of(value.value);
    }

    @Override
    public ReuseModel fromTransferType(Object value, Type valueType) {
      return new ReuseModel(((StringValue) value).getValue());
    }
  }

  public static class DerivedWithoutAnnotation extends Model {
    public DerivedWithoutAnnotation(String value) {
      super(value);
    }
  }

  @TransferTypeConvertible(DerivedConverter.class)
  public static class DerivedWithAnnotation extends Model {
    public DerivedWithAnnotation(String value) {
      super(value);
    }
  }

  public static final class DerivedConverter
      implements TransferTypeConverter<DerivedWithAnnotation> {
    public DerivedConverter() {}

    @Override
    public Type getTransferType(Type valueType) {
      return StringValue.class;
    }

    @Override
    public Object toTransferType(DerivedWithAnnotation value) {
      return StringValue.of(value.value);
    }

    @Override
    public DerivedWithAnnotation fromTransferType(Object value, Type valueType) {
      return new DerivedWithAnnotation(((StringValue) value).getValue());
    }
  }

  @TransferTypeConvertible(GenericValueConverter.class)
  public static final class GenericValue<T> {
    final T value;

    GenericValue(T value) {
      this.value = value;
    }
  }

  public static final class GenericValueConverter<T>
      implements TransferTypeConverter<GenericValue<T>> {
    static Type lastRequestedType;

    public GenericValueConverter() {}

    @Override
    public Type getTransferType(Type valueType) {
      lastRequestedType = valueType;
      return ((ParameterizedType) valueType).getActualTypeArguments()[0];
    }

    @Override
    public Object toTransferType(GenericValue<T> value) {
      return value.value;
    }

    @SuppressWarnings("unchecked")
    @Override
    public GenericValue<T> fromTransferType(Object value, Type valueType) {
      lastRequestedType = valueType;
      return new GenericValue<T>((T) value);
    }
  }

  @TransferTypeConvertible(ListModelConverter.class)
  public static final class ListModel<T> {
    final List<T> values;

    ListModel(List<T> values) {
      this.values = values;
    }
  }

  public static final class ListModelConverter implements TransferTypeConverter<ListModel<?>> {
    static Type lastTransferType;

    public ListModelConverter() {}

    @Override
    public Type getTransferType(Type valueType) {
      lastTransferType = new TypeToken<List<String>>() {}.getType();
      return lastTransferType;
    }

    @Override
    public Object toTransferType(ListModel<?> value) {
      return value.values;
    }

    @Override
    public ListModel<?> fromTransferType(Object value, Type valueType) {
      return new ListModel<Object>((List<Object>) value);
    }
  }

  @TransferTypeConvertible(AbstractConverter.class)
  public static final class AbstractModel {
    public AbstractModel() {}
  }

  public abstract static class AbstractConverter implements TransferTypeConverter<AbstractModel> {}

  @TransferTypeConvertible(MissingPublicConstructorConverter.class)
  public static final class MissingPublicConstructorModel {
    public MissingPublicConstructorModel() {}
  }

  public static final class MissingPublicConstructorConverter
      implements TransferTypeConverter<MissingPublicConstructorModel> {
    private MissingPublicConstructorConverter() {}

    @Override
    public Type getTransferType(Type valueType) {
      return String.class;
    }

    @Override
    public Object toTransferType(MissingPublicConstructorModel value) {
      return "value";
    }

    @Override
    public MissingPublicConstructorModel fromTransferType(Object value, Type valueType) {
      return new MissingPublicConstructorModel();
    }
  }

  @TransferTypeConvertible(NonPublicConverter.class)
  public static final class NonPublicConverterModel {
    public NonPublicConverterModel() {}
  }

  private static final class NonPublicConverter
      implements TransferTypeConverter<NonPublicConverterModel> {
    public NonPublicConverter() {}

    @Override
    public Type getTransferType(Type valueType) {
      return String.class;
    }

    @Override
    public Object toTransferType(NonPublicConverterModel value) {
      return "value";
    }

    @Override
    public NonPublicConverterModel fromTransferType(Object value, Type valueType) {
      return new NonPublicConverterModel();
    }
  }

  @TransferTypeConvertible(ThrowingConstructorConverter.class)
  public static final class ThrowingConstructorModel {
    public ThrowingConstructorModel() {}
  }

  public static final class ThrowingConstructorConverter
      implements TransferTypeConverter<ThrowingConstructorModel> {
    public ThrowingConstructorConverter() {
      throw new IllegalStateException("constructor");
    }

    @Override
    public Type getTransferType(Type valueType) {
      return String.class;
    }

    @Override
    public Object toTransferType(ThrowingConstructorModel value) {
      return "value";
    }

    @Override
    public ThrowingConstructorModel fromTransferType(Object value, Type valueType) {
      return new ThrowingConstructorModel();
    }
  }

  @TransferTypeConvertible(NullTransferConverter.class)
  public static final class NullTransferModel {}

  public static final class NullTransferConverter
      implements TransferTypeConverter<NullTransferModel> {
    public NullTransferConverter() {}

    @Override
    public Type getTransferType(Type valueType) {
      return null;
    }

    @Override
    public Object toTransferType(NullTransferModel value) {
      return "value";
    }

    @Override
    public NullTransferModel fromTransferType(Object value, Type valueType) {
      return new NullTransferModel();
    }
  }

  @TransferTypeConvertible(MismatchedConverter.class)
  public static final class MismatchedModel {}

  public static final class MismatchedConverter implements TransferTypeConverter<String> {
    public MismatchedConverter() {}

    @Override
    public Type getTransferType(Type valueType) {
      return String.class;
    }

    @Override
    public Object toTransferType(String value) {
      return value;
    }

    @Override
    public String fromTransferType(Object value, Type valueType) {
      return (String) value;
    }
  }

  @TransferTypeConvertible(FailingConverter.class)
  public static final class FailingModel {}

  public static final class FailingConverter implements TransferTypeConverter<FailingModel> {
    public FailingConverter() {}

    @Override
    public Type getTransferType(Type valueType) {
      return String.class;
    }

    @Override
    public Object toTransferType(FailingModel value) {
      throw new CallbackException("callback");
    }

    @Override
    public FailingModel fromTransferType(Object value, Type valueType) {
      throw new CallbackException("callback");
    }
  }

  @TransferTypeConvertible(FailingTransferTypeConverter.class)
  public static final class FailingTransferTypeModel {}

  public static final class FailingTransferTypeConverter
      implements TransferTypeConverter<FailingTransferTypeModel> {
    public FailingTransferTypeConverter() {}

    @Override
    public Type getTransferType(Type valueType) {
      throw new CallbackException("callback");
    }

    @Override
    public Object toTransferType(FailingTransferTypeModel value) {
      return "value";
    }

    @Override
    public FailingTransferTypeModel fromTransferType(Object value, Type valueType) {
      return new FailingTransferTypeModel();
    }
  }

  @TransferTypeConvertible(ExistingFailureConverter.class)
  public static final class ExistingFailureModel {}

  public static final class ExistingFailureConverter
      implements TransferTypeConverter<ExistingFailureModel> {
    static final DataConverterException FAILURE = new DataConverterException("callback");

    public ExistingFailureConverter() {}

    @Override
    public Type getTransferType(Type valueType) {
      return String.class;
    }

    @Override
    public Object toTransferType(ExistingFailureModel value) {
      throw FAILURE;
    }

    @Override
    public ExistingFailureModel fromTransferType(Object value, Type valueType) {
      throw FAILURE;
    }
  }

  @TransferTypeConvertible(NullRepresentationConverter.class)
  public static final class NullRepresentationModel {
    private final boolean reconstructed;

    public NullRepresentationModel() {
      this(false);
    }

    private NullRepresentationModel(boolean reconstructed) {
      this.reconstructed = reconstructed;
    }
  }

  public static final class NullRepresentationConverter
      implements TransferTypeConverter<NullRepresentationModel> {
    public NullRepresentationConverter() {}

    @Override
    public Type getTransferType(Type valueType) {
      return String.class;
    }

    @Override
    public Object toTransferType(NullRepresentationModel value) {
      return null;
    }

    @Override
    public NullRepresentationModel fromTransferType(Object value, Type valueType) {
      assertNull(value);
      return new NullRepresentationModel(true);
    }
  }

  public static final class OrdinaryContainer {
    public NestedModel value;

    public OrdinaryContainer() {}

    private OrdinaryContainer(NestedModel value) {
      this.value = value;
    }
  }

  @TransferTypeConvertible(NestedModelConverter.class)
  public static final class NestedModel {
    public String value;

    public NestedModel() {}

    private NestedModel(String value) {
      this.value = value;
    }
  }

  public static final class NestedModelConverter implements TransferTypeConverter<NestedModel> {
    private static final AtomicInteger invocations = new AtomicInteger();

    public NestedModelConverter() {}

    @Override
    public Type getTransferType(Type valueType) {
      invocations.incrementAndGet();
      return String.class;
    }

    @Override
    public Object toTransferType(NestedModel value) {
      invocations.incrementAndGet();
      return value.value;
    }

    @Override
    public NestedModel fromTransferType(Object value, Type valueType) {
      invocations.incrementAndGet();
      return new NestedModel((String) value);
    }
  }

  private static final class CallbackException extends RuntimeException {
    private CallbackException(String message) {
      super(message);
    }
  }
}
