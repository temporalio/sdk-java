package io.temporal.functional.serialization;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeFalse;
import static org.junit.Assume.assumeTrue;

import com.google.common.collect.ImmutableMap;
import com.google.protobuf.ByteString;
import io.temporal.activity.*;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.EventType;
import io.temporal.client.*;
import io.temporal.common.context.ContextPropagator;
import io.temporal.common.converter.*;
import io.temporal.failure.CanceledFailure;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.codec.PayloadCodecException;
import io.temporal.payload.context.ActivitySerializationContext;
import io.temporal.payload.context.HasWorkflowSerializationContext;
import io.temporal.payload.context.SerializationContext;
import io.temporal.testing.CloudTestExclusion.RequiresLocalServer;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestOptions;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.*;
import io.temporal.workflow.shared.TestWorkflowWithCronScheduleImpl;
import io.temporal.workflow.shared.TestWorkflows;
import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.junit.rules.TestName;

/**
 * This test emulates a scenario when users may be using WorkflowId in their encoding to sign every
 * payload to be used for a specific workflow only to prevent a "payload replay" (had nothing to do
 * with Temporal Replay) attack. For this scenario it's important that every entity during its
 * serialization and deserialization gets the same SerializationContext, otherwise such signing will
 * explode on decoding.
 */
public class WorkflowIdSignedPayloadsTest {
  private static final String MEMO_KEY = "testKey";
  private static final String MEMO_VALUE = "testValue";
  private static final Map<String, Object> MEMO = ImmutableMap.of(MEMO_KEY, MEMO_VALUE);
  private final SimpleActivity heartbeatingActivity = new HeartbeatingIfNotLocalActivityImpl();
  private final ManualCompletionActivity manualCompletionActivity =
      new ManualCompletionActivityImpl();

  private static final DataConverter codecDataConverter =
      new CodecDataConverter(
          DefaultDataConverter.STANDARD_INSTANCE,
          Collections.singletonList(new PayloadEncoderWithWorkflowIdSignature()),
          true);

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(
              SimpleWorkflowWithAnActivity.class,
              TestWorkflowWithCronScheduleImpl.class,
              DynamicWorkflowImpl.class,
              WorkflowWithQuery.class)
          .setWorkflowClientOptions(
              WorkflowClientOptions.newBuilder()
                  .setDataConverter(codecDataConverter)
                  .setContextPropagators(Collections.singletonList(new HeaderContext()))
                  .build())
          .setActivityImplementations(
              heartbeatingActivity, manualCompletionActivity, new DynamicActivityImpl())
          .build();

  @Rule public TestName testName = new TestName();

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testSimpleWorkflowWithAnActivity() {
    TestWorkflows.TestWorkflow1 workflowStub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(TestWorkflows.TestWorkflow1.class);
    assertEquals("result", workflowStub.execute("input"));
    assertEquals(
        "signed",
        testWorkflowRule
            .getHistoryEvents(
                WorkflowStub.fromTyped(workflowStub).getExecution().getWorkflowId(),
                EventType.EVENT_TYPE_WORKFLOW_EXECUTION_STARTED)
            .get(0)
            .getWorkflowExecutionStartedEventAttributes()
            .getHeader()
            .getFieldsOrThrow("header-context")
            .getMetadataOrThrow(EncodingKeys.METADATA_ENCODING_KEY)
            .toStringUtf8());
  }

  @Test(timeout = 30_000)
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testSimpleWorkflowWithMemo() throws InterruptedException {
    assumeTrue(
        "skipping as test server does not support list", SDKTestWorkflowRule.useExternalService);

    WorkflowOptions options =
        SDKTestOptions.newWorkflowOptionsWithTimeouts(testWorkflowRule.getTaskQueue());
    options = WorkflowOptions.newBuilder(options).setMemo(MEMO).build();
    TestWorkflows.TestWorkflow1 workflowStub =
        testWorkflowRule
            .getWorkflowClient()
            .newWorkflowStub(TestWorkflows.TestWorkflow1.class, options);
    assertEquals("result", workflowStub.execute("input"));
    WorkflowExecution execution = WorkflowStub.fromTyped(workflowStub).getExecution();
    String workflowId = execution.getWorkflowId();
    String runId = execution.getRunId();

    // listWorkflowExecutions is Visibility API
    // Temporal Visibility has latency and is not transactional with the Server API call
    Thread.sleep(4_000);

    List<WorkflowExecutionMetadata> executions =
        testWorkflowRule
            .getWorkflowClient()
            .listExecutions("WorkflowId = '" + workflowId + "' AND " + " RunId = '" + runId + "'")
            .collect(Collectors.toList());
    assertEquals(1, executions.size());
    assertEquals(MEMO_VALUE, executions.get(0).getMemo(MEMO_KEY, String.class));
  }

