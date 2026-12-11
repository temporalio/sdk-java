package io.temporal.internal.worker;

import static io.temporal.payload.storage.ExternalStorageTestUtils.plainReferences;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors;
import com.google.protobuf.Message;
import io.nexusrpc.handler.OperationHandler;
import io.nexusrpc.handler.OperationImpl;
import io.nexusrpc.handler.ServiceImpl;
import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import io.temporal.activity.ActivityOptions;
import io.temporal.activity.LocalActivityOptions;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.history.v1.History;
import io.temporal.api.sdk.v1.ExternalStorageReference;
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryRequest;
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryResponse;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.context.ContextPropagator;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.common.converter.EncodingKeys;
import io.temporal.internal.payload.storage.ContextKeyedCodec;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.context.SerializationContext;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.testing.CloudTestExclusion.RequiresCloudProvisioning;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.ChildWorkflowOptions;
import io.temporal.workflow.NexusOperationOptions;
import io.temporal.workflow.NexusServiceOptions;
import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.UpdateMethod;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import io.temporal.workflow.shared.TestNexusServices;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nonnull;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

/**
 * A workflow whose history holds references encoded by a codec that only decodes under the context
 * it encoded with, so the workflow worker only completes it if it encodes and decodes each
 * reference with the context of the command or event that carries it, including after the run is
 * evicted and replayed. Every command carries a header, so a child's start header, which the server
 * copies into the parent's history, is covered too.
 *
 * <p>It also runs with plain, unmarked references, as in histories written before references were
 * encoded, which must be retrieved without the codec.
 */
@CloudTestExclusionNote("Cloud CI does not provision the Nexus endpoint required by this test.")
@Category(RequiresCloudProvisioning.class)
@RunWith(Parameterized.class)
public class WorkflowWorkerEncodedReferencesTest {
  private static final String REFERENCE_MARKER = "__temporal_external_storage_reference";

  @Parameterized.Parameters(name = "encodedReferences={0}")
  public static Collection<Boolean> encodedReferences() {
    return Arrays.asList(true, false);
  }

  private final boolean encodedReferences;
  private final AtomicInteger plainReferencesDecoded = new AtomicInteger();

  @Rule public SDKTestWorkflowRule testWorkflowRule;

  public WorkflowWorkerEncodedReferencesTest(boolean encodedReferences) {
    this.encodedReferences = encodedReferences;
    // Failure attributes are encoded, so that the failed workflow task's failure has a payload to
    // store.
    DataConverter converter =
        new CodecDataConverter(
            DefaultDataConverter.STANDARD_INSTANCE,
            Collections.singletonList(
                new PlainReferenceCountingCodec(new ContextKeyedCodec(), plainReferencesDecoded)),
            true);
    // Every payload is offloaded.
    ExternalStorage.Builder storage =
        ExternalStorage.newBuilder()
            .setDriver(TestStorageDriver.create())
            .setPayloadSizeThreshold(0);
    testWorkflowRule =
        SDKTestWorkflowRule.newBuilder()
            .setWorkflowTypes(EncodedReferencesWorkflowImpl.class, ChildWorkflowImpl.class)
            .setActivityImplementations(new EchoImpl())
            .setNexusServiceImplementation(new EchoNexusServiceImpl())
            .setWorkflowClientOptions(
                WorkflowClientOptions.newBuilder()
                    .setDataConverter(converter)
                    .setExternalStorage(
                        (encodedReferences ? storage : plainReferences(storage)).build())
                    .setContextPropagators(Collections.singletonList(new HeaderPropagator()))
                    .build())
            .build();
  }

