package io.temporal.internal.replay;

import com.google.common.base.Strings;
import com.google.protobuf.MessageOrBuilder;
import io.temporal.api.command.v1.CompleteWorkflowExecutionCommandAttributesOrBuilder;
import io.temporal.api.command.v1.FailWorkflowExecutionCommandAttributesOrBuilder;
import io.temporal.api.history.v1.ActivityTaskScheduledEventAttributes;
import io.temporal.api.history.v1.HistoryEventOrBuilder;
import io.temporal.api.history.v1.NexusOperationScheduledEventAttributes;
import io.temporal.api.history.v1.StartChildWorkflowExecutionInitiatedEventAttributes;
import io.temporal.api.history.v1.WorkflowExecutionStartedEventAttributes;
import io.temporal.api.update.v1.RejectionOrBuilder;
import io.temporal.api.update.v1.RequestOrBuilder;
import io.temporal.api.update.v1.ResponseOrBuilder;
import io.temporal.internal.nexus.PropagatedNexusSerializationContext;
import io.temporal.payload.context.ActivitySerializationContext;
import io.temporal.payload.context.NexusSerializationContext;
import io.temporal.payload.context.SerializationContext;
import io.temporal.payload.context.WorkflowSerializationContext;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * The serialization contexts that the payloads in one workflow run's history were encoded with,
 * which are the contexts the workflow's own code decodes them with.
 *
 * <p>A result event refers to an event that may have arrived in an earlier workflow task or history
 * page, so the contexts of those events are kept for as long as the run is cached. Events must be
 * passed to {@link #eventContext} in history order. Not thread-safe: it is used by the thread
 * handling the run's workflow task.
 */
final class WorkflowReferenceContexts {
  private final String namespace;
  private final String workflowId;
  private final String workflowType;
  private final WorkflowSerializationContext workflowContext;
  private final Map<Long, Entry> byEventId = new HashMap<>();
  // The Nexus contexts of the run's updates that came from a Nexus caller, by update ID, for their
  // outcomes. Kept until the update's completed event, so a rejected update's stays for as long as
  // the run is cached.
  private final Map<String, NexusSerializationContext> updateNexusContexts = new HashMap<>();
  private @Nullable String taskQueue;
  private @Nullable NexusSerializationContext propagatedNexusContext;

  WorkflowReferenceContexts(String namespace, String workflowId, String workflowType) {
    this.namespace = namespace;
    this.workflowId = workflowId;
    this.workflowType = workflowType;
    this.workflowContext = new WorkflowSerializationContext(namespace, workflowId);
  }

  /** The context of the workflow's input, signals, queries, updates and everything else. */
  WorkflowSerializationContext workflowContext() {
    return workflowContext;
  }

  /** The context of the result, failure or cancellation details that close the workflow. */
  SerializationContext resultContext() {
    // They go back to the Nexus caller.
    return propagatedNexusContext != null ? propagatedNexusContext : workflowContext;
  }

  /** The context of an update's outcome. */
  SerializationContext updateOutcomeContext(String updateId) {
    NexusSerializationContext context = updateNexusContexts.get(updateId);
    return context != null ? context : workflowContext;
  }

  /** The context of the failure that rejects an update. */
  SerializationContext updateRejectionContext(RequestOrBuilder request) {
    NexusSerializationContext context = updateNexusContext(request);
    return context != null ? context : workflowContext;
  }

  /**
   * The Nexus context of the payloads in {@code message} that go back to the Nexus caller that
   * started the run or sent an update: the result or failure that closes the run, or an update's
   * outcome. Null for every other message, and when no Nexus caller is waiting for them.
   * Cancellation details also go back to the caller, but are stored with the workflow, so they get
   * null too.
   */
  @Nullable
  NexusSerializationContext returnedNexusContext(MessageOrBuilder message) {
    if (message instanceof CompleteWorkflowExecutionCommandAttributesOrBuilder
        || message instanceof FailWorkflowExecutionCommandAttributesOrBuilder) {
      return propagatedNexusContext;
    }
    if (message instanceof ResponseOrBuilder) {
      return updateNexusContexts.get(((ResponseOrBuilder) message).getMeta().getUpdateId());
    }
    if (message instanceof RejectionOrBuilder) {
      return updateNexusContext(((RejectionOrBuilder) message).getRejectedRequest());
    }
    return null;
  }

  /** Remembers the Nexus context of an update's request, if it has one, for its outcome. */
  void recordUpdateRequest(RequestOrBuilder request) {
    NexusSerializationContext context = updateNexusContext(request);
    if (context != null) {
      updateNexusContexts.put(request.getMeta().getUpdateId(), context);
    }
  }

  /** The context of an activity's input, result and failure. */
  ActivitySerializationContext activityContext(String activityType, String activityTaskQueue) {
    return new ActivitySerializationContext(
        namespace, workflowId, workflowType, activityType, activityTaskQueue, false);
  }

  /** The context of a local activity's input, result and failure. */
  ActivitySerializationContext localActivityContext(@Nullable String activityType) {
    return new ActivitySerializationContext(
        namespace, workflowId, workflowType, activityType, taskQueue, true);
  }

  /**
   * The context of a child workflow's header, which is scoped by the child's namespace, unlike the
   * child's other payloads.
   */
  WorkflowSerializationContext childHeaderContext(String childNamespace, String childWorkflowId) {
    return new WorkflowSerializationContext(
        Strings.isNullOrEmpty(childNamespace) ? namespace : childNamespace, childWorkflowId);
  }

  /** Returns the context of {@code event}'s payloads, recording what later events will need. */
  SerializationContext eventContext(HistoryEventOrBuilder event) {
    switch (event.getAttributesCase()) {
      case WORKFLOW_EXECUTION_STARTED_EVENT_ATTRIBUTES:
        WorkflowExecutionStartedEventAttributes started =
            event.getWorkflowExecutionStartedEventAttributes();
        taskQueue = started.getTaskQueue().getName();
        propagatedNexusContext =
            started.hasPropagatedNexusSerializationContext()
                ? PropagatedNexusSerializationContext.fromProto(
                    started.getPropagatedNexusSerializationContext())
                : null;
        return workflowContext;
      case WORKFLOW_EXECUTION_COMPLETED_EVENT_ATTRIBUTES:
      case WORKFLOW_EXECUTION_FAILED_EVENT_ATTRIBUTES:
      case WORKFLOW_EXECUTION_CANCELED_EVENT_ATTRIBUTES:
        return resultContext();
      case ACTIVITY_TASK_SCHEDULED_EVENT_ATTRIBUTES:
        ActivityTaskScheduledEventAttributes activity =
            event.getActivityTaskScheduledEventAttributes();
        return record(
            event.getEventId(),
            activityContext(
                activity.getActivityType().getName(), activity.getTaskQueue().getName()));
      case ACTIVITY_TASK_STARTED_EVENT_ATTRIBUTES:
        return recorded(event.getActivityTaskStartedEventAttributes().getScheduledEventId());
      case ACTIVITY_TASK_COMPLETED_EVENT_ATTRIBUTES:
        return finished(
            event, event.getActivityTaskCompletedEventAttributes().getScheduledEventId());
      case ACTIVITY_TASK_FAILED_EVENT_ATTRIBUTES:
        return finished(event, event.getActivityTaskFailedEventAttributes().getScheduledEventId());
      case ACTIVITY_TASK_TIMED_OUT_EVENT_ATTRIBUTES:
        return finished(
            event, event.getActivityTaskTimedOutEventAttributes().getScheduledEventId());
      case ACTIVITY_TASK_CANCELED_EVENT_ATTRIBUTES:
        return finished(
            event, event.getActivityTaskCanceledEventAttributes().getScheduledEventId());
      case NEXUS_OPERATION_SCHEDULED_EVENT_ATTRIBUTES:
        NexusOperationScheduledEventAttributes nexus =
            event.getNexusOperationScheduledEventAttributes();
        return record(
            event.getEventId(),
            new NexusSerializationContext(
                nexus.getEndpoint(), nexus.getService(), nexus.getOperation()));
      case NEXUS_OPERATION_CANCEL_REQUEST_FAILED_EVENT_ATTRIBUTES:
        return recorded(
            event.getNexusOperationCancelRequestFailedEventAttributes().getScheduledEventId());
      case NEXUS_OPERATION_COMPLETED_EVENT_ATTRIBUTES:
        return finished(
            event, event.getNexusOperationCompletedEventAttributes().getScheduledEventId());
      case NEXUS_OPERATION_FAILED_EVENT_ATTRIBUTES:
        return finished(
            event, event.getNexusOperationFailedEventAttributes().getScheduledEventId());
      case NEXUS_OPERATION_CANCELED_EVENT_ATTRIBUTES:
        return finished(
            event, event.getNexusOperationCanceledEventAttributes().getScheduledEventId());
      case NEXUS_OPERATION_TIMED_OUT_EVENT_ATTRIBUTES:
        return finished(
            event, event.getNexusOperationTimedOutEventAttributes().getScheduledEventId());
      case START_CHILD_WORKFLOW_EXECUTION_INITIATED_EVENT_ATTRIBUTES:
        StartChildWorkflowExecutionInitiatedEventAttributes child =
            event.getStartChildWorkflowExecutionInitiatedEventAttributes();
        return otherWorkflowContext(child.getWorkflowId());
      case CHILD_WORKFLOW_EXECUTION_STARTED_EVENT_ATTRIBUTES:
        // The header is the only payload.
        return childHeaderContext(
            event.getChildWorkflowExecutionStartedEventAttributes().getNamespace(),
            event
                .getChildWorkflowExecutionStartedEventAttributes()
                .getWorkflowExecution()
                .getWorkflowId());
      case CHILD_WORKFLOW_EXECUTION_COMPLETED_EVENT_ATTRIBUTES:
        return otherWorkflowContext(
            event
                .getChildWorkflowExecutionCompletedEventAttributes()
                .getWorkflowExecution()
                .getWorkflowId());
      case CHILD_WORKFLOW_EXECUTION_FAILED_EVENT_ATTRIBUTES:
        return otherWorkflowContext(
            event
                .getChildWorkflowExecutionFailedEventAttributes()
                .getWorkflowExecution()
                .getWorkflowId());
      case CHILD_WORKFLOW_EXECUTION_CANCELED_EVENT_ATTRIBUTES:
        return otherWorkflowContext(
            event
                .getChildWorkflowExecutionCanceledEventAttributes()
                .getWorkflowExecution()
                .getWorkflowId());
      case SIGNAL_EXTERNAL_WORKFLOW_EXECUTION_INITIATED_EVENT_ATTRIBUTES:
        return otherWorkflowContext(
            event
                .getSignalExternalWorkflowExecutionInitiatedEventAttributes()
                .getWorkflowExecution()
                .getWorkflowId());
      case WORKFLOW_EXECUTION_UPDATE_ACCEPTED_EVENT_ATTRIBUTES:
        NexusSerializationContext updateNexusContext =
            updateNexusContext(
                event.getWorkflowExecutionUpdateAcceptedEventAttributes().getAcceptedRequest());
        if (updateNexusContext != null) {
          record(event.getEventId(), updateNexusContext);
        }
        return workflowContext;
      case WORKFLOW_EXECUTION_UPDATE_COMPLETED_EVENT_ATTRIBUTES:
        updateNexusContexts.remove(
            event.getWorkflowExecutionUpdateCompletedEventAttributes().getMeta().getUpdateId());
        return finished(
            event, event.getWorkflowExecutionUpdateCompletedEventAttributes().getAcceptedEventId());
      case WORKFLOW_EXECUTION_UPDATE_REJECTED_EVENT_ATTRIBUTES:
        // The update's request itself is in the workflow context; see WorkflowRunStorage.
        return updateRejectionContext(
            event.getWorkflowExecutionUpdateRejectedEventAttributes().getRejectedRequest());
      default:
        return workflowContext;
    }
  }

  /**
   * Forgets the events whose result event is at or before {@code previousStartedEventId}, since a
   * later task never repeats the result. A full replay builds a new instance.
   */
  void deleteFinished(long previousStartedEventId) {
    Iterator<Entry> entries = byEventId.values().iterator();
    while (entries.hasNext()) {
      Entry entry = entries.next();
      if (entry.resultEventId != 0 && entry.resultEventId <= previousStartedEventId) {
        entries.remove();
      }
    }
  }

  int size() {
    return byEventId.size();
  }

  /** The context of another workflow's payloads, such as a child's input or a signal to it. */
  WorkflowSerializationContext otherWorkflowContext(String otherWorkflowId) {
    // The workflow scopes another workflow's payloads by its own namespace, even across namespaces.
    return new WorkflowSerializationContext(namespace, otherWorkflowId);
  }

  private SerializationContext record(long eventId, SerializationContext context) {
    byEventId.put(eventId, new Entry(context));
    return context;
  }

  private SerializationContext recorded(long eventId) {
    Entry entry = byEventId.get(eventId);
    return entry != null ? entry.context : workflowContext;
  }

  private SerializationContext finished(HistoryEventOrBuilder resultEvent, long eventId) {
    Entry entry = byEventId.get(eventId);
    if (entry == null) {
      return workflowContext;
    }
    entry.resultEventId = resultEvent.getEventId();
    return entry.context;
  }

  private static @Nullable NexusSerializationContext updateNexusContext(RequestOrBuilder request) {
    return request.hasPropagatedNexusSerializationContext()
        ? PropagatedNexusSerializationContext.fromProto(
            request.getPropagatedNexusSerializationContext())
        : null;
  }

  private static final class Entry {
    final SerializationContext context;
    // The ID of the event that finished the operation once it has been seen, or 0.
    long resultEventId;

    Entry(SerializationContext context) {
      this.context = context;
    }
  }
}