  @CloudTestExclusionNote("This cron test depends on local test-server time skipping.")
  @Category(RequiresLocalServer.class)
  @Test
  public void testSimpleCronWorkflow() {
    assumeFalse("skipping as test will timeout", SDKTestWorkflowRule.useExternalService);

    WorkflowOptions options =
        SDKTestOptions.newWorkflowOptionsWithTimeouts(testWorkflowRule.getTaskQueue());
    options =
        WorkflowOptions.newBuilder(options)
            .setWorkflowRunTimeout(Duration.ofHours(1))
            .setCronSchedule("0 */6 * * *")
            .build();
    TestWorkflows.TestWorkflowWithCronSchedule workflow =
        testWorkflowRule
            .getWorkflowClient()
            .newWorkflowStub(TestWorkflows.TestWorkflowWithCronSchedule.class, options);

    testWorkflowRule.registerDelayedCallback(
        Duration.ofDays(1), WorkflowStub.fromTyped(workflow)::cancel);
    WorkflowClient.start(workflow::execute, testName.getMethodName());

    try {
      workflow.execute(testName.getMethodName());
      fail("unreachable");
    } catch (WorkflowFailedException e) {
      assertTrue(e.getCause() instanceof CanceledFailure);
    }

    Map<Integer, String> lastCompletionResults =
        TestWorkflowWithCronScheduleImpl.lastCompletionResults.get(testName.getMethodName());
    assertEquals(4, lastCompletionResults.size());
    // Run 3 failed. So on run 4 we get the last completion result from run 2.
    assertEquals("run 2", lastCompletionResults.get(4));
    // The last failure ought to be the one from run 3
    assertTrue(TestWorkflowWithCronScheduleImpl.lastFail.isPresent());
    assertTrue(
        TestWorkflowWithCronScheduleImpl.lastFail.get().getMessage().contains("simulated error"));
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testDynamicWorkflow() {
    WorkflowOptions options =
        SDKTestOptions.newWorkflowOptionsWithTimeouts(testWorkflowRule.getTaskQueue());
    WorkflowStub workflow =
        testWorkflowRule.getWorkflowClient().newUntypedWorkflowStub("workflowFoo", options);
    workflow.start("World");
    assertEquals("Hello World", workflow.getResult(String.class));
  }

  @Test
  public void testWorkflowWithTaskFailure() {
    WorkflowOptions options =
        SDKTestOptions.newWorkflowOptionsWithTimeouts(testWorkflowRule.getTaskQueue());
    TestWorkflows.TestWorkflowReturnString workflow =
        testWorkflowRule
            .getWorkflowClient()
            .newWorkflowStub(TestWorkflows.TestWorkflowReturnString.class, options);
    assertEquals("Hello World", workflow.execute());
    // Test that the task failure is recorded in the history
    // if the serialization fails the workflow task will timeout.
    assertEquals(
        1,
        testWorkflowRule
            .getHistoryEvents(
                WorkflowStub.fromTyped(workflow).getExecution().getWorkflowId(),
                EventType.EVENT_TYPE_WORKFLOW_TASK_FAILED)
            .size());
  }

  @ActivityInterface
  public interface SimpleActivity {
    @ActivityMethod(name = "simple")
    String execute(String input);
  }

  @ActivityInterface
  public interface ManualCompletionActivity {
    @ActivityMethod(name = "manualCompletion")
    String execute(String input);
  }

  public static class HeartbeatingIfNotLocalActivityImpl implements SimpleActivity {
    @Override
    public String execute(String input) {
      assertEquals("input", input);

      if (!Activity.getExecutionContext().getInfo().isLocal()) {
        Activity.getExecutionContext().heartbeat("heartbeat");
        Optional<String> lastHeartbeat =
            Activity.getExecutionContext().getHeartbeatDetails(String.class);
        assertTrue(lastHeartbeat.isPresent());
        assertEquals("heartbeat", lastHeartbeat.get());
      }

      return "result";
    }
  }

  public static class ManualCompletionActivityImpl implements ManualCompletionActivity {
    @Override
    public String execute(String input) {
      assertEquals("input", input);
      ManualActivityCompletionClient manualActivityCompletionClient =
          Activity.getExecutionContext().useLocalManualCompletion();
      manualActivityCompletionClient.complete("result");
      return null;
    }
  }

  public static class WorkflowWithQuery implements TestWorkflows.TestWorkflowReturnString {
    static AtomicInteger taskRetryCount = new AtomicInteger();

    @Override
    public String execute() {
      if (taskRetryCount.incrementAndGet() == 1) {
        throw new RuntimeException("test");
      }
      return "Hello World";
    }
  }

  public static class SimpleWorkflowWithAnActivity implements TestWorkflows.TestWorkflow1 {

    private final SimpleActivity activity =
        Workflow.newActivityStub(
            SimpleActivity.class,
            ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofSeconds(1)).build());

    private final SimpleActivity activityLocal =
        Workflow.newLocalActivityStub(
            SimpleActivity.class,
            LocalActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofSeconds(1))
                .build());

