package io.temporal.workflow.nexus;

import static org.junit.Assert.*;

import com.google.protobuf.ByteString;
import com.uber.m3.tally.NoopScope;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.enums.v1.WorkflowIdConflictPolicy;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.sdk.v1.ExternalStorageReference;
import io.temporal.api.workflowservice.v1.SignalWithStartWorkflowExecutionRequest;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.CancellationToken;
import io.temporal.common.context.ContextPropagator;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.common.interceptors.WorkerInterceptorBase;
import io.temporal.common.interceptors.WorkflowInboundCallsInterceptor;
import io.temporal.common.interceptors.WorkflowInboundCallsInterceptorBase;
import io.temporal.common.interceptors.WorkflowOutboundCallsInterceptor;
import io.temporal.common.interceptors.WorkflowOutboundCallsInterceptorBase;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.internal.payload.visitor.SystemNexusPayloads;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.context.SerializationContext;
import io.temporal.payload.context.WorkflowSerializationContext;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.payload.storage.PayloadCache;
import io.temporal.payload.storage.StorageDriverWorkflowInfo;
import io.temporal.testing.CloudTestExclusion.RequiresCloudProvisioning;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.WorkflowReplayer;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.testing.internal.TracingWorkerInterceptor;
import io.temporal.worker.WorkerFactoryOptions;
import io.temporal.workflow.*;
import java.util.*;
import java.util.stream.Collectors;
import javax.annotation.Nonnull;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

@CloudTestExclusionNote("Requires a server supporting the Temporal system Nexus workflow service.")
@Category(RequiresCloudProvisioning.class)
@RunWith(Parameterized.class)
public class SystemSignalWithStartIntegrationTest {
  private static final TestContextPropagator LEGACY = new TestContextPropagator("legacy", false);
  private static final TestContextPropagator ENCODED = new TestContextPropagator("encoded", true);

  @Parameterized.Parameters(name = "externalStorage={0}, batchCodec={1}")
  public static Object[][] storageAndCodecModes() {
    return new Object[][] {{false, false}, {true, false}, {false, true}, {true, true}};
  }

  private final boolean externalStorageEnabled;
  private final boolean batchCodecEnabled;
  private final TestStorageDriver storageDriver = TestStorageDriver.named("signal-with-start");
  private final TestStorageDriver firstDestinationStorage =
      TestStorageDriver.named("first-destination");
  private final TestStorageDriver secondDestinationStorage =
      TestStorageDriver.named("second-destination");
  private final ExternalStorage storage =
      ExternalStorage.newBuilder()
          .setDrivers(
              Arrays.asList(storageDriver, firstDestinationStorage, secondDestinationStorage))
          .setDriverSelector(
              (context, payload) -> {
                if (context.getTarget() instanceof StorageDriverWorkflowInfo) {
                  StorageDriverWorkflowInfo target =
                      (StorageDriverWorkflowInfo) context.getTarget();
                  if ("SystemSignalTarget".equals(target.getType())) {
                    assertEquals(context.getNamespace(), target.getNamespace());
                    if (payload.containsMetadata(DestinationCodec.KEY)) {
                      assertEquals(
                          target.getNamespace() + "/" + target.getId(),
                          payload.getMetadataOrThrow(DestinationCodec.KEY).toStringUtf8());
                    }
                    return destinationStorage(target.getId());
                  }
                }
                return storageDriver;
              })
          .setPayloadSizeThreshold(0)
          .build();

  @Rule public final SDKTestWorkflowRule rule;

