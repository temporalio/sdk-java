package io.temporal.workflow;

import static org.junit.Assert.assertEquals;

import io.temporal.activity.Activity;
import io.temporal.activity.ActivityOptions;
import io.temporal.activity.DynamicActivity;
import io.temporal.activity.LocalActivityOptions;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.converter.EncodedValues;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.worker.WorkflowImplementationOptions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;

public class DynamicWorkflowTest {

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder()
          .setActivityImplementations(new DynamicActivityImpl())
          .setDoNotStart(true)
          .build();

  public static class DynamicWorkflowImpl implements DynamicWorkflow {

    @Override
    public Object execute(EncodedValues args) {
      List<String> signals = new ArrayList<>();
      String type = Workflow.getInfo().getWorkflowType();
      Workflow.registerListener(
          (DynamicSignalHandler)
              (signalName, encodedArgs) ->
                  signals.add(signalName + "-" + encodedArgs.get(0, String.class)));
      Workflow.registerListener(
          (DynamicQueryHandler)
              (queryType, encodedArgs) ->
                  queryType
                      + "-"
                      + encodedArgs.get(0, String.class)
                      + "-"
                      + signals.get(signals.size() - 1));
      String arg0 = args.get(0, String.class);
      Boolean fail = args.get(1, Boolean.class);
      if (fail != null && fail) {
        throw ApplicationFailure.newFailure("Simulated failure", "simulated");
      }
      ActivityStub activity =
          Workflow.newUntypedActivityStub(
              ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofSeconds(10)).build());
      String activityResult = activity.execute("activityType1", String.class, arg0 + "-" + type);
      ActivityStub localActivity =
          Workflow.newUntypedLocalActivityStub(
              LocalActivityOptions.newBuilder()
                  .setStartToCloseTimeout(Duration.ofSeconds(10))
                  .build());
      return localActivity.execute("activityType2", String.class, activityResult);
    }
  }

  public static class DynamicActivityImpl implements DynamicActivity {
    @Override
    public Object execute(EncodedValues args) {
      return Activity.getExecutionContext().getInfo().getActivityType()
          + "-"
          + args.get(0, String.class);
    }
  }

  public static class FailingDynamicWorkflowImpl implements DynamicWorkflow {
    @Override
    public Object execute(EncodedValues args) {
      throw new NullPointerException("simulated");
    }
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testDynamicWorkflow() {
    TestWorkflowEnvironment testEnvironment = testWorkflowRule.getTestEnvironment();
    testEnvironment
        .getWorkerFactory()
        .getWorker(testWorkflowRule.getTaskQueue())
        .registerWorkflowImplementationTypes(DynamicWorkflowImpl.class);
    testEnvironment.start();

    WorkflowOptions workflowOptions =
        WorkflowOptions.newBuilder().setTaskQueue(testWorkflowRule.getTaskQueue()).build();
    WorkflowStub workflow =
        testWorkflowRule.getWorkflowClient().newUntypedWorkflowStub("workflowFoo", workflowOptions);
    workflow.signalWithStart("signal1", new Object[] {"signalArg0"}, new Object[] {"startArg0"});
    String queryResult = workflow.query("query1", String.class, "queryArg0");
    assertEquals("query1-queryArg0-signal1-signalArg0", queryResult);
    String result = workflow.getResult(String.class);
    assertEquals("activityType2-activityType1-startArg0-workflowFoo", result);
  }

  @Test
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testDynamicWorkflowFactory() {
    testWorkflowRule.addWorkflowImplementationFactory(
        DynamicWorkflowImpl.class, DynamicWorkflowImpl::new);
    TestWorkflowEnvironment testEnvironment = testWorkflowRule.getTestEnvironment();
    testEnvironment.start();
    WorkflowStub workflow = testWorkflowRule.newUntypedWorkflowStub("workflowFoo");
    workflow.signalWithStart("signal1", new Object[] {"signalArg0"}, new Object[] {"startArg0"});
    String queryResult = workflow.query("query1", String.class, "queryArg0");
    assertEquals("query1-queryArg0-signal1-signalArg0", queryResult);
    String result = workflow.getResult(String.class);
    assertEquals("activityType2-activityType1-startArg0-workflowFoo", result);
  }

  @Test(expected = WorkflowFailedException.class)
  @io.temporal.testing.internal.history.ExportHistory(HistoryReplayFactory.class)
  public void testDynamicWorkflowFailure() {
    TestWorkflowEnvironment testEnvironment = testWorkflowRule.getTestEnvironment();
    testEnvironment
        .getWorkerFactory()
        .getWorker(testWorkflowRule.getTaskQueue())
        .registerWorkflowImplementationTypes(DynamicWorkflowImpl.class);
    testEnvironment.start();

    WorkflowOptions workflowOptions =
        WorkflowOptions.newBuilder().setTaskQueue(testWorkflowRule.getTaskQueue()).build();
    WorkflowStub workflow =
        testWorkflowRule.getWorkflowClient().newUntypedWorkflowStub("workflowFoo", workflowOptions);
    workflow.start("startArg0", true /* fail */);
    workflow.getResult(String.class);
  }

  @Test(expected = WorkflowFailedException.class)
  @io.temporal.testing.internal.history.ExportHistory(FailureHistoryReplayFactory.class)
  public void testDynamicWorkflowFailureTypes() {
    TestWorkflowEnvironment testEnvironment = testWorkflowRule.getTestEnvironment();
    testEnvironment
        .getWorkerFactory()
        .getWorker(testWorkflowRule.getTaskQueue())
        .registerWorkflowImplementationTypes(
            WorkflowImplementationOptions.newBuilder()
                .setFailWorkflowExceptionTypes(NullPointerException.class)
                .build(),
            FailingDynamicWorkflowImpl.class);
    testEnvironment.start();

    WorkflowStub workflow = testWorkflowRule.newUntypedWorkflowStub("workflowFoo");
    workflow.start();
    workflow.getResult(String.class);
  }

  @Test(expected = WorkflowFailedException.class)
  @io.temporal.testing.internal.history.ExportHistory(FailureHistoryReplayFactory.class)
  public void testDynamicWorkflowFactoryFailureTypes() {
    TestWorkflowEnvironment testEnvironment = testWorkflowRule.getTestEnvironment();
    testEnvironment
        .getWorkerFactory()
        .getWorker(testWorkflowRule.getTaskQueue())
        .registerWorkflowImplementationFactory(
            FailingDynamicWorkflowImpl.class,
            FailingDynamicWorkflowImpl::new,
            WorkflowImplementationOptions.newBuilder()
                .setFailWorkflowExceptionTypes(NullPointerException.class)
                .build());
    testEnvironment.start();

    WorkflowStub workflow = testWorkflowRule.newUntypedWorkflowStub("workflowFoo");
    workflow.start();
    workflow.getResult(String.class);
  }


  public static class HistoryReplayFactory implements io.temporal.testing.internal.history.ReplayFactory {
    @Override public Session create() {
      return io.temporal.testing.internal.history.ReplaySessions.defaults(DynamicWorkflowImpl.class);
    }
  }
  public static class FailureHistoryReplayFactory implements io.temporal.testing.internal.history.ReplayFactory {
    @Override public Session create() {
      return io.temporal.testing.internal.history.ReplaySessions.withOptions(
          io.temporal.worker.WorkerFactoryOptions.getDefaultInstance(),
          WorkflowImplementationOptions.newBuilder().setFailWorkflowExceptionTypes(NullPointerException.class).build(),
          FailingDynamicWorkflowImpl.class);
    }
  }
}
