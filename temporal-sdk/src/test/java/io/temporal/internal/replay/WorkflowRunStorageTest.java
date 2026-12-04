package io.temporal.internal.replay;

import static io.temporal.payload.storage.ExternalStorageTestUtils.encodingReferences;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import com.google.protobuf.Any;
import com.google.protobuf.Message;
import com.uber.m3.tally.NoopScope;
import io.temporal.api.common.v1.ActivityType;
import io.temporal.api.common.v1.Header;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.common.v1.WorkflowType;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.failure.v1.ApplicationFailureInfo;
import io.temporal.api.failure.v1.Failure;
import io.temporal.api.history.v1.ActivityTaskCompletedEventAttributes;
import io.temporal.api.history.v1.ActivityTaskScheduledEventAttributes;
import io.temporal.api.history.v1.History;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.history.v1.MarkerRecordedEventAttributes;
import io.temporal.api.history.v1.NexusOperationScheduledEventAttributes;
import io.temporal.api.history.v1.StartChildWorkflowExecutionInitiatedEventAttributes;
import io.temporal.api.history.v1.WorkflowExecutionStartedEventAttributes;
import io.temporal.api.history.v1.WorkflowExecutionUpdateRejectedEventAttributes;
import io.temporal.api.nexus.v1.PropagatedSerializationContext;
import io.temporal.api.sdk.v1.UserMetadata;
import io.temporal.api.taskqueue.v1.TaskQueue;
import io.temporal.api.update.v1.Input;
import io.temporal.api.update.v1.Request;
import io.temporal.api.workflowservice.v1.PollWorkflowTaskQueueResponse;
import io.temporal.common.CancellationToken;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.internal.history.LocalActivityMarkerUtils;
import io.temporal.internal.payload.storage.ContextKeyedCodec;
import io.temporal.internal.payload.storage.ExternalStorageOperations;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.payload.storage.TestStorageDriver;
import io.temporal.internal.payload.storage.UndecodableExternalStorageReferenceException;
import io.temporal.internal.worker.SingleWorkerOptions;
import io.temporal.payload.context.ActivitySerializationContext;
import io.temporal.payload.context.NexusSerializationContext;
import io.temporal.payload.context.SerializationContext;
import io.temporal.payload.context.WorkflowSerializationContext;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.payload.storage.PayloadCache;
import java.util.Collections;
import org.junit.Test;

/**
 * Each test writes references encoded under the context Java's workflow code uses for them, and
 * checks that the storage decodes them, which {@link ContextKeyedCodec} only does under the same
 * context.
 */
public class WorkflowRunStorageTest {
  private static final String NAMESPACE = "ns";
  private static final String WORKFLOW_ID = "wf";
  private static final String WORKFLOW_TYPE = "WfType";
  private static final String TASK_QUEUE = "tq";
  private static final WorkflowSerializationContext WORKFLOW =
      new WorkflowSerializationContext(NAMESPACE, WORKFLOW_ID);
  private static final ActivitySerializationContext ACTIVITY =
      new ActivitySerializationContext(
          NAMESPACE, WORKFLOW_ID, WORKFLOW_TYPE, "Act", "activity-tq", false);

  private final ContextKeyedCodec codec = new ContextKeyedCodec();
  private final TestStorageDriver driver = TestStorageDriver.create();
  // Writes references the way a writer with reference encoding on does.
  private final ExternalStorageRunner writer =
      ExternalStorageRunner.create(
          encodingReferences(
                  ExternalStorage.newBuilder().setDriver(driver).setPayloadSizeThreshold(0))
              .build(),
          NAMESPACE,
          PayloadCache.disabled(),
          new NoopScope());
  private final SingleWorkerOptions options =
      SingleWorkerOptions.newBuilder()
          .setDataConverter(
              new CodecDataConverter(
                  DefaultDataConverter.STANDARD_INSTANCE, Collections.singletonList(codec)))
          .setExternalStorageRunner(
              ExternalStorageRunner.create(
                  ExternalStorage.newBuilder().setDriver(driver).build(),
                  NAMESPACE,
                  PayloadCache.disabled(),
                  new NoopScope()))
          .build();

  @Test
  public void anActivityResultInALaterTaskDecodesWithItsScheduledEventsContext() {
    WorkflowRunStorage storage = storage();
    storage.retrieveTask(task(started(), activityScheduled()), null);

    PollWorkflowTaskQueueResponse.Builder later = task(activityCompleted());
    storage.retrieveTask(later, null);

    assertEquals(
        payload("result"),
        later
            .getHistory()
            .getEvents(0)
            .getActivityTaskCompletedEventAttributes()
            .getResult()
            .getPayloads(0));
  }