  public SystemSignalWithStartIntegrationTest(
      boolean externalStorageEnabled, boolean batchCodecEnabled) {
    this.externalStorageEnabled = externalStorageEnabled;
    this.batchCodecEnabled = batchCodecEnabled;
    rule =
        SDKTestWorkflowRule.newBuilder()
            .setWorkflowTypes(CallerImpl.class, ConcurrentCallerImpl.class, TargetImpl.class)
            .setWorkerFactoryOptions(
                WorkerFactoryOptions.newBuilder()
                    .setWorkerInterceptors(
                        new WorkerInterceptorBase() {
                          @Override
                          public WorkflowInboundCallsInterceptor interceptWorkflow(
                              WorkflowInboundCallsInterceptor next) {
                            return new WorkflowInboundCallsInterceptorBase(next) {
                              @Override
                              public void init(WorkflowOutboundCallsInterceptor outbound) {
                                super.init(
                                    new WorkflowOutboundCallsInterceptorBase(outbound) {
                                      @Override
                                      public ExecuteNexusOperationOutput<
                                              SignalWithStartWorkflowResponse>
                                          executeSignalWithStartWorkflow(
                                              ExecuteNexusOperationInput<
                                                      SignalWithStartWorkflowResponse>
                                                  input) {
                                        SignalWithStartWorkflowRequest request =
                                            (SignalWithStartWorkflowRequest) input.getArg();
                                        Map<String, Payload> headers = new HashMap<>();
                                        if (request.getHeaders() != null)
                                          headers.putAll(request.getHeaders());
                                        headers.put(
                                            "manual",
                                            DefaultDataConverter.STANDARD_INSTANCE
                                                .toPayload("manual-header")
                                                .get());
                                        return super.executeSignalWithStartWorkflow(
                                            new ExecuteNexusOperationInput<>(
                                                input.getEndpoint(),
                                                input.getService(),
                                                input.getOperation(),
                                                input.getResultClass(),
                                                input.getResultType(),
                                                request.toBuilder().setHeaders(headers).build(),
                                                input.getOptions(),
                                                input.getHeaders()));
                                      }

                                      @Override
                                      public <R>
                                          ExecuteNexusOperationOutput<R> executeNexusOperation(
                                              ExecuteNexusOperationInput<R> input) {
                                        throw new AssertionError(
                                            "System operations must bypass ordinary Nexus interception");
                                      }
                                    });
                              }
                            };
                          }
                        },
                        new TracingWorkerInterceptor(
                            new TracingWorkerInterceptor.FilteredTrace() {
                              @Override
                              public boolean add(String event) {
                                assertFalse(
                                    "Direct implementations must also bypass ordinary Nexus hooks",
                                    event.startsWith("executeNexusOperation "));
                                return super.add(event);
                              }
                            }))
                    .build())
            .setWorkflowClientOptions(
                WorkflowClientOptions.newBuilder()
                    .setContextPropagators(Arrays.asList(LEGACY, ENCODED))
                    .setExternalStorage(externalStorageEnabled ? storage : null)
                    .setDataConverter(
                        new CodecDataConverter(
                            DefaultDataConverter.STANDARD_INSTANCE,
                            Collections.singletonList(
                                new DestinationCodec(null, batchCodecEnabled))))
                    .build())
            .build();
  }

  @Before
  public void requireSystemService() {
    Assume.assumeTrue(
        "System Nexus requires a supporting external server",
        SDKTestWorkflowRule.useExternalService);
  }

  @Test
  public void startsThenSignalsTheExistingExecutionAndReplays() throws Exception {
    Caller caller = rule.newWorkflowStubTimeoutOptions(Caller.class);
    String target = caller.run();
    assertEquals(
        "start:first:second",
        rule.getWorkflowClient().newUntypedWorkflowStub(target).getResult(String.class));
    assertStorageUsed();
    assertDestinationStorage(target);
    String callerId =
        io.temporal.client.WorkflowStub.fromTyped(caller).getExecution().getWorkflowId();
    WorkflowReplayer.replayWorkflowExecution(rule.getExecutionHistory(callerId), rule.getWorker());
    replayTarget(target);
  }

