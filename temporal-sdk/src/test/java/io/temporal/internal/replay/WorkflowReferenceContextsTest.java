package io.temporal.internal.replay;

import static io.temporal.internal.payload.storage.ContextKeyedCodec.describe;
import static org.junit.Assert.assertEquals;

import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.history.v1.ActivityTaskCompletedEventAttributes;
import io.temporal.api.history.v1.ActivityTaskScheduledEventAttributes;
import io.temporal.api.history.v1.ChildWorkflowExecutionCompletedEventAttributes;
import io.temporal.api.history.v1.ChildWorkflowExecutionStartedEventAttributes;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.history.v1.NexusOperationCompletedEventAttributes;
import io.temporal.api.history.v1.NexusOperationScheduledEventAttributes;
import io.temporal.api.history.v1.WorkflowExecutionCompletedEventAttributes;
import io.temporal.api.history.v1.WorkflowExecutionStartedEventAttributes;
import io.temporal.api.history.v1.WorkflowExecutionUpdateAcceptedEventAttributes;
import io.temporal.api.history.v1.WorkflowExecutionUpdateCompletedEventAttributes;
import io.temporal.api.nexus.v1.PropagatedSerializationContext;
import io.temporal.api.taskqueue.v1.TaskQueue;
import io.temporal.api.update.v1.Request;
import org.junit.Test;

public class WorkflowReferenceContextsTest {
  private static final PropagatedSerializationContext CALLER =
      PropagatedSerializationContext.newBuilder()
          .setEndpoint("endpoint")
          .setService("svc")
          .setOperation("op")
          .build();

  private final WorkflowReferenceContexts contexts =
      new WorkflowReferenceContexts("ns", "wf", "WfType");

  @Test
  public void theWorkflowResultIsInThePropagatedNexusContext() {
    contexts.eventContext(
        HistoryEvent.newBuilder()
            .setEventId(1)
            .setWorkflowExecutionStartedEventAttributes(
                WorkflowExecutionStartedEventAttributes.newBuilder()
                    .setPropagatedNexusSerializationContext(CALLER))
            .build());

    assertEquals(
        "nexus:endpoint/svc/op",
        describe(
            contexts.eventContext(
                HistoryEvent.newBuilder()
                    .setEventId(9)
                    .setWorkflowExecutionCompletedEventAttributes(
                        WorkflowExecutionCompletedEventAttributes.getDefaultInstance())
                    .build())));
  }

  @Test
  public void anUpdateOutcomeIsInTheContextOfTheNexusCallerThatSentTheUpdate() {
    contexts.eventContext(
        HistoryEvent.newBuilder()
            .setEventId(5)
            .setWorkflowExecutionUpdateAcceptedEventAttributes(
                WorkflowExecutionUpdateAcceptedEventAttributes.newBuilder()
                    .setAcceptedRequest(
                        Request.newBuilder().setPropagatedNexusSerializationContext(CALLER)))
            .build());

    assertEquals("nexus:endpoint/svc/op", describe(contexts.eventContext(updateCompleted(9, 5))));
    assertEquals("workflow:ns/wf", describe(contexts.eventContext(updateCompleted(11, 7))));
  }

  @Test
  public void aNexusResultIsInItsScheduledEventsContext() {
    contexts.eventContext(
        HistoryEvent.newBuilder()
            .setEventId(5)
            .setNexusOperationScheduledEventAttributes(
                NexusOperationScheduledEventAttributes.newBuilder()
                    .setEndpoint("endpoint")
                    .setService("svc")
                    .setOperation("op"))
            .build());

    assertEquals(
        "nexus:endpoint/svc/op",
        describe(
            contexts.eventContext(
                HistoryEvent.newBuilder()
                    .setEventId(9)
                    .setNexusOperationCompletedEventAttributes(
                        NexusOperationCompletedEventAttributes.newBuilder().setScheduledEventId(5))
                    .build())));
  }

  @Test
  public void childWorkflowPayloadsAreInTheParentsNamespaceAndItsHeaderInTheChilds() {
    WorkflowExecution child = WorkflowExecution.newBuilder().setWorkflowId("child").build();

    assertEquals(
        "workflow:ns/child",
        describe(
            contexts.eventContext(
                HistoryEvent.newBuilder()
                    .setChildWorkflowExecutionCompletedEventAttributes(
                        ChildWorkflowExecutionCompletedEventAttributes.newBuilder()
                            .setNamespace("child-ns")
                            .setWorkflowExecution(child))
                    .build())));
    assertEquals(
        "workflow:child-ns/child",
        describe(
            contexts.eventContext(
                HistoryEvent.newBuilder()
                    .setChildWorkflowExecutionStartedEventAttributes(
                        ChildWorkflowExecutionStartedEventAttributes.newBuilder()
                            .setNamespace("child-ns")
                            .setWorkflowExecution(child))
                    .build())));
  }

  @Test
  public void aLocalActivityIsOnTheWorkflowsTaskQueue() {
    contexts.eventContext(
        HistoryEvent.newBuilder()
            .setEventId(1)
            .setWorkflowExecutionStartedEventAttributes(
                WorkflowExecutionStartedEventAttributes.newBuilder()
                    .setTaskQueue(TaskQueue.newBuilder().setName("tq")))
            .build());

    assertEquals(
        "activity:ns/wf/WfType/LocalAct/tq/true",
        describe(contexts.localActivityContext("LocalAct")));
  }

  @Test
  public void finishedOperationsAreForgottenOnceTheServerHasSeenTheirResult() {
    contexts.eventContext(activityScheduled(5));
    contexts.eventContext(activityScheduled(6));
    contexts.eventContext(activityCompleted(9, 5));

    contexts.deleteFinished(8);
    assertEquals("the result is after the previous task", 2, contexts.size());

    contexts.deleteFinished(9);
    assertEquals("the unfinished activity is kept", 1, contexts.size());
  }

  private static HistoryEvent activityScheduled(long eventId) {
    return HistoryEvent.newBuilder()
        .setEventId(eventId)
        .setEventType(EventType.EVENT_TYPE_ACTIVITY_TASK_SCHEDULED)
        .setActivityTaskScheduledEventAttributes(
            ActivityTaskScheduledEventAttributes.getDefaultInstance())
        .build();
  }

  private static HistoryEvent activityCompleted(long eventId, long scheduledEventId) {
    return HistoryEvent.newBuilder()
        .setEventId(eventId)
        .setEventType(EventType.EVENT_TYPE_ACTIVITY_TASK_COMPLETED)
        .setActivityTaskCompletedEventAttributes(
            ActivityTaskCompletedEventAttributes.newBuilder().setScheduledEventId(scheduledEventId))
        .build();
  }

  private static HistoryEvent updateCompleted(long eventId, long acceptedEventId) {
    return HistoryEvent.newBuilder()
        .setEventId(eventId)
        .setWorkflowExecutionUpdateCompletedEventAttributes(
            WorkflowExecutionUpdateCompletedEventAttributes.newBuilder()
                .setAcceptedEventId(acceptedEventId))
        .build();
  }
}
