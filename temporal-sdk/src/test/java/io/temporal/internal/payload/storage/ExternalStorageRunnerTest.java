package io.temporal.internal.payload.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.google.protobuf.ByteString;
import com.uber.m3.tally.NoopScope;
import io.temporal.api.command.v1.Command;
import io.temporal.api.command.v1.CommandOrBuilder;
import io.temporal.api.command.v1.CompleteWorkflowExecutionCommandAttributes;
import io.temporal.api.command.v1.ScheduleActivityTaskCommandAttributes;
import io.temporal.api.command.v1.ScheduleActivityTaskCommandAttributesOrBuilder;
import io.temporal.api.command.v1.StartChildWorkflowExecutionCommandAttributes;
import io.temporal.api.common.v1.ActivityType;
import io.temporal.api.common.v1.Header;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.common.v1.SearchAttributes;
import io.temporal.api.sdk.v1.UserMetadata;
import io.temporal.api.workflowservice.v1.RespondWorkflowTaskCompletedRequest;
import io.temporal.api.workflowservice.v1.SignalWorkflowExecutionRequest;
import io.temporal.common.CancellationToken;
import io.temporal.internal.common.AsyncSemaphore;
import io.temporal.internal.concurrent.structured.CancelSource;
import io.temporal.internal.payload.visitor.MessageVisitor;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.payload.storage.PayloadCache;
import io.temporal.payload.storage.StorageDriver;
import io.temporal.payload.storage.StorageDriverActivityInfo;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import io.temporal.payload.storage.StorageDriverWorkflowInfo;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/** Tests external storage message conversion. */
public class ExternalStorageRunnerTest {

  @Test
  public void systemEnvelopeOffloadsOnlyNestedPayloads() throws Exception {
    TestStorageDriver driver = TestStorageDriver.named("system");
    ExternalStorageRunner transformer = transformer(driver, 0);
    io.temporal.api.workflowservice.v1.SignalWithStartWorkflowExecutionRequest request =
        io.temporal.api.workflowservice.v1.SignalWithStartWorkflowExecutionRequest.newBuilder()
            .setInput(Payloads.newBuilder().addPayloads(payload("workflow")))
            .setSignalInput(Payloads.newBuilder().addPayloads(payload("signal")))
            .setSearchAttributes(
                SearchAttributes.newBuilder().putIndexedFields("key", payload("search")))
            .build();
    Payload envelope = io.temporal.internal.payload.visitor.SystemNexusPayloads.pack(request);
    Payloads original = Payloads.newBuilder().addPayloads(envelope).build();
    Payloads.Builder builder = original.toBuilder();
    transformer.store(builder, null, null, CancellationToken.none());
    Payload stored = builder.getPayloads(0);
    assertTrue(io.temporal.internal.payload.visitor.SystemNexusPayloads.isSystemPayload(stored));
    assertNull(ExternalStorageReferences.tryParseReference(stored));
    io.temporal.api.workflowservice.v1.SignalWithStartWorkflowExecutionRequest nested =
        io.temporal.api.workflowservice.v1.SignalWithStartWorkflowExecutionRequest.parseFrom(
            stored.getData());
    assertNotNull(ExternalStorageReferences.tryParseReference(nested.getInput().getPayloads(0)));
    assertNotNull(
        ExternalStorageReferences.tryParseReference(nested.getSignalInput().getPayloads(0)));
    assertEquals(request.getSearchAttributes(), nested.getSearchAttributes());
    assertEquals(original, transformer.retrieve(builder.build(), CancellationToken.none()));
  }

  @Test
  public void storeAndRetrieveRoundTripsOverAMessage() throws Exception {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    ExternalStorageRunner transformer = transformer(driver, 0);
    Payloads message =
        Payloads.newBuilder().addPayloads(payload("a")).addPayloads(payload("b")).build();

    Payloads.Builder builder = message.toBuilder();
    transformer.store(builder, null, null, CancellationToken.none());
    Payloads stored = builder.build();

    assertNotNull(ExternalStorageReferences.tryParseReference(stored.getPayloads(0)));
    assertNotNull(ExternalStorageReferences.tryParseReference(stored.getPayloads(1)));

    Payloads retrieved = transformer.retrieve(stored, CancellationToken.none());
    assertEquals(message, retrieved);
  }

  @Test
  public void storeOffloadsHeaders() throws Exception {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    ExternalStorageRunner transformer = transformer(driver, 0);
    SignalWorkflowExecutionRequest request =
        SignalWorkflowExecutionRequest.newBuilder()
            .setHeader(Header.newBuilder().putFields("trace", payload("ctx")))
            .setInput(Payloads.newBuilder().addPayloads(payload("arg")))
            .build();

    SignalWorkflowExecutionRequest.Builder builder = request.toBuilder();
    transformer.store(builder, null, null, CancellationToken.none());
    SignalWorkflowExecutionRequest stored = builder.build();

    assertNotNull(
        "headers must be offloaded like any other payload",
        ExternalStorageReferences.tryParseReference(stored.getHeader().getFieldsOrThrow("trace")));
    assertNotNull(
        "input must be offloaded",
        ExternalStorageReferences.tryParseReference(stored.getInput().getPayloads(0)));
  }