  @Test
  public void encodedReferencesDecodeWithTheContextOfTheirEvent() {
    String workflowId = "encoded-refs-" + UUID.randomUUID();
    EncodedReferencesWorkflow workflow =
        testWorkflowRule
            .getWorkflowClient()
            .newWorkflowStub(
                EncodedReferencesWorkflow.class,
                WorkflowOptions.newBuilder()
                    .setWorkflowId(workflowId)
                    .setTaskQueue(testWorkflowRule.getTaskQueue())
                    // A reference the worker cannot decode fails the task until the run times out.
                    .setWorkflowRunTimeout(Duration.ofSeconds(30))
                    .build());
    EncodedReferencesWorkflowImpl.failFirstTask.set(true);
    WorkflowClient.start(workflow::execute, "input");

    // The activity and Nexus results arrive in later tasks than the events that scheduled them.
    long deadline = System.currentTimeMillis() + 20_000;
    while (!"ready".equals(workflow.progress())) {
      assertTrue("the workflow should get its results", System.currentTimeMillis() < deadline);
      testWorkflowRule.sleep(Duration.ofMillis(100));
    }

    // Each eviction makes the next task replay the whole history with fresh contexts.
    testWorkflowRule.invalidateWorkflowCache();
    assertEquals("update:u", workflow.update("u"));
    testWorkflowRule.invalidateWorkflowCache();
    workflow.signal("s");

    assertEquals(
        "activity:input local:input child:input nexus:input update:u signal:s",
        WorkflowStub.fromTyped(workflow).getResult(String.class));
    assertEquals(
        "the codec should not be given a plain reference", 0, plainReferencesDecoded.get());
    History history = history(workflowId);
    if (!encodedReferences) {
      assertEquals(
          "every payload in the history should be a plain reference",
          Collections.emptyList(),
          payloadsThatAreNotPlainReferences(history));
      return;
    }
    assertEquals(
        "the history should hold references encoded in each context",
        new HashSet<>(
            Arrays.asList(
                "workflow:" + namespace() + "/" + workflowId,
                "workflow:" + namespace() + "/" + workflowId + "-child",
                activityContext(workflowId, false),
                activityContext(workflowId, true),
                "nexus:"
                    + testWorkflowRule.getNexusEndpoint().getSpec().getName()
                    + "/TestNexusService1/operation")),
        encodedContexts(history));
    assertEquals(
        "every payload in the history should be a reference encoded with the codec",
        Collections.emptyList(),
        unencodedPayloads(history));
  }

  private String activityContext(String workflowId, boolean local) {
    return "activity:"
        + namespace()
        + "/"
        + workflowId
        + "/EncodedReferencesWorkflow/Echo/"
        + testWorkflowRule.getTaskQueue()
        + "/"
        + local;
  }

  private String namespace() {
    return testWorkflowRule.getWorkflowClient().getOptions().getNamespace();
  }

  /** The history as the server stores it. */
  private History history(String workflowId) {
    GetWorkflowExecutionHistoryResponse response =
        testWorkflowRule
            .getWorkflowServiceStubs()
            .blockingStub()
            .getWorkflowExecutionHistory(
                GetWorkflowExecutionHistoryRequest.newBuilder()
                    .setNamespace(namespace())
                    .setExecution(WorkflowExecution.newBuilder().setWorkflowId(workflowId))
                    .build());
    return response.getHistory();
  }

  /** The contexts of the encoded payloads in {@code history}. */
  private static Set<String> encodedContexts(History history) {
    Set<String> contexts = new HashSet<>();
    for (Payload payload : payloads(history)) {
      String context = ContextKeyedCodec.encodedContext(payload);
      if (context != null) {
        contexts.add(context);
      }
    }
    return contexts;
  }

  private static List<Payload> unencodedPayloads(History history) {
    List<Payload> unencoded = new ArrayList<>();
    for (Payload payload : payloads(history)) {
      if (ContextKeyedCodec.encodedContext(payload) == null) {
        unencoded.add(payload);
      }
    }
    return unencoded;
  }

  private static List<Payload> payloadsThatAreNotPlainReferences(History history) {
    List<Payload> others = new ArrayList<>();
    for (Payload payload : payloads(history)) {
      if (!isPlainReference(payload)) {
        others.add(payload);
      }
    }
    return others;
  }

  /** True if {@code payload} is an unmarked reference that no codec encoded. */
  private static boolean isPlainReference(Payload payload) {
    Map<String, ByteString> metadata = payload.getMetadataMap();
    return ByteString.copyFromUtf8("json/protobuf")
            .equals(metadata.get(EncodingKeys.METADATA_ENCODING_KEY))
        && ByteString.copyFromUtf8(ExternalStorageReference.getDescriptor().getFullName())
            .equals(metadata.get(EncodingKeys.METADATA_MESSAGE_TYPE_KEY))
        && !metadata.containsKey(REFERENCE_MARKER);
  }

  private static List<Payload> payloads(Message message) {
    List<Payload> payloads = new ArrayList<>();
    collectPayloads(message, payloads);
    return payloads;
  }

  private static void collectPayloads(Object value, List<Payload> payloads) {
    if (value instanceof Payload) {
      payloads.add((Payload) value);
      return;
    }
    if (!(value instanceof Message)) {
      return;
    }
    for (Map.Entry<Descriptors.FieldDescriptor, Object> field :
        ((Message) value).getAllFields().entrySet()) {
      if (field.getKey().getJavaType() != Descriptors.FieldDescriptor.JavaType.MESSAGE) {
        continue;
      }
      if (field.getKey().isRepeated()) {
        for (Object element : (List<?>) field.getValue()) {
          collectPayloads(element, payloads);
        }
      } else {
        collectPayloads(field.getValue(), payloads);
      }
    }
  }

  /** Counts the plain references it is asked to decode, which a codec must never see. */
  private static final class PlainReferenceCountingCodec implements PayloadCodec {
    private final PayloadCodec delegate;
    private final AtomicInteger plainReferencesDecoded;

