package io.temporal.workflow.cancellationTests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.google.protobuf.ByteString;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowStub;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.CanceledFailure;
import io.temporal.failure.ChildWorkflowFailure;
import io.temporal.payload.codec.PayloadCodec;
import io.temporal.payload.codec.PayloadCodecException;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.Async;
import io.temporal.workflow.CancellationScope;
import io.temporal.workflow.ChildWorkflowCancellationType;
import io.temporal.workflow.ChildWorkflowOptions;
import io.temporal.workflow.Promise;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import io.temporal.workflow.shared.TestWorkflows.TestWorkflowReturnString;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import javax.annotation.Nonnull;
import org.junit.Rule;
import org.junit.Test;

/**
 * Tests that a workflow which completes as cancelled can attach details to the cancellation. The
 * payloads go through a codec that marks them, so details that are encoded twice can't be read.
 */
public class WorkflowCancelWithDetailsTest {

  private static final String DETAILS = "cancel-details";

  private static final String RETHROW_CANCELLATION = "rethrow-cancellation";
  private static final String FAIL_WITH_CHILD_FAILURE = "fail-with-child-failure";
  private static final String CHILD_WITHOUT_DETAILS = "child-without-details";

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setUseTimeskipping(false)
          .setWorkflowClientOptions(
              WorkflowClientOptions.newBuilder()
                  .setDataConverter(
                      new CodecDataConverter(
                          DefaultDataConverter.newDefaultInstance(),
                          Collections.singletonList(new PrefixPayloadCodec())))
                  .build())
          .setWorkflowTypes(
              DetailsOnCancelWorkflowImpl.class,
              PlainCancelWorkflowImpl.class,
              ParentWorkflowImpl.class,
              CancelChildWorkflowImpl.class,
              GrandparentWorkflowImpl.class)
          .build();

  @Test
  public void testCancelDetailsReachClient() {
    DetailsOnCancelWorkflow workflow =
        testWorkflowRule.newWorkflowStub(DetailsOnCancelWorkflow.class);
    WorkflowStub stub = WorkflowStub.fromTyped(workflow);
    stub.start();
    stub.cancel();

    WorkflowFailedException exception =
        assertThrows(WorkflowFailedException.class, () -> stub.getResult(String.class));
    assertEquals(CanceledFailure.class, exception.getCause().getClass());

    Payloads details =
        canceledEvent(stub).getWorkflowExecutionCanceledEventAttributes().getDetails();
    assertEquals("The canceled event should carry the details", 1, details.getPayloadsCount());
    assertEncodedOnce(details.getPayloads(0));

    CanceledFailure failure = (CanceledFailure) exception.getCause();
    assertEquals(DETAILS, failure.getDetails().get(String.class));
  }

  @Test
  public void testCancelWithoutDetailsSendsNoDetails() {
    PlainCancelWorkflow workflow = testWorkflowRule.newWorkflowStub(PlainCancelWorkflow.class);
    WorkflowStub stub = WorkflowStub.fromTyped(workflow);
    stub.start();
    stub.cancel();

    WorkflowFailedException exception =
        assertThrows(WorkflowFailedException.class, () -> stub.getResult(String.class));
    assertEquals(CanceledFailure.class, exception.getCause().getClass());
    assertEquals(
        "A cancellation without details should not send any",
        0,
        canceledEvent(stub)
            .getWorkflowExecutionCanceledEventAttributes()
            .getDetails()
            .getPayloadsCount());
  }

  @Test
  public void testCancelDetailsReachParent() {
    TestWorkflowReturnString parent =
        testWorkflowRule.newWorkflowStub(TestWorkflowReturnString.class);
    assertEquals(DETAILS, parent.execute());
  }

  @Test
  public void testChildCanceledWithoutDetails() {
    ParentWorkflow parent = testWorkflowRule.newWorkflowStub(ParentWorkflow.class);
    assertEquals("no details", parent.execute(CHILD_WITHOUT_DETAILS));
  }

  @Test
  public void testRethrownChildCancellationDetailsReachClient() throws InterruptedException {
    ParentWorkflow parent = testWorkflowRule.newWorkflowStub(ParentWorkflow.class);
    WorkflowStub stub = WorkflowStub.fromTyped(parent);
    stub.start(RETHROW_CANCELLATION);
    waitForChildStarted(stub.getExecution().getWorkflowId());
    stub.cancel();

    WorkflowFailedException exception =
        assertThrows(WorkflowFailedException.class, () -> stub.getResult(String.class));
    assertEquals(CanceledFailure.class, exception.getCause().getClass());
    assertEncodedOnce(
        canceledEvent(stub)
            .getWorkflowExecutionCanceledEventAttributes()
            .getDetails()
            .getPayloads(0));
    CanceledFailure failure = (CanceledFailure) exception.getCause();
    assertEquals(DETAILS, failure.getDetails().get(String.class));
  }