    private final ManualCompletionActivity manualCompletionActivity =
        Workflow.newActivityStub(
            ManualCompletionActivity.class,
            ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofSeconds(1)).build());

    @Override
    public String execute(String input) {
      assertEquals("input", input);
      // Side Effect
      String sideEffectResult = Workflow.sideEffect(String.class, () -> "sideEffect");
      assertEquals("sideEffect", sideEffectResult);
      // Activity
      String result = activity.execute(input);
      assertEquals("result", result);
      // Local Activity
      result = activityLocal.execute(input);
      assertEquals("result", result);
      // Activity uses ManualCompletionClient to complete
      result = manualCompletionActivity.execute(input);
      assertEquals("result", result);
      // Child Workflow
      if (!Workflow.getInfo().getParentWorkflowId().isPresent()) {
        ChildWorkflowOptions childOptions = ChildWorkflowOptions.newBuilder().setMemo(MEMO).build();
        TestWorkflows.TestWorkflow1 child =
            Workflow.newChildWorkflowStub(TestWorkflows.TestWorkflow1.class, childOptions);
        result = child.execute(input);
        assertEquals("result", result);
      }
      // Memo
      String memoValue = (String) Workflow.getMemo(MEMO_KEY, String.class);
      if (memoValue != null) {
        assertEquals(MEMO_VALUE, memoValue);
      }
      // continueAsNew
      if (!Workflow.getInfo().getContinuedExecutionRunId().isPresent()) {
        ContinueAsNewOptions casOptions = ContinueAsNewOptions.newBuilder().setMemo(MEMO).build();
        Workflow.continueAsNew(casOptions, input);
      }
      return result;
    }
  }

  public static class DynamicWorkflowImpl implements DynamicWorkflow {
    @Override
    public Object execute(EncodedValues args) {
      String input = args.get(0, String.class);
      ActivityStub activity =
          Workflow.newUntypedActivityStub(
              ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofSeconds(10)).build());
      return activity.execute("dynamicActivity", String.class, input);
    }
  }

  public static class DynamicActivityImpl implements DynamicActivity {
    @Override
    public Object execute(EncodedValues args) {
      return "Hello " + args.get(0, String.class);
    }
  }

  private static class HeaderContext implements ContextPropagator {
    private static final Payload VALUE =
        DefaultDataConverter.STANDARD_INSTANCE.toPayload("context").get();

    @Override
    public boolean encodeHeaders() {
      return true;
    }

    @Override
    public String getName() {
      return "header-context";
    }

    @Override
    public Map<String, Payload> serializeContext(Object context) {
      return Collections.singletonMap("header-context", VALUE);
    }

    @Override
    public Object deserializeContext(Map<String, Payload> header) {
      // Cron runs started by the server need not carry the original headers.
      if (header.containsKey("header-context")) {
        assertEquals(VALUE, header.get("header-context"));
      }
      return "context";
    }

    @Override
    public Object getCurrentContext() {
      return "context";
    }

    @Override
    public void setCurrentContext(Object context) {
      assertEquals("context", context);
    }
  }

  private static class PayloadEncoderWithWorkflowIdSignature implements PayloadCodec {
    private final ByteString METADATA_ENCODING = ByteString.copyFromUtf8("signed");

    private final SerializationContext serializationContext;

    public PayloadEncoderWithWorkflowIdSignature() {
      this(null);
    }

    public PayloadEncoderWithWorkflowIdSignature(
        @Nullable SerializationContext serializationContext) {
      this.serializationContext = serializationContext;
    }

    @Nonnull
    @Override
    public List<Payload> encode(@Nonnull List<Payload> payloads) {
      return payloads.stream().map(this::encodePayload).collect(Collectors.toList());
    }

    @Nonnull
    @Override
    public List<Payload> decode(@Nonnull List<Payload> payloads) {
      return payloads.stream().map(this::decodePayload).collect(Collectors.toList());
    }

    @Nonnull
    @Override
    public PayloadCodec withContext(@Nonnull SerializationContext context) {
      return new PayloadEncoderWithWorkflowIdSignature(context);
    }

    private Payload encodePayload(final Payload originalPayload) {
      String activityType = null;

      assertNotNull(
          "everything in this test should go through contextualized codecs", serializationContext);
      String workflowId = ((HasWorkflowSerializationContext) serializationContext).getWorkflowId();
      if (serializationContext instanceof ActivitySerializationContext) {
        activityType = ((ActivitySerializationContext) serializationContext).getActivityType();
      }
      String signature = activityType != null ? workflowId + activityType : workflowId;
      byte[] signatureBytes = signature.getBytes();

      byte[] decodedBytes = originalPayload.toByteArray();
      byte[] encodedBytes = new byte[decodedBytes.length + signatureBytes.length];
      System.arraycopy(decodedBytes, 0, encodedBytes, 0, decodedBytes.length);
      System.arraycopy(signatureBytes, 0, encodedBytes, decodedBytes.length, signatureBytes.length);

      return Payload.newBuilder()
          .putMetadata(EncodingKeys.METADATA_ENCODING_KEY, METADATA_ENCODING)
          .setData(ByteString.copyFrom(encodedBytes))
          .build();
    }

    private Payload decodePayload(final Payload originalPayload) {
      if (METADATA_ENCODING.equals(
          originalPayload.getMetadataOrDefault(EncodingKeys.METADATA_ENCODING_KEY, null))) {
        String activityType = null;

        assertNotNull(
            "everything in this test should go through contextualized codecs",
            serializationContext);
        String workflowId =
            ((HasWorkflowSerializationContext) serializationContext).getWorkflowId();

        if (serializationContext instanceof ActivitySerializationContext) {
          workflowId = ((ActivitySerializationContext) serializationContext).getWorkflowId();
          activityType = ((ActivitySerializationContext) serializationContext).getActivityType();
        }

        String expectedSignature = activityType != null ? workflowId + activityType : workflowId;
        byte[] expectedSignatureBytes = expectedSignature.getBytes();

        byte[] actualSignatureBytes = new byte[expectedSignatureBytes.length];
        byte[] encodedBytes = originalPayload.getData().toByteArray();
        System.arraycopy(
            encodedBytes,
            encodedBytes.length - actualSignatureBytes.length,
            actualSignatureBytes,
            0,
            actualSignatureBytes.length);
        assertArrayEquals(expectedSignatureBytes, actualSignatureBytes);

        byte[] bytesToDecode =
            Arrays.copyOfRange(encodedBytes, 0, encodedBytes.length - actualSignatureBytes.length);

        try {
          return Payload.parseFrom(bytesToDecode);
        } catch (IOException e) {
          throw new PayloadCodecException(e);
        }
      } else {
        fail("this code path shouldn't appear in this test, we want everything to be signed");
        // This payload is not encoded by this codec
        return originalPayload;
      }
    }
  }


  public static class HistoryReplayFactory implements io.temporal.testing.internal.history.ReplayFactory {
    @Override public Session create() {
      return io.temporal.testing.internal.history.ReplaySessions.withConfiguration(
          WorkflowClientOptions.newBuilder().setNamespace("UnitTest")
              .setDataConverter(codecDataConverter)
              .setContextPropagators(Collections.singletonList(new HeaderContext())).build(),
          io.temporal.worker.WorkerFactoryOptions.getDefaultInstance(),
          io.temporal.worker.WorkerOptions.getDefaultInstance(),
          io.temporal.worker.WorkflowImplementationOptions.getDefaultInstance(),
          SimpleWorkflowWithAnActivity.class, TestWorkflowWithCronScheduleImpl.class,
          DynamicWorkflowImpl.class, WorkflowWithQuery.class);
    }
  }
}