  @Test
  public void anActivityResultCannotBeDecodedWithoutItsScheduledEvent() {
    WorkflowRunStorage storage = storage();
    storage.retrieveTask(task(started()), null);

    assertThrows(
        UndecodableExternalStorageReferenceException.class,
        () -> storage.retrieveTask(task(activityCompleted()), null));
  }

  @Test
  public void aLaterHistoryPageDecodesWithTheContextsOfEarlierPages() {
    WorkflowRunStorage storage = storage();
    storage.retrieveTask(task(started(), activityScheduled()), null);

    History page =
        storage.retrieve(History.newBuilder().addEvents(activityCompleted()).build(), null);

    assertEquals(
        payload("result"),
        page.getEvents(0).getActivityTaskCompletedEventAttributes().getResult().getPayloads(0));
  }

  @Test
  public void aLocalActivityMarkerDecodesItsSdkDetailsAndItsResultInTheirOwnContexts() {
    ActivitySerializationContext localActivity =
        new ActivitySerializationContext(
            NAMESPACE, WORKFLOW_ID, WORKFLOW_TYPE, "LocalAct", TASK_QUEUE, true);
    MarkerRecordedEventAttributes.Builder marker =
        MarkerRecordedEventAttributes.newBuilder()
            .setMarkerName(LocalActivityMarkerUtils.MARKER_NAME)
            .putDetails(LocalActivityMarkerUtils.MARKER_ACTIVITY_TYPE_KEY, payloads("LocalAct"))
            .putDetails(LocalActivityMarkerUtils.MARKER_ACTIVITY_ID_KEY, payloads("1"))
            .putDetails(LocalActivityMarkerUtils.MARKER_ACTIVITY_RESULT_KEY, payloads("result"));
    for (String key :
        new String[] {
          LocalActivityMarkerUtils.MARKER_ACTIVITY_TYPE_KEY,
          LocalActivityMarkerUtils.MARKER_ACTIVITY_ID_KEY
        }) {
      marker.putDetails(key, stored(marker.getDetailsMap().get(key).toBuilder(), WORKFLOW).build());
    }
    marker.putDetails(
        LocalActivityMarkerUtils.MARKER_ACTIVITY_RESULT_KEY,
        stored(
                marker
                    .getDetailsMap()
                    .get(LocalActivityMarkerUtils.MARKER_ACTIVITY_RESULT_KEY)
                    .toBuilder(),
                localActivity)
            .build());
    HistoryEvent event =
        HistoryEvent.newBuilder()
            .setEventId(5)
            .setEventType(EventType.EVENT_TYPE_MARKER_RECORDED)
            .setMarkerRecordedEventAttributes(marker)
            .build();

    PollWorkflowTaskQueueResponse.Builder task = task(started(), event);
    storage().retrieveTask(task, null);

    MarkerRecordedEventAttributes retrieved =
        task.getHistory().getEvents(1).getMarkerRecordedEventAttributes();
    assertEquals("LocalAct", LocalActivityMarkerUtils.getActivityTypeName(retrieved));
    assertEquals("1", LocalActivityMarkerUtils.getActivityId(retrieved));
    assertEquals(payloads("result"), LocalActivityMarkerUtils.getResult(retrieved));
  }

  @Test
  public void aChildWorkflowHeaderDecodesInTheChildsNamespace() {
    StartChildWorkflowExecutionInitiatedEventAttributes.Builder child =
        StartChildWorkflowExecutionInitiatedEventAttributes.newBuilder()
            .setNamespace("child-ns")
            .setWorkflowId("child")
            .setInput(stored(payloads("input").toBuilder(), workflow(NAMESPACE, "child")))
            .setHeader(
                stored(
                    Header.newBuilder().putFields("trace", payload("trace")),
                    workflow("child-ns", "child")));
    HistoryEvent event =
        HistoryEvent.newBuilder()
            .setEventId(5)
            .setEventType(EventType.EVENT_TYPE_START_CHILD_WORKFLOW_EXECUTION_INITIATED)
            .setStartChildWorkflowExecutionInitiatedEventAttributes(child)
            .build();

    PollWorkflowTaskQueueResponse.Builder task = task(started(), event);
    storage().retrieveTask(task, null);

    StartChildWorkflowExecutionInitiatedEventAttributes retrieved =
        task.getHistory().getEvents(1).getStartChildWorkflowExecutionInitiatedEventAttributes();
    assertEquals(payloads("input"), retrieved.getInput());
    assertEquals(payload("trace"), retrieved.getHeader().getFieldsOrThrow("trace"));
  }