  @Test
  public void concurrentCallsUseDestinationCodecContextAndPreserveOuterEnvelopes()
      throws Exception {
    ConcurrentCaller caller = rule.newWorkflowStubTimeoutOptions(ConcurrentCaller.class);
    List<String> targets = caller.run();
    for (String target : targets) {
      assertEquals(
          "start:first:second",
          rule.getWorkflowClient().newUntypedWorkflowStub(target).getResult(String.class));
      assertDestinationStorage(target);
    }
    assertStorageUsed();
    String callerId = WorkflowStub.fromTyped(caller).getExecution().getWorkflowId();
    int scheduled = 0;
    for (HistoryEvent event : rule.getExecutionHistory(callerId).getEvents()) {
      if (!event.hasNexusOperationScheduledEventAttributes()) continue;
      scheduled++;
      Payload envelope = event.getNexusOperationScheduledEventAttributes().getInput();
      assertTrue(SystemNexusPayloads.isSystemPayload(envelope));
      assertFalse(envelope.containsMetadata(DestinationCodec.KEY));
      assertEquals(0, envelope.getExternalPayloadsCount());
      SignalWithStartWorkflowExecutionRequest request =
          SignalWithStartWorkflowExecutionRequest.parseFrom(envelope.getData());
      assertTrue(targets.contains(request.getWorkflowId()));
      String expected = request.getNamespace() + "/" + request.getWorkflowId();
      List<Payload> embedded = embeddedPayloads(request);
      assertEquals(batchCodecEnabled ? 5 : 7, embedded.size());
      assertEquals(batchCodecEnabled ? 1 : 3, request.getInput().getPayloadsCount());
      assertEquals(3, request.getHeader().getFieldsCount());
      if (externalStorageEnabled) {
        List<Payload> offloaded = new ArrayList<>(embedded);
        offloaded.addAll(request.getHeader().getFieldsMap().values());
        for (Payload payload : offloaded) {
          assertEquals(
              ExternalStorageReference.getDescriptor().getFullName(),
              payload.getMetadataOrThrow("messageType").toStringUtf8());
          assertTrue(payload.getExternalPayloadsCount() > 0);
          ExternalStorageReference.Builder reference = ExternalStorageReference.newBuilder();
          com.google.protobuf.util.JsonFormat.parser()
              .merge(payload.getData().toStringUtf8(), reference);
          assertEquals(
              destinationStorage(request.getWorkflowId()).getName(), reference.getDriverName());
        }
        request =
            ExternalStorageRunner.create(
                    storage, request.getNamespace(), PayloadCache.disabled(), new NoopScope())
                .retrieve(request, CancellationToken.none());
        embedded = embeddedPayloads(request);
      }
      for (Payload payload : embedded) {
        assertEquals(expected, payload.getMetadataOrThrow(DestinationCodec.KEY).toStringUtf8());
      }
      assertEquals(
          DefaultDataConverter.STANDARD_INSTANCE.toPayload("manual-header").get(),
          request.getHeader().getFieldsOrThrow("manual"));
      assertEquals(
          DefaultDataConverter.STANDARD_INSTANCE.toPayload("legacy-context").get(),
          request.getHeader().getFieldsOrThrow("legacy"));
      Payload encoded = request.getHeader().getFieldsOrThrow("encoded");
      assertEquals(expected, encoded.getMetadataOrThrow(DestinationCodec.KEY).toStringUtf8());
      Payload decoded =
          new DestinationCodec(expected, batchCodecEnabled)
              .decode(Collections.singletonList(encoded))
              .get(0);
      assertEquals(
          "encoded-context",
          DefaultDataConverter.STANDARD_INSTANCE.fromPayload(decoded, String.class, String.class));
    }
    assertEquals(4, scheduled);
    WorkflowReplayer.replayWorkflowExecution(rule.getExecutionHistory(callerId), rule.getWorker());
    for (String target : targets) {
      replayTarget(target);
    }
  }