  @Test
  public void retrieveStillResolvesAHeaderStoredElsewhere() throws Exception {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    ExternalStorageRunner transformer = transformer(driver, 0);

    Payloads.Builder headerValue = Payloads.newBuilder().addPayloads(payload("ctx"));
    transformer.store(headerValue, null, null, CancellationToken.none());
    Payload storedHeader = headerValue.build().getPayloads(0);
    assertNotNull(ExternalStorageReferences.tryParseReference(storedHeader));

    SignalWorkflowExecutionRequest request =
        SignalWorkflowExecutionRequest.newBuilder()
            .setHeader(Header.newBuilder().putFields("trace", storedHeader))
            .build();

    SignalWorkflowExecutionRequest retrieved =
        transformer.retrieve(request, CancellationToken.none());

    assertEquals(payload("ctx"), retrieved.getHeader().getFieldsOrThrow("trace"));
  }

  @Test
  public void walksNestedPayloads() throws Exception {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    ExternalStorageRunner transformer = transformer(driver, 0);
    Command command =
        Command.newBuilder()
            .setScheduleActivityTaskCommandAttributes(
                ScheduleActivityTaskCommandAttributes.newBuilder()
                    .setInput(Payloads.newBuilder().addPayloads(payload("deep"))))
            .build();

    Command.Builder builder = command.toBuilder();
    transformer.store(builder, null, null, CancellationToken.none());
    Command stored = builder.build();

    Payload nested = stored.getScheduleActivityTaskCommandAttributes().getInput().getPayloads(0);
    assertNotNull(ExternalStorageReferences.tryParseReference(nested));
    assertEquals(command, transformer.retrieve(stored, CancellationToken.none()));
  }

  @Test
  public void payloadBelowThresholdLeavesMessageUnchanged() throws Exception {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    ExternalStorageRunner transformer = transformer(driver, 1024);
    Payloads message = Payloads.newBuilder().addPayloads(payload("small")).build();

    Payloads.Builder builder = message.toBuilder();
    transformer.store(builder, null, null, CancellationToken.none());
    Payloads stored = builder.build();

    assertNull(ExternalStorageReferences.tryParseReference(stored.getPayloads(0)));
    assertEquals(message, stored);
    assertTrue(driver.storeBatchSizes.isEmpty());
  }

  @Test
  public void searchAttributesAreNotOffloaded() throws Exception {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    ExternalStorageRunner transformer = transformer(driver, 0);
    Command command =
        Command.newBuilder()
            .setStartChildWorkflowExecutionCommandAttributes(
                StartChildWorkflowExecutionCommandAttributes.newBuilder()
                    .setInput(Payloads.newBuilder().addPayloads(payload("input")))
                    .setSearchAttributes(
                        SearchAttributes.newBuilder()
                            .putIndexedFields("k", payload("indexed-value"))))
            .build();

    Command.Builder builder = command.toBuilder();
    transformer.store(builder, null, null, CancellationToken.none());
    Command stored = builder.build();

    StartChildWorkflowExecutionCommandAttributes attrs =
        stored.getStartChildWorkflowExecutionCommandAttributes();
    assertNotNull(ExternalStorageReferences.tryParseReference(attrs.getInput().getPayloads(0)));
    Payload indexed = attrs.getSearchAttributes().getIndexedFieldsOrThrow("k");
    assertNull(ExternalStorageReferences.tryParseReference(indexed));
    assertEquals(payload("indexed-value"), indexed);
  }

  @Test
  public void throwIfContainsReferenceThrowsOnANestedReference() throws Exception {
    ExternalStorageRunner transformer = transformer(TestStorageDriver.named("d1"), 0);
    RespondWorkflowTaskCompletedRequest.Builder request =
        RespondWorkflowTaskCompletedRequest.newBuilder()
            .addCommands(
                Command.newBuilder()
                    .setScheduleActivityTaskCommandAttributes(
                        ScheduleActivityTaskCommandAttributes.newBuilder()
                            .setActivityId("act-1")
                            .setInput(
                                Payloads.newBuilder().addPayloads(payload("activity-input")))));
    transformer.store(request, null, null, CancellationToken.none());
    RespondWorkflowTaskCompletedRequest stored = request.build();

    assertThrows(
        ExternalStorageNotConfiguredException.class,
        () -> ExternalStorageRunner.throwIfContainsReference(stored));
  }

  @Test
  public void throwIfContainsReferenceThrowsOnReference() throws Exception {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    ExternalStorageRunner transformer = transformer(driver, 0);
    Payloads.Builder builder = Payloads.newBuilder().addPayloads(payload("a"));
    transformer.store(builder, null, null, CancellationToken.none());
    Payloads stored = builder.build();

    assertThrows(
        ExternalStorageNotConfiguredException.class,
        () -> ExternalStorageRunner.throwIfContainsReference(stored));
  }

