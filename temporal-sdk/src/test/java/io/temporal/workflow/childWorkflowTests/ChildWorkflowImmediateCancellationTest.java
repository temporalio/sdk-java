package io.temporal.workflow.childWorkflowTests;

import static org.junit.Assert.*;

import io.temporal.failure.CanceledFailure;
import io.temporal.failure.ChildWorkflowFailure;
import io.temporal.internal.Signal;
import io.temporal.internal.common.SdkFlag;
import io.temporal.internal.statemachines.WorkflowStateMachines;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflow.*;
import io.temporal.workflow.shared.TestWorkflows.NoArgsWorkflow;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;

/**
 * This test ensures that the behavior of immediate (inside the same WFT as scheduling) child
 * workflow cancellation by the parent workflow.
 *
 * @see <a href="https://github.com/temporalio/sdk-java/issues/1037">Issue #1037</a>
 */
public class ChildWorkflowImmediateCancellationTest {

  private static final Signal CHILD_EXECUTED = new Signal();

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setWorkflowTypes(
              ParentWorkflowUsingCancellationRequestPromiseImpl.class,
              ParentWorkflowUsingResultPromiseImpl.class,
              ParentWorkflowUsingStartPromiseImpl.class,
              ParentWorkflowUsingCanceledAsyncCallsImpl.class,
              TestChildWorkflowImpl.class)
          .build();

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testCancellationRequestPromise() throws InterruptedException {
    ParentWorkflowUsingCancellationRequestPromise workflow =
        testWorkflowRule.newWorkflowStub(ParentWorkflowUsingCancellationRequestPromise.class);
    assertEquals("ok", workflow.execute());
    assertFalse(CHILD_EXECUTED.waitForSignal(1, TimeUnit.SECONDS));
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testResultPromise() throws InterruptedException {
    ParentWorkflowUsingResultPromise workflow =
        testWorkflowRule.newWorkflowStub(ParentWorkflowUsingResultPromise.class);
    assertEquals("ok", workflow.execute());
    assertFalse(CHILD_EXECUTED.waitForSignal(1, TimeUnit.SECONDS));
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testStartPromise() throws InterruptedException {
    ParentWorkflowUsingStartPromise workflow =
        testWorkflowRule.newWorkflowStub(ParentWorkflowUsingStartPromise.class);
    assertEquals("ok", workflow.execute());
    assertFalse(CHILD_EXECUTED.waitForSignal(1, TimeUnit.SECONDS));
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testQueuedMethodReferenceAndLambdaHaveSameCancellationFailure() {
    List<SdkFlag> savedInitialFlags = WorkflowStateMachines.initialFlags;
    List<SdkFlag> flags = new ArrayList<>(savedInitialFlags);
    flags.add(SdkFlag.SCHEDULE_ASYNC_STUB_OPERATIONS);
    WorkflowStateMachines.initialFlags = Collections.unmodifiableList(flags);
    try {
      ParentWorkflowUsingCanceledAsyncCalls workflow =
          testWorkflowRule.newWorkflowStub(ParentWorkflowUsingCanceledAsyncCalls.class);
      assertEquals("ok", workflow.execute());
    } finally {
      WorkflowStateMachines.initialFlags = savedInitialFlags;
    }
  }

  @WorkflowInterface
  public interface ParentWorkflowUsingCancellationRequestPromise {
    @WorkflowMethod
    String execute();
  }

  @WorkflowInterface
  public interface ParentWorkflowUsingResultPromise {
    @WorkflowMethod
    String execute();
  }

  @WorkflowInterface
  public interface ParentWorkflowUsingStartPromise {
    @WorkflowMethod
    String execute();
  }

  @WorkflowInterface
  public interface ParentWorkflowUsingCanceledAsyncCalls {
    @WorkflowMethod
    String execute();
  }

  public static class ParentWorkflowUsingCancellationRequestPromiseImpl
      implements ParentWorkflowUsingCancellationRequestPromise {
    @Override
    public String execute() {
      NoArgsWorkflow child = Workflow.newChildWorkflowStub(NoArgsWorkflow.class);
      CancellationScope cancellationScope =
          Workflow.newCancellationScope(() -> Async.procedure(child::execute));
      cancellationScope.run();
      cancellationScope.cancel();

      cancellationScope.getCancellationRequest().get();

      return "ok";
    }
  }

  public static class ParentWorkflowUsingResultPromiseImpl
      implements ParentWorkflowUsingResultPromise {
    @Override
    public String execute() {
      NoArgsWorkflow child = Workflow.newChildWorkflowStub(NoArgsWorkflow.class);
      AtomicReference<Promise<Void>> childPromise = new AtomicReference<>();
      CancellationScope cancellationScope =
          Workflow.newCancellationScope(() -> childPromise.set(Async.procedure(child::execute)));
      cancellationScope.run();
      cancellationScope.cancel();

      ChildWorkflowFailure childWorkflowFailure =
          assertThrows(ChildWorkflowFailure.class, () -> childPromise.get().get());
      Throwable cause = childWorkflowFailure.getCause();
      assertTrue(cause instanceof CanceledFailure);

      return "ok";
    }
  }

  public static class ParentWorkflowUsingStartPromiseImpl
      implements ParentWorkflowUsingStartPromise {
    @Override
    public String execute() {
      NoArgsWorkflow child = Workflow.newChildWorkflowStub(NoArgsWorkflow.class);
      CancellationScope cancellationScope =
          Workflow.newCancellationScope(() -> Async.procedure(child::execute));
      cancellationScope.run();
      cancellationScope.cancel();

      ChildWorkflowFailure childWorkflowFailure =
          assertThrows(
              ChildWorkflowFailure.class, () -> Workflow.getWorkflowExecution(child).get());
      Throwable cause = childWorkflowFailure.getCause();
      assertTrue(cause instanceof CanceledFailure);

      return "ok";
    }
  }

  public static class ParentWorkflowUsingCanceledAsyncCallsImpl
      implements ParentWorkflowUsingCanceledAsyncCalls {
    @Override
    public String execute() {
      NoArgsWorkflow methodReferenceChild = Workflow.newChildWorkflowStub(NoArgsWorkflow.class);
      NoArgsWorkflow lambdaChild = Workflow.newChildWorkflowStub(NoArgsWorkflow.class);
      AtomicReference<Promise<Void>> methodReference = new AtomicReference<>();
      AtomicReference<Promise<Void>> lambda = new AtomicReference<>();
      CancellationScope scope =
          Workflow.newCancellationScope(
              () -> {
                methodReference.set(Async.procedure(methodReferenceChild::execute));
                lambda.set(Async.procedure(() -> lambdaChild.execute()));
              });
      scope.run();
      scope.cancel();

      assertThrows(CanceledFailure.class, () -> methodReference.get().get());
      assertThrows(CanceledFailure.class, () -> lambda.get().get());
      return "ok";
    }
  }

  public static class TestChildWorkflowImpl implements NoArgsWorkflow {
    @Override
    public void execute() {
      CHILD_EXECUTED.signal();
      Workflow.sleep(Duration.ofHours(1));
    }
  }

  public static class HistoryReplayFactory
      implements io.temporal.testing.internal.history.ReplayFactory {
    @Override public Session create() {
      
      return io.temporal.testing.internal.history.ReplaySessions.defaults(
              ParentWorkflowUsingCancellationRequestPromiseImpl.class,
              ParentWorkflowUsingResultPromiseImpl.class,
              ParentWorkflowUsingStartPromiseImpl.class,
              ParentWorkflowUsingCanceledAsyncCallsImpl.class,
              TestChildWorkflowImpl.class);
    }
  }
}