    PlainReferenceCountingCodec(PayloadCodec delegate, AtomicInteger plainReferencesDecoded) {
      this.delegate = delegate;
      this.plainReferencesDecoded = plainReferencesDecoded;
    }

    @Override
    @Nonnull
    public PayloadCodec withContext(@Nonnull SerializationContext context) {
      return new PlainReferenceCountingCodec(delegate.withContext(context), plainReferencesDecoded);
    }

    @Override
    @Nonnull
    public List<Payload> encode(@Nonnull List<Payload> payloads) {
      return delegate.encode(payloads);
    }

    @Override
    @Nonnull
    public List<Payload> decode(@Nonnull List<Payload> payloads) {
      for (Payload payload : payloads) {
        if (isPlainReference(payload)) {
          plainReferencesDecoded.incrementAndGet();
        }
      }
      return delegate.decode(payloads);
    }
  }

  /** Puts a header on every command, and checks that each one arrives intact. */
  private static final class HeaderPropagator implements ContextPropagator {
    private static final String KEY = "test-header";
    private static final Payload VALUE =
        DefaultDataConverter.STANDARD_INSTANCE.toPayload("header-value").get();

    @Override
    public String getName() {
      return KEY;
    }

    @Override
    public Map<String, Payload> serializeContext(Object context) {
      return Collections.singletonMap(KEY, VALUE);
    }

    @Override
    public Object deserializeContext(Map<String, Payload> header) {
      if (header.containsKey(KEY)) {
        assertEquals(VALUE, header.get(KEY));
      }
      return "header-value";
    }

    @Override
    public Object getCurrentContext() {
      return "header-value";
    }

    @Override
    public void setCurrentContext(Object context) {}
  }

  @WorkflowInterface
  public interface EncodedReferencesWorkflow {
    @WorkflowMethod(name = "EncodedReferencesWorkflow")
    String execute(String input);

    @QueryMethod
    String progress();

    @UpdateMethod
    String update(String value);

    @SignalMethod
    void signal(String value);
  }

  public static class EncodedReferencesWorkflowImpl implements EncodedReferencesWorkflow {
    static final AtomicBoolean failFirstTask = new AtomicBoolean();

    private String progress = "started";
    private String update;
    private String signal;

    @Override
    public String execute(String input) {
      if (failFirstTask.compareAndSet(true, false)) {
        throw new IllegalStateException("fails the first workflow task");
      }
      String activityResult =
          Workflow.newActivityStub(
                  Echo.class,
                  ActivityOptions.newBuilder()
                      .setStartToCloseTimeout(Duration.ofSeconds(10))
                      .build())
              .echo(input);
      String localActivityResult =
          Workflow.newLocalActivityStub(
                  Echo.class,
                  LocalActivityOptions.newBuilder()
                      .setStartToCloseTimeout(Duration.ofSeconds(10))
                      .build())
              .echo(input);
      String childResult =
          Workflow.newChildWorkflowStub(
                  ChildWorkflow.class,
                  ChildWorkflowOptions.newBuilder()
                      .setWorkflowId(Workflow.getInfo().getWorkflowId() + "-child")
                      .setStaticSummary("child summary")
                      .build())
              .execute(input);
      String nexusResult =
          Workflow.newNexusServiceStub(
                  TestNexusServices.TestNexusService1.class,
                  NexusServiceOptions.newBuilder()
                      .setOperationOptions(
                          NexusOperationOptions.newBuilder()
                              .setScheduleToCloseTimeout(Duration.ofSeconds(10))
                              .build())
                      .build())
              .operation(input);
      progress = "ready";
      Workflow.await(() -> signal != null);
      return "activity:"
          + activityResult
          + " local:"
          + localActivityResult
          + " child:"
          + childResult
          + " nexus:"
          + nexusResult
          + " update:"
          + update
          + " signal:"
          + signal;
    }

    @Override
    public String progress() {
      return progress;
    }

    @Override
    public String update(String value) {
      update = value;
      return "update:" + value;
    }

    @Override
    public void signal(String value) {
      signal = value;
    }
  }

  @WorkflowInterface
  public interface ChildWorkflow {
    @WorkflowMethod(name = "ChildWorkflow")
    String execute(String input);
  }

  public static class ChildWorkflowImpl implements ChildWorkflow {
    @Override
    public String execute(String input) {
      return input;
    }
  }

  @ActivityInterface
  public interface Echo {
    @ActivityMethod(name = "Echo")
    String echo(String input);
  }

  public static class EchoImpl implements Echo {
    @Override
    public String echo(String input) {
      return input;
    }
  }

  @ServiceImpl(service = TestNexusServices.TestNexusService1.class)
  public static class EchoNexusServiceImpl {
    @OperationImpl
    public OperationHandler<String, String> operation() {
      return OperationHandler.sync((ctx, details, input) -> input);
    }
  }
}