  @Test
  public void testRethrownChildCancellationDetailsReachGrandparent() {
    GrandparentWorkflow grandparent = testWorkflowRule.newWorkflowStub(GrandparentWorkflow.class);
    // The grandparent cancels the parent, which rethrows its child's cancellation.
    grandparent.execute(RETHROW_CANCELLATION);
  }

  @Test
  public void testChildCancellationDetailsReachClientThroughFailedParent() {
    ParentWorkflow parent = testWorkflowRule.newWorkflowStub(ParentWorkflow.class);
    WorkflowFailedException exception =
        assertThrows(WorkflowFailedException.class, () -> parent.execute(FAIL_WITH_CHILD_FAILURE));

    assertEquals(ChildWorkflowFailure.class, exception.getCause().getClass());
    Throwable cause = exception.getCause().getCause();
    assertEquals(CanceledFailure.class, cause.getClass());
    assertEquals(DETAILS, ((CanceledFailure) cause).getDetails().get(String.class));
  }

  /** Waits for the workflow to start its child, so that canceling it cancels the child. */
  private void waitForChildStarted(String workflowId) throws InterruptedException {
    while (testWorkflowRule
        .getHistoryEvents(workflowId, EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_STARTED)
        .isEmpty()) {
      Thread.sleep(50);
    }
  }

  private HistoryEvent canceledEvent(WorkflowStub stub) {
    return testWorkflowRule.getHistoryEvent(
        stub.getExecution().getWorkflowId(), EventType.EVENT_TYPE_WORKFLOW_EXECUTION_CANCELED);
  }

  private static void assertEncodedOnce(Payload payload) {
    ByteString data = payload.getData();
    assertTrue("The details should be encoded", data.startsWith(PrefixPayloadCodec.PREFIX));
    assertFalse(
        "The details should be encoded only once",
        data.substring(PrefixPayloadCodec.PREFIX.size()).startsWith(PrefixPayloadCodec.PREFIX));
  }

  /** Starts a child of the given type, cancels it once it has started, and returns its failure. */
  private static ChildWorkflowFailure cancelChild(Class<? extends ChildWorkflow> childType) {
    ChildWorkflow child =
        Workflow.newChildWorkflowStub(
            childType,
            ChildWorkflowOptions.newBuilder()
                .setCancellationType(ChildWorkflowCancellationType.WAIT_CANCELLATION_COMPLETED)
                .build());
    AtomicReference<Promise<String>> result = new AtomicReference<>();
    CancellationScope scope =
        Workflow.newCancellationScope(() -> result.set(Async.function(child::execute)));
    scope.run();
    Workflow.getWorkflowExecution(child).get();
    scope.cancel();
    try {
      result.get().get();
    } catch (ChildWorkflowFailure e) {
      return e;
    }
    throw new IllegalStateException("The child completed instead of being canceled");
  }

  private static String readDetails(CanceledFailure canceled) {
    if (canceled.getDetails().getSize() == 0) {
      return "no details";
    }
    try {
      return canceled.getDetails().get(String.class);
    } catch (RuntimeException readFailure) {
      // Reported as a result so the test fails on an assertion instead of a stuck task.
      return "details unreadable: " + readFailure;
    }
  }

  public interface ChildWorkflow {
    @WorkflowMethod
    String execute();
  }

  @WorkflowInterface
  public interface DetailsOnCancelWorkflow extends ChildWorkflow {}

  public static class DetailsOnCancelWorkflowImpl implements DetailsOnCancelWorkflow {
    @Override
    public String execute() {
      try {
        Workflow.await(() -> false);
      } catch (CanceledFailure e) {
        throw new CanceledFailure("canceled with details", DETAILS);
      }
      return "not canceled";
    }
  }

  @WorkflowInterface
  public interface PlainCancelWorkflow extends ChildWorkflow {}

  public static class PlainCancelWorkflowImpl implements PlainCancelWorkflow {
    @Override
    public String execute() {
      Workflow.await(() -> false);
      return "not canceled";
    }
  }

  @WorkflowInterface
  public interface ParentWorkflow {
    @WorkflowMethod
    String execute(String mode);
  }