  @Test
  public void aChildWorkflowsSummaryDecodesInTheChildsContext() {
    StartChildWorkflowExecutionInitiatedEventAttributes.Builder child =
        StartChildWorkflowExecutionInitiatedEventAttributes.newBuilder()
            .setWorkflowId("child")
            .setInput(stored(payloads("input").toBuilder(), workflow(NAMESPACE, "child")));
    HistoryEvent event =
        HistoryEvent.newBuilder()
            .setEventId(5)
            .setEventType(EventType.EVENT_TYPE_START_CHILD_WORKFLOW_EXECUTION_INITIATED)
            .setStartChildWorkflowExecutionInitiatedEventAttributes(child)
            .setUserMetadata(
                stored(
                    UserMetadata.newBuilder()
                        .setSummary(payload("summary"))
                        .setDetails(payload("details")),
                    workflow(NAMESPACE, "child")))
            .build();

    PollWorkflowTaskQueueResponse.Builder task = task(started(), event);
    storage().retrieveTask(task, null);

    HistoryEvent retrieved = task.getHistory().getEvents(1);
    assertEquals(payload("summary"), retrieved.getUserMetadata().getSummary());
    assertEquals(payload("details"), retrieved.getUserMetadata().getDetails());
    assertEquals(
        payloads("input"),
        retrieved.getStartChildWorkflowExecutionInitiatedEventAttributes().getInput());
  }

  @Test
  public void aNexusOperationsSummaryDecodesInTheOperationsContext() {
    NexusSerializationContext nexus = new NexusSerializationContext("endpoint", "svc", "op");
    HistoryEvent event =
        HistoryEvent.newBuilder()
            .setEventId(5)
            .setEventType(EventType.EVENT_TYPE_NEXUS_OPERATION_SCHEDULED)
            .setNexusOperationScheduledEventAttributes(
                stored(
                    NexusOperationScheduledEventAttributes.newBuilder()
                        .setEndpoint("endpoint")
                        .setService("svc")
                        .setOperation("op")
                        .setInput(payload("input")),
                    nexus))
            .setUserMetadata(
                stored(UserMetadata.newBuilder().setSummary(payload("summary")), nexus))
            .build();

    PollWorkflowTaskQueueResponse.Builder task = task(started(), event);
    storage().retrieveTask(task, null);

    HistoryEvent retrieved = task.getHistory().getEvents(1);
    assertEquals(payload("summary"), retrieved.getUserMetadata().getSummary());
    assertEquals(
        payload("input"), retrieved.getNexusOperationScheduledEventAttributes().getInput());
  }

  @Test
  public void anActivitysSummaryDecodesInTheWorkflowContext() {
    HistoryEvent event =
        activityScheduled().toBuilder()
            .setUserMetadata(
                stored(UserMetadata.newBuilder().setSummary(payload("summary")), WORKFLOW))
            .build();

    PollWorkflowTaskQueueResponse.Builder task = task(started(), event);
    storage().retrieveTask(task, null);

    HistoryEvent retrieved = task.getHistory().getEvents(1);
    assertEquals(payload("summary"), retrieved.getUserMetadata().getSummary());
    assertEquals(payloads("input"), retrieved.getActivityTaskScheduledEventAttributes().getInput());
  }

  @Test
  public void anUpdateRejectionDecodesItsRequestAndItsFailureInTheirOwnContexts() {
    NexusSerializationContext nexus = new NexusSerializationContext("endpoint", "svc", "op");
    WorkflowExecutionUpdateRejectedEventAttributes.Builder rejected =
        WorkflowExecutionUpdateRejectedEventAttributes.newBuilder()
            .setRejectedRequest(
                stored(
                    Request.newBuilder()
                        .setInput(Input.newBuilder().setName("u").setArgs(payloads("arg")))
                        .setPropagatedNexusSerializationContext(
                            PropagatedSerializationContext.newBuilder()
                                .setEndpoint("endpoint")
                                .setService("svc")
                                .setOperation("op")),
                    WORKFLOW))
            .setFailure(stored(applicationFailure("rejected"), nexus));
    HistoryEvent event =
        HistoryEvent.newBuilder()
            .setEventId(5)
            .setEventType(EventType.EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_REJECTED)
            .setWorkflowExecutionUpdateRejectedEventAttributes(rejected)
            .build();

    PollWorkflowTaskQueueResponse.Builder task = task(started(), event);
    storage().retrieveTask(task, null);

    WorkflowExecutionUpdateRejectedEventAttributes retrieved =
        task.getHistory().getEvents(1).getWorkflowExecutionUpdateRejectedEventAttributes();
    assertEquals(payloads("arg"), retrieved.getRejectedRequest().getInput().getArgs());
    assertEquals(applicationFailure("rejected").build(), retrieved.getFailure());
  }

