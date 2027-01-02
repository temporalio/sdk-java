package io.temporal.workflow.nexus;

import static org.junit.Assume.assumeTrue;

import io.nexusrpc.OperationException;
import io.nexusrpc.handler.HandlerException;
import io.nexusrpc.handler.OperationHandler;
import io.nexusrpc.handler.OperationImpl;
import io.nexusrpc.handler.ServiceImpl;
import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import io.temporal.api.nexus.v1.Endpoint;
import io.temporal.client.NexusOperationFailedException;
import io.temporal.client.StartActivityOptions;
import io.temporal.client.StartNexusOperationOptions;
import io.temporal.client.UntypedNexusOperationHandle;
import io.temporal.client.UntypedNexusServiceClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.CanceledFailure;
import io.temporal.failure.NexusOperationFailure;
import io.temporal.failure.TemporalFailure;
import io.temporal.nexus.Nexus;
import io.temporal.nexus.TemporalOperationHandler;
import io.temporal.testing.CloudTestExclusion.RequiresCloudProvisioning;
import io.temporal.testing.CloudTestExclusionNote;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.*;
import io.temporal.workflow.shared.TestNexusServices;
import io.temporal.workflow.shared.TestWorkflows.TestWorkflow1;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/**
 * Verifies that the original error message of a failed activity-backed Nexus operation reaches the
 * caller, for both activity failures and failures raised by the operation handler. {@link
 * NexusFailureOldFormatTest} also runs these tests with the old Nexus failure format.
 */
@CloudTestExclusionNote("Cloud CI does not provision the Nexus endpoint required by this test.")
@Category(RequiresCloudProvisioning.class)
public class ActivityOperationFailureMessageTest {
  private static final String ACTIVITY_APPLICATION_FAILURE = "activity-application-failure";
  private static final String OPERATION_FAILURE = "operation-failure";
  private static final String OPERATION_CANCELED = "operation-canceled";
  private static final String HANDLER_FAILURE = "handler-failure";
  private static final String HANDLER_APPLICATION_FAILURE = "handler-application-failure";

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(TestNexus.class)
          .setActivityImplementations(new TestActivityImpl())
          .setNexusServiceImplementation(new TestNexusServiceImpl())
          .build();

  @Test
  public void activityApplicationFailureMessageIsPreserved() {
    // The in-process test server does not implement the StartActivityExecution RPC.
    assumeTrue(SDKTestWorkflowRule.useExternalService);
    NexusOperationFailure failure = executeFailingOperation(ACTIVITY_APPLICATION_FAILURE);
    ApplicationFailure applicationFailure = findCause(failure, ApplicationFailure.class);
    Assert.assertEquals("ActivityFailureType", applicationFailure.getType());
    Assert.assertEquals(
        messageFor(ACTIVITY_APPLICATION_FAILURE), applicationFailure.getOriginalMessage());
  }

  @Test
  public void activityApplicationFailureMessageIsPreservedForStandaloneCaller() {
    assumeTrue(SDKTestWorkflowRule.useExternalService);
    Endpoint endpoint = testWorkflowRule.getNexusEndpoint();
    UntypedNexusServiceClient serviceClient =
        testWorkflowRule
            .getNexusClient()
            .newUntypedNexusServiceClient(
                endpoint.getSpec().getName(),
                TestNexusServices.TestNexusService1.class.getSimpleName());
    UntypedNexusOperationHandle handle =
        serviceClient.start(
            "operation",
            StartNexusOperationOptions.newBuilder()
                .setId(UUID.randomUUID().toString())
                .setScheduleToCloseTimeout(Duration.ofSeconds(30))
                .build(),
            ACTIVITY_APPLICATION_FAILURE);
    NexusOperationFailedException exception =
        Assert.assertThrows(
            NexusOperationFailedException.class, () -> handle.getResult(String.class));
    ApplicationFailure applicationFailure = findCause(exception, ApplicationFailure.class);
    Assert.assertEquals("ActivityFailureType", applicationFailure.getType());
    Assert.assertEquals(
        messageFor(ACTIVITY_APPLICATION_FAILURE), applicationFailure.getOriginalMessage());
  }

  @Test
  public void operationFailureMessageIsPreserved() {
    NexusOperationFailure failure = executeFailingOperation(OPERATION_FAILURE);
    assertMessageInChain(failure, messageFor(OPERATION_FAILURE));
    Assert.assertEquals("OperationError", findCause(failure, ApplicationFailure.class).getType());
  }