  public static class ParentWorkflowImpl implements ParentWorkflow {
    @Override
    public String execute(String mode) {
      switch (mode) {
        case RETHROW_CANCELLATION:
          {
            // The child is canceled when this workflow is, and its cancellation is rethrown.
            DetailsOnCancelWorkflow child =
                Workflow.newChildWorkflowStub(
                    DetailsOnCancelWorkflow.class,
                    ChildWorkflowOptions.newBuilder()
                        .setCancellationType(
                            ChildWorkflowCancellationType.WAIT_CANCELLATION_COMPLETED)
                        .build());
            Promise<String> result = Async.function(child::execute);
            Workflow.getWorkflowExecution(child).get();
            String parentId =
                Workflow.getInfo().getParentWorkflowId().isPresent()
                    ? Workflow.getInfo().getParentWorkflowId().get()
                    : null;
            if (parentId != null) {
              Workflow.newExternalWorkflowStub(GrandparentWorkflow.class, parentId).childStarted();
            }
            try {
              return result.get();
            } catch (ChildWorkflowFailure e) {
              throw (CanceledFailure) e.getCause();
            }
          }
        case FAIL_WITH_CHILD_FAILURE:
          throw cancelChild(DetailsOnCancelWorkflow.class);
        case CHILD_WITHOUT_DETAILS:
          {
            CanceledFailure canceled =
                (CanceledFailure) cancelChild(PlainCancelWorkflow.class).getCause();
            int size = canceled.getDetails().getSize();
            return size == 0 ? "no details" : size + " details";
          }
        default:
          throw new IllegalArgumentException(mode);
      }
    }
  }

  public static class CancelChildWorkflowImpl implements TestWorkflowReturnString {
    @Override
    public String execute() {
      ChildWorkflowFailure e = cancelChild(DetailsOnCancelWorkflow.class);
      if (!(e.getCause() instanceof CanceledFailure)) {
        return "unexpected cause: " + e.getCause();
      }
      return readDetails((CanceledFailure) e.getCause());
    }
  }

  @WorkflowInterface
  public interface GrandparentWorkflow {
    @WorkflowMethod
    void execute(String mode);

    @SignalMethod
    void childStarted();
  }

  public static class GrandparentWorkflowImpl implements GrandparentWorkflow {
    private boolean childStarted;

    @Override
    public void childStarted() {
      childStarted = true;
    }

    @Override
    public void execute(String mode) {
      ParentWorkflow parent =
          Workflow.newChildWorkflowStub(
              ParentWorkflow.class,
              ChildWorkflowOptions.newBuilder()
                  .setCancellationType(ChildWorkflowCancellationType.WAIT_CANCELLATION_COMPLETED)
                  .build());
      AtomicReference<Promise<String>> result = new AtomicReference<>();
      CancellationScope scope =
          Workflow.newCancellationScope(() -> result.set(Async.function(parent::execute, mode)));
      scope.run();
      Workflow.getWorkflowExecution(parent).get();
      // Waits for the parent to start its own child, so that canceling the parent cancels it.
      Workflow.await(() -> childStarted);
      scope.cancel();
      try {
        result.get().get();
      } catch (ChildWorkflowFailure e) {
        String details = readDetails((CanceledFailure) e.getCause());
        if (!DETAILS.equals(details)) {
          throw ApplicationFailure.newNonRetryableFailure(
              "Unexpected details: " + details, "UnexpectedDetails");
        }
        return;
      }
      throw ApplicationFailure.newNonRetryableFailure(
          "The parent completed instead of being canceled", "NotCanceled");
    }
  }

  /** Marks each payload with a prefix, and refuses to decode a payload without one. */
  private static final class PrefixPayloadCodec implements PayloadCodec {
    static final ByteString PREFIX = ByteString.copyFromUtf8("ENCODED: ");

    @Override
    @Nonnull
    public List<Payload> encode(@Nonnull List<Payload> payloads) {
      return payloads.stream()
          .map(p -> p.toBuilder().setData(PREFIX.concat(p.getData())).build())
          .collect(Collectors.toList());
    }

    @Override
    @Nonnull
    public List<Payload> decode(@Nonnull List<Payload> payloads) {
      return payloads.stream()
          .map(
              p -> {
                if (!p.getData().startsWith(PREFIX)) {
                  throw new PayloadCodecException("Payload is not correctly encoded");
                }
                return p.toBuilder().setData(p.getData().substring(PREFIX.size())).build();
              })
          .collect(Collectors.toList());
    }
  }
}