  @Test
  public void anUpdateRequestMessageDecodesInTheWorkflowContext() {
    Request request =
        stored(Request.newBuilder().setInput(Input.newBuilder().setArgs(payloads("arg"))), WORKFLOW)
            .build();
    io.temporal.api.protocol.v1.Message.Builder message =
        io.temporal.api.protocol.v1.Message.newBuilder().setId("m").setBody(Any.pack(request));

    PollWorkflowTaskQueueResponse.Builder task = task(started()).addMessages(message);
    storage().retrieveTask(task, null);

    assertEquals(
        Any.pack(
            Request.newBuilder().setInput(Input.newBuilder().setArgs(payloads("arg"))).build()),
        task.getMessages(0).getBody());
  }

  private WorkflowRunStorage storage() {
    return new WorkflowRunStorage(NAMESPACE, task(), options);
  }

  /** Stores the payloads of {@code message}, encoding their references under {@code context}. */
  private <B extends Message.Builder> B stored(B message, SerializationContext context) {
    ExternalStorageOperations.store(
        writer, message, null, null, codec.withContext(context), CancellationToken.none());
    return message;
  }

  private HistoryEvent started() {
    return HistoryEvent.newBuilder()
        .setEventId(1)
        .setEventType(EventType.EVENT_TYPE_WORKFLOW_EXECUTION_STARTED)
        .setWorkflowExecutionStartedEventAttributes(
            WorkflowExecutionStartedEventAttributes.newBuilder()
                .setWorkflowType(WorkflowType.newBuilder().setName(WORKFLOW_TYPE))
                .setTaskQueue(TaskQueue.newBuilder().setName(TASK_QUEUE))
                .setInput(stored(payloads("start").toBuilder(), WORKFLOW)))
        .build();
  }

  private HistoryEvent activityScheduled() {
    return HistoryEvent.newBuilder()
        .setEventId(5)
        .setEventType(EventType.EVENT_TYPE_ACTIVITY_TASK_SCHEDULED)
        .setActivityTaskScheduledEventAttributes(
            ActivityTaskScheduledEventAttributes.newBuilder()
                .setActivityType(ActivityType.newBuilder().setName("Act"))
                .setTaskQueue(TaskQueue.newBuilder().setName("activity-tq"))
                .setInput(stored(payloads("input").toBuilder(), ACTIVITY)))
        .build();
  }

  private HistoryEvent activityCompleted() {
    return HistoryEvent.newBuilder()
        .setEventId(9)
        .setEventType(EventType.EVENT_TYPE_ACTIVITY_TASK_COMPLETED)
        .setActivityTaskCompletedEventAttributes(
            ActivityTaskCompletedEventAttributes.newBuilder()
                .setScheduledEventId(5)
                .setResult(stored(payloads("result").toBuilder(), ACTIVITY)))
        .build();
  }

  private static PollWorkflowTaskQueueResponse.Builder task(HistoryEvent... events) {
    History.Builder history = History.newBuilder();
    for (HistoryEvent event : events) {
      history.addEvents(event);
    }
    return PollWorkflowTaskQueueResponse.newBuilder()
        .setWorkflowExecution(WorkflowExecution.newBuilder().setWorkflowId(WORKFLOW_ID))
        .setWorkflowType(WorkflowType.newBuilder().setName(WORKFLOW_TYPE))
        .setHistory(history);
  }

  private static Failure.Builder applicationFailure(String message) {
    return Failure.newBuilder()
        .setMessage(message)
        .setApplicationFailureInfo(
            ApplicationFailureInfo.newBuilder().setDetails(payloads("details")));
  }

  private static WorkflowSerializationContext workflow(String namespace, String workflowId) {
    return new WorkflowSerializationContext(namespace, workflowId);
  }

  private static Payload payload(String value) {
    return DefaultDataConverter.STANDARD_INSTANCE.toPayload(value).get();
  }

  private static Payloads payloads(String value) {
    return Payloads.newBuilder().addPayloads(payload(value)).build();
  }
}
