package io.temporal.workflow;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.CodecDataConverterTest;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.failure.TerminatedFailure;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.testing.CloudTestExclusion.NeedsCloudAdaptation;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import java.util.Collections;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/**
 * Termination details are encoded with the workflow data converter. Reading them back has to use
 * that same converter, including a payload codec and external payload storage.
 */
@CloudTestExclusionNote(
    "Cloud envconfig replaces the custom data converter and external storage used by this test.")
@Category(NeedsCloudAdaptation.class)
public class TerminatedWorkflowDetailsTest {

  private static final int THRESHOLD = 64;

  private static final String REASON = "shutdown";

  /** Longer than the storage threshold so the encoded detail is offloaded. */
  private static final String DETAIL = detail();

  private static final TestStorageDriver driver = TestStorageDriver.named("terminate-details");

  private static final DataConverter dataConverter =
      new CodecDataConverter(
          DefaultDataConverter.newDefaultInstance(),
          Collections.singletonList(new CodecDataConverterTest.PrefixPayloadCodec()),
          true);

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(WaitingWorkflowImpl.class)
          .setWorkflowClientOptions(
              WorkflowClientOptions.newBuilder()
                  .setDataConverter(dataConverter)
                  .setExternalStorage(
                      ExternalStorage.newBuilder()
                          .setDriver(driver)
                          .setPayloadSizeThreshold(THRESHOLD)
                          .build())
                  .build())
          .build();

  @Before
  public void resetDriver() {
    driver.reset();
  }

  @Test
  public void getResultExposesTerminationDetails() {
    WorkflowStub stub = start();
    stub.terminate(REASON, DETAIL);

    WorkflowFailedException exception =
        assertThrows(WorkflowFailedException.class, () -> stub.getResult(String.class));
    assertTrue(exception.getCause() instanceof TerminatedFailure);
    TerminatedFailure failure = (TerminatedFailure) exception.getCause();

    assertEquals(REASON, failure.getOriginalMessage());
    assertEquals(DETAIL, failure.getDetails().get(0, String.class));
    assertTrue("the detail must be stored, not left inline", driver.stores.get() > 0);
    assertTrue("getResult must retrieve the stored detail", driver.retrieves.get() > 0);
    assertTrue("the stored payload must be the termination detail", driver.stored(DETAIL));
  }

  @Test
  public void getResultHasNoDetailsWhenTerminateOmitsThem() {
    WorkflowStub stub = start();
    stub.terminate(REASON);

    WorkflowFailedException exception =
        assertThrows(WorkflowFailedException.class, () -> stub.getResult(String.class));
    assertTrue(exception.getCause() instanceof TerminatedFailure);
    TerminatedFailure failure = (TerminatedFailure) exception.getCause();

    assertEquals(REASON, failure.getOriginalMessage());
    assertEquals(0, failure.getDetails().getSize());
  }

  private WorkflowStub start() {
    WaitingWorkflow workflow =
        testWorkflowRule
            .getWorkflowClient()
            .newWorkflowStub(
                WaitingWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(testWorkflowRule.getTaskQueue()).build());
    WorkflowClient.start(workflow::execute);
    return WorkflowStub.fromTyped(workflow);
  }

  private static String detail() {
    StringBuilder detail = new StringBuilder("ticket-42-");
    for (int i = 0; i < 180; i++) {
      detail.append('x');
    }
    return detail.toString();
  }

  @WorkflowInterface
  public interface WaitingWorkflow {
    @WorkflowMethod
    String execute();
  }

  public static class WaitingWorkflowImpl implements WaitingWorkflow {
    @Override
    public String execute() {
      Workflow.await(() -> false);
      return "done";
    }
  }
}