  private void replayTarget(String workflowId) throws Exception {
    TestStorageDriver destination = destinationStorage(workflowId);
    TestStorageDriver other =
        destination == firstDestinationStorage ? secondDestinationStorage : firstDestinationStorage;
    int retrievesBeforeReplay = destination.retrieves.get();
    int otherRetrievesBeforeReplay = other.retrieves.get();
    WorkflowReplayer.replayWorkflowExecution(
        rule.getExecutionHistory(workflowId), rule.getWorker());
    if (externalStorageEnabled) {
      assertTrue(
          "Target replay must retrieve the stored workflow and signal inputs",
          destination.retrieves.get() > retrievesBeforeReplay);
      assertEquals(
          "Replay must not retrieve another destination's payloads",
          otherRetrievesBeforeReplay,
          other.retrieves.get());
    }
  }

  private TestStorageDriver destinationStorage(String workflowId) {
    return workflowId.endsWith("-second") ? secondDestinationStorage : firstDestinationStorage;
  }

  private void assertDestinationStorage(String workflowId) {
    if (!externalStorageEnabled) return;
    TestStorageDriver destination = destinationStorage(workflowId);
    assertTrue("Destination driver must store payloads", destination.stores.get() > 0);
    assertTrue("Destination driver must retrieve payloads", destination.retrieves.get() > 0);
    boolean storedStartRequest = false;
    for (io.temporal.payload.storage.StorageDriverTargetInfo target : destination.targets) {
      assertTrue(target instanceof StorageDriverWorkflowInfo);
      StorageDriverWorkflowInfo workflow = (StorageDriverWorkflowInfo) target;
      assertEquals(rule.getWorkflowClient().getOptions().getNamespace(), workflow.getNamespace());
      assertEquals(workflowId, workflow.getId());
      assertEquals("SystemSignalTarget", workflow.getType());
      if (workflow.getRunId() == null) storedStartRequest = true;
    }
    assertTrue("Start-request storage must not be pinned to a run", storedStartRequest);
    for (io.temporal.payload.storage.StorageDriverTargetInfo target : storageDriver.targets) {
      assertFalse(
          "Destination payloads must not use caller storage",
          target instanceof StorageDriverWorkflowInfo
              && workflowId.equals(((StorageDriverWorkflowInfo) target).getId()));
    }
  }

  private void assertStorageUsed() {
    if (externalStorageEnabled) {
      assertTrue("Workflow execution must offload payloads", storageDriver.stores.get() > 0);
      assertTrue("Workflow execution must retrieve payloads", storageDriver.retrieves.get() > 0);
    }
    for (TestStorageDriver driver :
        Arrays.asList(storageDriver, firstDestinationStorage, secondDestinationStorage)) {
      if (!externalStorageEnabled) {
        assertEquals(0, driver.stores.get());
        assertEquals(0, driver.retrieves.get());
      }
      for (Payload stored : driver.storedPayloads())
        assertFalse(
            "The outer system envelope must remain inline",
            SystemNexusPayloads.isSystemPayload(stored));
    }
  }

  private static List<Payload> embeddedPayloads(SignalWithStartWorkflowExecutionRequest request) {
    List<Payload> payloads = new ArrayList<>();
    payloads.addAll(request.getInput().getPayloadsList());
    payloads.addAll(request.getSignalInput().getPayloadsList());
    payloads.addAll(request.getMemo().getFieldsMap().values());
    payloads.add(request.getUserMetadata().getSummary());
    payloads.add(request.getUserMetadata().getDetails());
    return payloads;
  }

  @WorkflowInterface
  public interface ConcurrentCaller {
    @WorkflowMethod
    List<String> run();
  }