  @Test
  public void throwIfContainsReferenceAllowsInlinePayloads() {
    Payloads inline = Payloads.newBuilder().addPayloads(payload("a")).build();
    ExternalStorageRunner.throwIfContainsReference(inline);
  }

  @Test
  public void storeScopesCommandTargetOverAttributesAndMetadata() {
    TestStorageDriver driver = TestStorageDriver.named("d1");
    ExternalStorageRunner storage = transformer(driver, 0);

    RespondWorkflowTaskCompletedRequest.Builder request =
        RespondWorkflowTaskCompletedRequest.newBuilder()
            .addCommands(
                Command.newBuilder()
                    .setUserMetadata(
                        UserMetadata.newBuilder().setSummary(payload("activity-summary")))
                    .setScheduleActivityTaskCommandAttributes(
                        ScheduleActivityTaskCommandAttributes.newBuilder()
                            .setActivityId("act-1")
                            .setActivityType(ActivityType.newBuilder().setName("MyActivity"))
                            .setInput(
                                Payloads.newBuilder().addPayloads(payload("activity-input")))))
            .addCommands(
                Command.newBuilder()
                    .setCompleteWorkflowExecutionCommandAttributes(
                        CompleteWorkflowExecutionCommandAttributes.newBuilder()
                            .setResult(Payloads.newBuilder().addPayloads(payload("wf-result")))));

    StorageDriverTargetInfo workflowTarget =
        new StorageDriverWorkflowInfo("ns", "wf-1", "run-1", "MyWorkflow");
    MessageVisitor<StorageDriverTargetInfo> visitor =
        (current, message) -> {
          if (message instanceof CommandOrBuilder) {
            CommandOrBuilder command = (CommandOrBuilder) message;
            if (command.getAttributesCase()
                == Command.AttributesCase.SCHEDULE_ACTIVITY_TASK_COMMAND_ATTRIBUTES) {
              ScheduleActivityTaskCommandAttributesOrBuilder attrs =
                  command.getScheduleActivityTaskCommandAttributesOrBuilder();
              return new StorageDriverActivityInfo(
                  "ns", attrs.getActivityId(), null, attrs.getActivityType().getName());
            }
          }
          return current;
        };

    storage.store(request, workflowTarget, visitor, CancellationToken.none());

    assertEquals(
        new StorageDriverActivityInfo("ns", "act-1", null, "MyActivity"),
        driver.targetFor("activity-input"));
    assertEquals(
        new StorageDriverActivityInfo("ns", "act-1", null, "MyActivity"),
        driver.targetFor("activity-summary"));
    assertEquals(workflowTarget, driver.targetFor("wf-result"));
  }

  @Test
  public void callerCancellationAbortsStore() {
    ExternalStorageRunner storage = transformer(TestStorageDriver.named("d1").neverAnswers(), 0);
    CancelSource<CancellationException> caller = new CancelSource<>(CancellationException::new);
    caller.cancel();
    Payloads message = Payloads.newBuilder().addPayloads(payload("big")).build();

    assertThrows(
        CancellationException.class,
        () -> storage.store(message.toBuilder(), null, null, caller.token()));
  }

  @Test
  public void completedOperationsReleaseTheirCancellationRegistrations() {
    RegistrationCountingToken token = new RegistrationCountingToken();
    ExternalStorageRunner storage = transformer(TestStorageDriver.named("d1"), 0);

    for (int i = 0; i < 5; i++) {
      Payloads.Builder builder = Payloads.newBuilder().addPayloads(payload("a"));
      storage.store(builder, null, null, token);
      storage.retrieve(builder.build(), token);
    }

    assertEquals(0, token.open());
  }

  private static ExternalStorageRunner transformer(StorageDriver driver, int threshold) {
    ExternalStoragePayloadTransformer payloadTransformer =
        ExternalStoragePayloadTransformer.fromOptions(
            ExternalStorage.newBuilder()
                .setDriver(driver)
                .setPayloadSizeThreshold(threshold)
                .build(),
            "default",
            PayloadCache.disabled(),
            new NoopScope());
    return new ExternalStorageRunner(payloadTransformer, 4, new AsyncSemaphore(64), false);
  }

  private static Payload payload(String data) {
    return Payload.newBuilder().setData(ByteString.copyFromUtf8(data)).build();
  }

  private static final class RegistrationCountingToken
      implements CancellationToken<CancellationException> {
    private final AtomicInteger open = new AtomicInteger();

    int open() {
      return open.get();
    }

    @Override
    public boolean isCancellationRequested() {
      return false;
    }

    @Override
    public void throwIfCancellationRequested() {}

    @Override
    public Registration onCancel(Runnable callback) {
      open.incrementAndGet();
      return open::decrementAndGet;
    }
  }
}
