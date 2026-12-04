package io.temporal.internal.worker;

import static io.temporal.payload.storage.ExternalStorageTestUtils.encodingReferences;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.google.protobuf.Descriptors;
import com.google.protobuf.Message;
import io.nexusrpc.handler.OperationHandler;
import io.nexusrpc.handler.OperationImpl;
import io.nexusrpc.handler.ServiceImpl;
import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import io.temporal.activity.ActivityOptions;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryRequest;
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryResponse;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.internal.payload.storage.ContextKeyedCodec;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.testing.CloudTestExclusion.RequiresCloudProvisioning;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestWorkflowRule;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/**
 * A workflow whose history holds references encoded by a codec that only decodes under the context
 * it encoded with, so the workflow worker only completes it if it decodes each reference with the
 * context of the event that carries it, including after the run is evicted and replayed.
 */
@CloudTestExclusionNote("Cloud CI does not provision the Nexus endpoint required by this test.")
@Category(RequiresCloudProvisioning.class)
public class WorkflowWorkerEncodedReferencesTest {

  private final TestStorageDriver driver = TestStorageDriver.create();
  private final DataConverter converter =
      new CodecDataConverter(
          DefaultDataConverter.STANDARD_INSTANCE,
          Collections.singletonList(new ContextKeyedCodec()));
  // Every payload is offloaded.
  private final ExternalStorage storage =
      encodingReferences(ExternalStorage.newBuilder().setDriver(driver).setPayloadSizeThreshold(0))
          .build();

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(EncodedReferencesWorkflowImpl.class)
          .setActivityImplementations(new EchoImpl())
          .setNexusServiceImplementation(new EchoNexusServiceImpl())
          .setWorkflowClientOptions(
              WorkflowClientOptions.newBuilder()
                  .setDataConverter(converter)
                  .setExternalStorage(storage)
                  .build())
          .build();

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
        "activity:input nexus:input update:u signal:s",
        WorkflowStub.fromTyped(workflow).getResult(String.class));
    assertEquals(
        "the history should hold references encoded in each context",
        new HashSet<>(
            Arrays.asList(
                "workflow:" + namespace() + "/" + workflowId,
                "activity:"
                    + namespace()
                    + "/"
                    + workflowId
                    + "/EncodedReferencesWorkflow/Echo/"
                    + testWorkflowRule.getTaskQueue()
                    + "/false",
                "nexus:"
                    + testWorkflowRule.getNexusEndpoint().getSpec().getName()
                    + "/TestNexusService1/operation")),
        encodedContexts(workflowId));
  }

  private String namespace() {
    return testWorkflowRule.getWorkflowClient().getOptions().getNamespace();
  }

  /** The contexts of the encoded payloads in the history as the server stores it. */
  private Set<String> encodedContexts(String workflowId) {
    GetWorkflowExecutionHistoryResponse response =
        testWorkflowRule
            .getWorkflowServiceStubs()
            .blockingStub()
            .getWorkflowExecutionHistory(
                GetWorkflowExecutionHistoryRequest.newBuilder()
                    .setNamespace(namespace())
                    .setExecution(WorkflowExecution.newBuilder().setWorkflowId(workflowId))
                    .build());
    Set<String> contexts = new HashSet<>();
    collectEncodedContexts(response.getHistory(), contexts);
    return contexts;
  }

  private static void collectEncodedContexts(Message message, Set<String> contexts) {
    if (message instanceof Payload) {
      String context = ContextKeyedCodec.encodedContext((Payload) message);
      if (context != null) {
        contexts.add(context);
      }
      return;
    }
    for (Map.Entry<Descriptors.FieldDescriptor, Object> field : message.getAllFields().entrySet()) {
      if (field.getKey().getJavaType() != Descriptors.FieldDescriptor.JavaType.MESSAGE) {
        continue;
      }
      if (field.getKey().isRepeated()) {
        for (Object value : (List<?>) field.getValue()) {
          collectMessage(value, contexts);
        }
      } else {
        collectEncodedContexts((Message) field.getValue(), contexts);
      }
    }
  }

  private static void collectMessage(Object value, Set<String> contexts) {
    if (value instanceof Message) {
      collectEncodedContexts((Message) value, contexts);
    }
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
    private String progress = "started";
    private String update;
    private String signal;

    @Override
    public String execute(String input) {
      String activityResult =
          Workflow.newActivityStub(
                  Echo.class,
                  ActivityOptions.newBuilder()
                      .setStartToCloseTimeout(Duration.ofSeconds(10))
                      .build())
              .echo(input);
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