  public static class ConcurrentCallerImpl implements ConcurrentCaller {
    @Override
    public List<String> run() {
      List<String> targets =
          Arrays.asList(
              Workflow.getInfo().getWorkflowId() + "-first",
              Workflow.getInfo().getWorkflowId() + "-second");
      List<Promise<Void>> calls = new ArrayList<>();
      for (String id : targets) {
        calls.add(
            Async.procedure(
                () -> {
                  installCallerContext();
                  SignalWithStartWorkflowOptions options =
                      SignalWithStartWorkflowOptions.newBuilder()
                          .setTaskQueue(Workflow.getInfo().getTaskQueue())
                          .setCronSchedule("")
                          .setWorkflowIdConflictPolicy(
                              WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING)
                          .setMemo(Collections.singletonMap("memo", "memo-value"))
                          .setStaticSummary("summary")
                          .setStaticDetails("details")
                          .build();
                  Target target = Workflow.newExternalWorkflowStub(Target.class, id);
                  Workflow.signalWithStartWorkflow(
                      target::run,
                      "start",
                      (String) null,
                      "extra",
                      target::notifySignal,
                      "first",
                      options);
                  Workflow.signalWithStartWorkflow(
                      "SystemSignalTarget",
                      new Object[] {"ignored", null, "extra"},
                      "notifySignal",
                      new Object[] {"second"},
                      options.toBuilder().setWorkflowId(id).build());
                }));
      }
      Promise.allOf(calls).get();
      return targets;
    }
  }

  private static void installCallerContext() {
    LEGACY.setCurrentContext("legacy-context");
    ENCODED.setCurrentContext("encoded-context");
  }

  private static final class TestContextPropagator implements ContextPropagator {
    private final String name;
    private final boolean encoded;
    private final ThreadLocal<String> current = new ThreadLocal<>();

    private TestContextPropagator(String name, boolean encoded) {
      this.name = name;
      this.encoded = encoded;
    }

    @Override
    public String getName() {
      return name;
    }

    @Override
    public boolean encodeHeaders() {
      return encoded;
    }

    @Override
    public Map<String, Payload> serializeContext(Object context) {
      return context == null
          ? Collections.emptyMap()
          : Collections.singletonMap(
              name, DefaultDataConverter.STANDARD_INSTANCE.toPayload(context).get());
    }

    @Override
    public Object deserializeContext(Map<String, Payload> context) {
      Payload payload = context.get(name);
      if (payload == null) return null;
      assertFalse(
          "Propagator must receive its decoded header",
          payload.containsMetadata(DestinationCodec.KEY));
      return DefaultDataConverter.STANDARD_INSTANCE.fromPayload(
          payload, String.class, String.class);
    }

    @Override
    public Object getCurrentContext() {
      return current.get();
    }

    @Override
    public void setCurrentContext(Object context) {
      current.set((String) context);
    }
  }

  private static final class DestinationCodec implements PayloadCodec {
    static final String KEY = "test-destination";
    private static final ByteString BATCH_ENCODING = ByteString.copyFromUtf8("test/batch");
    private final String destination;
    private final boolean packBatches;

    DestinationCodec(String destination, boolean packBatches) {
      this.destination = destination;
      this.packBatches = packBatches;
    }

    @Nonnull
    @Override
    public PayloadCodec withContext(@Nonnull SerializationContext context) {
      if (!(context instanceof WorkflowSerializationContext)) return this;
      WorkflowSerializationContext workflow = (WorkflowSerializationContext) context;
      return new DestinationCodec(
          workflow.getNamespace() + "/" + workflow.getWorkflowId(), packBatches);
    }

    @Nonnull
    @Override
    public List<Payload> encode(@Nonnull List<Payload> payloads) {
      List<Payload> encoded =
          payloads.stream()
              .map(
                  payload -> {
                    rejectEnvelope(payload);
                    assertFalse("Payload encoded twice", payload.containsMetadata(KEY));
                    return destination == null
                        ? payload
                        : payload.toBuilder()
                            .putMetadata(KEY, ByteString.copyFromUtf8(destination))
                            .build();
                  })
              .collect(Collectors.toList());
      if (!packBatches || encoded.size() <= 1) return encoded;
      Payload.Builder batch =
          Payload.newBuilder()
              .putMetadata("encoding", BATCH_ENCODING)
              .setData(Payloads.newBuilder().addAllPayloads(encoded).build().toByteString());
      if (destination != null) batch.putMetadata(KEY, ByteString.copyFromUtf8(destination));
      return Collections.singletonList(batch.build());
    }