  @Test
  public void operationCanceledMessageIsPreserved() {
    NexusOperationFailure failure = executeFailingOperation(OPERATION_CANCELED);
    findCause(failure, CanceledFailure.class);
    assertMessageInChain(failure, messageFor(OPERATION_CANCELED));
  }

  @Test
  public void handlerFailureMessageIsPreserved() {
    NexusOperationFailure failure = executeFailingOperation(HANDLER_FAILURE);
    HandlerException handlerException = findCause(failure, HandlerException.class);
    Assert.assertEquals(HandlerException.ErrorType.BAD_REQUEST, handlerException.getErrorType());
    assertMessageInChain(failure, messageFor(HANDLER_FAILURE));
  }

  @Test
  public void handlerApplicationFailureMessageIsPreserved() {
    NexusOperationFailure failure = executeFailingOperation(HANDLER_APPLICATION_FAILURE);
    HandlerException handlerException = findCause(failure, HandlerException.class);
    Assert.assertEquals(HandlerException.ErrorType.INTERNAL, handlerException.getErrorType());
    assertMessageInChain(failure, messageFor(HANDLER_APPLICATION_FAILURE));
  }

  private NexusOperationFailure executeFailingOperation(String testCase) {
    TestWorkflow1 workflowStub =
        testWorkflowRule.newWorkflowStubTimeoutOptions(TestWorkflow1.class);
    WorkflowFailedException exception =
        Assert.assertThrows(WorkflowFailedException.class, () -> workflowStub.execute(testCase));
    Assert.assertTrue(exception.getCause() instanceof NexusOperationFailure);
    return (NexusOperationFailure) exception.getCause();
  }

  private static String messageFor(String testCase) {
    return testCase + " message";
  }

  private static <T extends Throwable> T findCause(Throwable throwable, Class<T> type) {
    for (Throwable t = throwable; t != null; t = t.getCause()) {
      if (type.isInstance(t)) {
        return type.cast(t);
      }
    }
    throw new AssertionError("No " + type.getSimpleName() + " in cause chain of " + throwable);
  }

  private static void assertMessageInChain(Throwable throwable, String expectedMessage) {
    List<String> messages = new ArrayList<>();
    for (Throwable t = throwable; t != null; t = t.getCause()) {
      String message =
          t instanceof TemporalFailure
              ? ((TemporalFailure) t).getOriginalMessage()
              : t.getMessage();
      if (message != null && message.contains(expectedMessage)) {
        return;
      }
      messages.add(message);
    }
    Assert.fail("Expected '" + expectedMessage + "' in cause chain messages " + messages);
  }

  @ActivityInterface
  public interface TestActivity {
    @ActivityMethod
    String process(String input);
  }

  public static class TestActivityImpl implements TestActivity {
    @Override
    public String process(String input) {
      throw ApplicationFailure.newNonRetryableFailure(messageFor(input), "ActivityFailureType");
    }
  }

  public static class TestNexus implements TestWorkflow1 {
    @Override
    public String execute(String testCase) {
      NexusOperationOptions options =
          NexusOperationOptions.newBuilder()
              .setScheduleToCloseTimeout(Duration.ofSeconds(30))
              .build();
      NexusServiceOptions serviceOptions =
          NexusServiceOptions.newBuilder().setOperationOptions(options).build();
      TestNexusServices.TestNexusService1 serviceStub =
          Workflow.newNexusServiceStub(TestNexusServices.TestNexusService1.class, serviceOptions);
      return serviceStub.operation(testCase);
    }
  }

  @ServiceImpl(service = TestNexusServices.TestNexusService1.class)
  public class TestNexusServiceImpl {
    @OperationImpl
    public OperationHandler<String, String> operation() {
      return TemporalOperationHandler.create(
          (client, testCase) -> {
            switch (testCase) {
              case OPERATION_FAILURE:
                throw OperationException.failed(messageFor(testCase));
              case OPERATION_CANCELED:
                throw OperationException.canceled(messageFor(testCase));
              case HANDLER_FAILURE:
                throw new HandlerException(
                    HandlerException.ErrorType.BAD_REQUEST, messageFor(testCase), (Throwable) null);
              case HANDLER_APPLICATION_FAILURE:
                throw ApplicationFailure.newNonRetryableFailure(
                    messageFor(testCase), "HandlerFailureType");
              default:
                return client.startActivity(
                    TestActivity.class,
                    TestActivity::process,
                    testCase,
                    StartActivityOptions.newBuilder()
                        .setId("act-" + Nexus.getOperationContext().getInfo().getRequestId())
                        .setStartToCloseTimeout(Duration.ofSeconds(10))
                        .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(1).build())
                        .build());
            }
          });
    }
  }
}
