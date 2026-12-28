package io.temporal.workflow;

import io.temporal.api.sdk.v1.WorkflowDefinition;
import io.temporal.api.sdk.v1.WorkflowInteractionDefinition;
import io.temporal.api.sdk.v1.WorkflowMetadata;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.CodecDataConverterTest;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import java.util.Collections;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;

public class WorkflowMetadataTest {

  CodecDataConverterTest.PrefixPayloadCodec prefixPayloadCodec =
      new CodecDataConverterTest.PrefixPayloadCodec();

  DataConverter dataConverter =
      new CodecDataConverter(
          DefaultDataConverter.newDefaultInstance(),
          Collections.singletonList(prefixPayloadCodec),
          true);

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowClientOptions(
              WorkflowClientOptions.newBuilder().setDataConverter(dataConverter).build())
          .setWorkflowTypes(TestWorkflowWithMetadataImpl.class)
          .build();

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testGetMetadata() {
    TestWorkflowWithMetadata workflowStub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(TestWorkflowWithMetadata.class);
    String result = workflowStub.execute("current details");
    Assert.assertEquals("current details", result);
    WorkflowMetadata metadata =
        WorkflowStub.fromTyped(workflowStub)
            .query(WorkflowClient.QUERY_TYPE_WORKFLOW_METADATA, WorkflowMetadata.class);
    Assert.assertEquals("current details", metadata.getCurrentDetails());
    WorkflowDefinition definition = metadata.getDefinition();
    Assert.assertEquals("TestWorkflowWithMetadata", definition.getType());
    // Check query definitions and order
    Assert.assertEquals(5, definition.getQueryDefinitionsCount());
    Assert.assertEquals(
        WorkflowInteractionDefinition.newBuilder()
            .setName(WorkflowClient.QUERY_TYPE_STACK_TRACE)
            .setDescription("Current stack trace")
            .build(),
        definition.getQueryDefinitions(0));
    Assert.assertEquals(
        WorkflowInteractionDefinition.newBuilder()
            .setName(WorkflowClient.QUERY_TYPE_WORKFLOW_METADATA)
            .setDescription("Metadata about the workflow")
            .build(),
        definition.getQueryDefinitions(1));
    Assert.assertEquals(
        WorkflowInteractionDefinition.newBuilder().setDescription("Dynamic query handler").build(),
        definition.getQueryDefinitions(2));
    Assert.assertEquals(
        WorkflowInteractionDefinition.newBuilder().setName("query").build(),
        definition.getQueryDefinitions(3));
    Assert.assertEquals(
        WorkflowInteractionDefinition.newBuilder()
            .setName("queryWithDescription")
            .setDescription("queryWithDescription description")
            .build(),
        definition.getQueryDefinitions(4));
    // Check signal definitions and order
    Assert.assertEquals(3, definition.getSignalDefinitionsCount());
    Assert.assertEquals(
        WorkflowInteractionDefinition.newBuilder().setDescription("Dynamic signal handler").build(),
        definition.getSignalDefinitions(0));
    Assert.assertEquals(
        WorkflowInteractionDefinition.newBuilder().setName("signal").build(),
        definition.getSignalDefinitions(1));
    Assert.assertEquals(
        WorkflowInteractionDefinition.newBuilder()
            .setName("signalWithDescription")
            .setDescription("signalWithDescription description")
            .build(),
        definition.getSignalDefinitions(2));
    // Check update definitions and order
    Assert.assertEquals(3, definition.getUpdateDefinitionsCount());
    Assert.assertEquals(
        WorkflowInteractionDefinition.newBuilder().setDescription("Dynamic update handler").build(),
        definition.getUpdateDefinitions(0));
    Assert.assertEquals(
        WorkflowInteractionDefinition.newBuilder().setName("update").build(),
        definition.getUpdateDefinitions(1));
    Assert.assertEquals(
        WorkflowInteractionDefinition.newBuilder()
            .setName("updateWithDescription")
            .setDescription("updateWithDescription description")
            .build(),
        definition.getUpdateDefinitions(2));
  }

  @WorkflowInterface
  public interface TestWorkflowWithMetadata {
    @WorkflowMethod
    String execute(String arg);

    @SignalMethod
    void signal(String value);

    @QueryMethod
    String query();

    @UpdateMethod
    void update(String value);

    @SignalMethod(description = "signalWithDescription description")
    void signalWithDescription(String value);

    @QueryMethod(description = "queryWithDescription description")
    String queryWithDescription();

    @UpdateMethod(description = "updateWithDescription description")
    void updateWithDescription(String value);
  }

  public static class TestWorkflowWithMetadataImpl implements TestWorkflowWithMetadata {

    @Override
    public String execute(String details) {
      Workflow.setCurrentDetails(details);
      Workflow.registerListener((DynamicSignalHandler) (signalName, encodedArgs) -> {});
      Workflow.registerListener((DynamicQueryHandler) (queryType, encodedArgs) -> null);
      Workflow.registerListener((DynamicUpdateHandler) (updateType, encodedArgs) -> null);
      return Workflow.getCurrentDetails();
    }

    @Override
    public void signal(String value) {}

    @Override
    public String query() {
      return null;
    }

    @Override
    public void update(String value) {}

    @Override
    public void signalWithDescription(String value) {}

    @Override
    public String queryWithDescription() {
      return null;
    }

    @Override
    public void updateWithDescription(String value) {}
  }


  public static class HistoryReplayFactory implements io.temporal.testing.internal.history.ReplayFactory {
    @Override public Session create() {
      return io.temporal.testing.internal.history.ReplaySessions.withConfiguration(
          WorkflowClientOptions.newBuilder().setNamespace("UnitTest").setDataConverter(
              new CodecDataConverter(DefaultDataConverter.newDefaultInstance(),
                  Collections.singletonList(new CodecDataConverterTest.PrefixPayloadCodec()), true)).build(),
          io.temporal.worker.WorkerFactoryOptions.getDefaultInstance(),
          io.temporal.worker.WorkerOptions.getDefaultInstance(),
          io.temporal.worker.WorkflowImplementationOptions.getDefaultInstance(), TestWorkflowWithMetadataImpl.class);
    }
  }
}