    @Nonnull
    @Override
    public List<Payload> decode(@Nonnull List<Payload> payloads) {
      if (payloads.size() == 1
          && BATCH_ENCODING.equals(payloads.get(0).getMetadataMap().get("encoding"))) {
        try {
          payloads = Payloads.parseFrom(payloads.get(0).getData()).getPayloadsList();
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
          throw new IllegalArgumentException("Invalid batch payload", e);
        }
      }
      return payloads.stream()
          .map(
              payload -> {
                rejectEnvelope(payload);
                if (!payload.containsMetadata(KEY)) return payload;
                assertEquals(destination, payload.getMetadataOrThrow(KEY).toStringUtf8());
                return payload.toBuilder().removeMetadata(KEY).build();
              })
          .collect(Collectors.toList());
    }

    private static void rejectEnvelope(Payload payload) {
      assertFalse(
          "System envelope passed to the user codec", SystemNexusPayloads.isSystemPayload(payload));
      ByteString type = payload.getMetadataMap().get("messageType");
      assertFalse(
          "Unmarked system response passed to the user codec",
          type != null
              && type.toStringUtf8()
                  .startsWith("temporal.api.workflowservice.v1.SignalWithStartWorkflowExecution"));
    }
  }

  @WorkflowInterface
  public interface Target {
    @WorkflowMethod(name = "SystemSignalTarget")
    @io.temporal.common.MethodRetry(initialIntervalSeconds = 1, maximumAttempts = 3)
    @io.temporal.common.CronSchedule("0 * * * *")
    String run(String initial, String nullable, String extra);

    @SignalMethod
    void notifySignal(String value);
  }

  public static class TargetImpl implements Target {
    private final java.util.List<String> signals = new java.util.ArrayList<>();

    @Override
    public String run(String initial, String nullable, String extra) {
      assertNull(nullable);
      assertEquals("extra", extra);
      assertEquals("legacy-context", LEGACY.getCurrentContext());
      assertEquals("encoded-context", ENCODED.getCurrentContext());
      Workflow.await(() -> signals.size() == 2);
      return initial + ":" + String.join(":", signals);
    }

    @Override
    public void notifySignal(String value) {
      assertEquals("legacy-context", LEGACY.getCurrentContext());
      assertEquals("encoded-context", ENCODED.getCurrentContext());
      signals.add(value);
    }
  }

  @WorkflowInterface
  public interface Caller {
    @WorkflowMethod
    String run();
  }

  public static class CallerImpl implements Caller {
    @Override
    public String run() {
      installCallerContext();
      String id = Workflow.getInfo().getWorkflowId() + "-target";
      SignalWithStartWorkflowOptions options =
          SignalWithStartWorkflowOptions.newBuilder()
              .setCronSchedule("")
              .setWorkflowIdConflictPolicy(
                  WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING)
              .build();
      Target target = Workflow.newExternalWorkflowStub(Target.class, id);
      ExternalWorkflowStub external =
          Workflow.signalWithStartWorkflow(
              target::run, "start", (String) null, "extra", target::notifySignal, "first", options);
      assertEquals(id, external.getExecution().getWorkflowId());
      Workflow.signalWithStartWorkflow(
          "SystemSignalTarget",
          new Object[] {"ignored", null, "extra"},
          "notifySignal",
          new Object[] {"second"},
          options.toBuilder().setWorkflowId(id).build());
      return id;
    }
  }
}
