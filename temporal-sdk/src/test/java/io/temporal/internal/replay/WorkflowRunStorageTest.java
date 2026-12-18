package io.temporal.internal.replay;

import static io.temporal.payload.storage.ExternalStorageTestUtils.plainReferences;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.google.protobuf.Any;
import com.google.protobuf.Descriptors;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.uber.m3.tally.NoopScope;
import io.temporal.api.command.v1.CancelWorkflowExecutionCommandAttributes;
import io.temporal.api.command.v1.Command;
import io.temporal.api.command.v1.CompleteWorkflowExecutionCommandAttributes;
import io.temporal.api.command.v1.FailWorkflowExecutionCommandAttributes;
import io.temporal.api.command.v1.RecordMarkerCommandAttributes;
import io.temporal.api.command.v1.ScheduleActivityTaskCommandAttributes;
import io.temporal.api.command.v1.ScheduleNexusOperationCommandAttributes;
import io.temporal.api.command.v1.SignalExternalWorkflowExecutionCommandAttributes;
import io.temporal.api.command.v1.StartChildWorkflowExecutionCommandAttributes;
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
import io.temporal.api.history.v1.WorkflowExecutionCanceledEventAttributes;
import io.temporal.api.history.v1.WorkflowExecutionStartedEventAttributes;
import io.temporal.api.history.v1.WorkflowExecutionUpdateAcceptedEventAttributes;
import io.temporal.api.history.v1.WorkflowExecutionUpdateRejectedEventAttributes;
import io.temporal.api.nexus.v1.PropagatedSerializationContext;
import io.temporal.api.query.v1.WorkflowQueryResult;
import io.temporal.api.sdk.v1.UserMetadata;
import io.temporal.api.taskqueue.v1.TaskQueue;
import io.temporal.api.update.v1.Acceptance;
import io.temporal.api.update.v1.Input;
import io.temporal.api.update.v1.Meta;
import io.temporal.api.update.v1.Outcome;
import io.temporal.api.update.v1.Rejection;
import io.temporal.api.update.v1.Request;
import io.temporal.api.update.v1.Response;
import io.temporal.api.workflowservice.v1.PollWorkflowTaskQueueResponse;
import io.temporal.api.workflowservice.v1.RespondWorkflowTaskCompletedRequest;
import io.temporal.common.CancellationToken;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.internal.history.LocalActivityMarkerUtils;
import io.temporal.internal.payload.storage.ContextKeyedCodec;
import io.temporal.internal.payload.storage.ExternalStorageException;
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
 * Each read test writes references encoded under the context Java's workflow code uses for them,
 * and checks that the storage decodes them, which {@link ContextKeyedCodec} only does under the
 * same context. Each write test checks the context the storage encodes a completion's references
 * under.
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
  private static final NexusSerializationContext NEXUS =
      new NexusSerializationContext("endpoint", "svc", "op");

  private final ContextKeyedCodec codec = new ContextKeyedCodec();
  private final TestStorageDriver driver = TestStorageDriver.create();
  // Writes references the way a writer with reference encoding on does.
  private final ExternalStorageRunner writer =
      ExternalStorageRunner.create(
          ExternalStorage.newBuilder().setDriver(driver).setPayloadSizeThreshold(0).build(),
          NAMESPACE,
          PayloadCache.disabled(),
          new NoopScope());
  private final SingleWorkerOptions options = options(true);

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

  @Test
  @SuppressWarnings("deprecation") // The child workflow's namespace.
  public void aCompletionsReferencesAreEncodedInTheContextsOfTheirCommands() {
    WorkflowRunStorage storage = storage();
    storage.retrieveTask(task(started()), null);

    RespondWorkflowTaskCompletedRequest completion =
        encoded(
            storage,
            RespondWorkflowTaskCompletedRequest.newBuilder()
                .addCommands(
                    Command.newBuilder()
                        .setScheduleActivityTaskCommandAttributes(
                            ScheduleActivityTaskCommandAttributes.newBuilder()
                                .setActivityType(ActivityType.newBuilder().setName("Act"))
                                .setTaskQueue(TaskQueue.newBuilder().setName("activity-tq"))
                                .setInput(payloads("input"))
                                .setHeader(
                                    Header.newBuilder().putFields("trace", payload("trace"))))
                        .setUserMetadata(UserMetadata.newBuilder().setSummary(payload("summary"))))
                .addCommands(
                    Command.newBuilder()
                        .setStartChildWorkflowExecutionCommandAttributes(
                            StartChildWorkflowExecutionCommandAttributes.newBuilder()
                                .setNamespace("child-ns")
                                .setWorkflowId("child")
                                .setInput(payloads("input"))
                                .setHeader(
                                    Header.newBuilder().putFields("trace", payload("trace"))))
                        .setUserMetadata(UserMetadata.newBuilder().setSummary(payload("summary"))))
                .addCommands(
                    Command.newBuilder()
                        .setSignalExternalWorkflowExecutionCommandAttributes(
                            SignalExternalWorkflowExecutionCommandAttributes.newBuilder()
                                .setExecution(WorkflowExecution.newBuilder().setWorkflowId("other"))
                                .setInput(payloads("input"))))
                .addCommands(
                    Command.newBuilder()
                        .setScheduleNexusOperationCommandAttributes(
                            ScheduleNexusOperationCommandAttributes.newBuilder()
                                .setEndpoint("endpoint")
                                .setService("svc")
                                .setOperation("op")
                                .setInput(payload("input")))
                        .setUserMetadata(UserMetadata.newBuilder().setSummary(payload("summary"))))
                .addCommands(
                    Command.newBuilder()
                        .setCompleteWorkflowExecutionCommandAttributes(
                            CompleteWorkflowExecutionCommandAttributes.newBuilder()
                                .setResult(payloads("result"))))
                .putQueryResults(
                    "q", WorkflowQueryResult.newBuilder().setAnswer(payloads("answer")).build()));

    ScheduleActivityTaskCommandAttributes activity =
        completion.getCommands(0).getScheduleActivityTaskCommandAttributes();
    assertEncodedIn(ACTIVITY, activity.getInput().getPayloads(0));
    assertEncodedIn(ACTIVITY, activity.getHeader().getFieldsOrThrow("trace"));
    assertEncodedIn(WORKFLOW, completion.getCommands(0).getUserMetadata().getSummary());
    StartChildWorkflowExecutionCommandAttributes child =
        completion.getCommands(1).getStartChildWorkflowExecutionCommandAttributes();
    assertEncodedIn(workflow(NAMESPACE, "child"), child.getInput().getPayloads(0));
    assertEncodedIn(workflow("child-ns", "child"), child.getHeader().getFieldsOrThrow("trace"));
    assertEncodedIn(
        workflow(NAMESPACE, "child"), completion.getCommands(1).getUserMetadata().getSummary());
    assertEncodedIn(
        workflow(NAMESPACE, "other"),
        completion
            .getCommands(2)
            .getSignalExternalWorkflowExecutionCommandAttributes()
            .getInput()
            .getPayloads(0));
    assertEncodedIn(
        NEXUS, completion.getCommands(3).getScheduleNexusOperationCommandAttributes().getInput());
    assertEncodedIn(NEXUS, completion.getCommands(3).getUserMetadata().getSummary());
    assertEncodedIn(
        WORKFLOW,
        completion
            .getCommands(4)
            .getCompleteWorkflowExecutionCommandAttributes()
            .getResult()
            .getPayloads(0));
    assertEncodedIn(WORKFLOW, completion.getQueryResultsOrThrow("q").getAnswer().getPayloads(0));
  }

  @Test
  public void everyKindOfCommandHasAnEncodingContext() {
    WorkflowRunStorage storage = storage();
    storage.retrieveTask(task(started()), null);
    for (Command.AttributesCase attributes : Command.AttributesCase.values()) {
      // The summary makes the walk enter the command whatever its attributes hold.
      Command.Builder command =
          Command.newBuilder()
              .setUserMetadata(UserMetadata.newBuilder().setSummary(payload("summary")));
      if (attributes != Command.AttributesCase.ATTRIBUTES_NOT_SET) {
        Descriptors.FieldDescriptor field =
            Command.getDescriptor().findFieldByNumber(attributes.getNumber());
        command.setField(field, command.newBuilderForField(field).build());
      }

      RespondWorkflowTaskCompletedRequest completion =
          encoded(storage, RespondWorkflowTaskCompletedRequest.newBuilder().addCommands(command));

      assertNotNull(
          attributes + " should be encoded",
          ContextKeyedCodec.encodedContext(
              completion.getCommands(0).getUserMetadata().getSummary()));
    }
  }

  @Test
  public void aNexusStartedWorkflowsResultIsEncodedInTheCallersContext() {
    WorkflowRunStorage storage = storage();
    storage.retrieveTask(task(nexusStarted()), null);

    RespondWorkflowTaskCompletedRequest completion =
        encoded(
            storage,
            RespondWorkflowTaskCompletedRequest.newBuilder()
                .addCommands(
                    Command.newBuilder()
                        .setCompleteWorkflowExecutionCommandAttributes(
                            CompleteWorkflowExecutionCommandAttributes.newBuilder()
                                .setResult(payloads("result")))));

    assertEncodedIn(
        NEXUS,
        completion
            .getCommands(0)
            .getCompleteWorkflowExecutionCommandAttributes()
            .getResult()
            .getPayloads(0));
  }

  @Test
  public void aNexusStartedWorkflowsCancellationDetailsAreEncodedInTheCallersContext() {
    WorkflowRunStorage storage = storage();
    storage.retrieveTask(task(nexusStarted()), null);

    RespondWorkflowTaskCompletedRequest completion =
        encoded(
            storage,
            RespondWorkflowTaskCompletedRequest.newBuilder()
                .addCommands(
                    Command.newBuilder()
                        .setCancelWorkflowExecutionCommandAttributes(
                            CancelWorkflowExecutionCommandAttributes.newBuilder()
                                .setDetails(payloads("details")))));

    assertEncodedIn(
        NEXUS,
        completion
            .getCommands(0)
            .getCancelWorkflowExecutionCommandAttributes()
            .getDetails()
            .getPayloads(0));
  }

  @Test
  public void aNexusStartedWorkflowsCancellationDetailsDecodeInTheCallersContext() {
    HistoryEvent canceled =
        HistoryEvent.newBuilder()
            .setEventId(5)
            .setEventType(EventType.EVENT_TYPE_WORKFLOW_EXECUTION_CANCELED)
            .setWorkflowExecutionCanceledEventAttributes(
                stored(
                    WorkflowExecutionCanceledEventAttributes.newBuilder()
                        .setDetails(payloads("details")),
                    NEXUS))
            .build();

    PollWorkflowTaskQueueResponse.Builder task = task(nexusStarted(), canceled);
    storage().retrieveTask(task, null);

    assertEquals(
        payloads("details"),
        task.getHistory().getEvents(1).getWorkflowExecutionCanceledEventAttributes().getDetails());
  }

  @Test
  public void aLocalActivityMarkerIsEncodedSoThatItDecodesAgain() {
    WorkflowRunStorage storage = storage();
    storage.retrieveTask(task(started()), null);
    RecordMarkerCommandAttributes marker =
        RecordMarkerCommandAttributes.newBuilder()
            .setMarkerName(LocalActivityMarkerUtils.MARKER_NAME)
            .putDetails(LocalActivityMarkerUtils.MARKER_ACTIVITY_TYPE_KEY, payloads("LocalAct"))
            .putDetails(LocalActivityMarkerUtils.MARKER_ACTIVITY_ID_KEY, payloads("1"))
            .putDetails(LocalActivityMarkerUtils.MARKER_ACTIVITY_RESULT_KEY, payloads("result"))
            .build();

    RecordMarkerCommandAttributes encoded =
        encoded(
                storage,
                RespondWorkflowTaskCompletedRequest.newBuilder()
                    .addCommands(Command.newBuilder().setRecordMarkerCommandAttributes(marker)))
            .getCommands(0)
            .getRecordMarkerCommandAttributes();

    assertEncodedIn(
        WORKFLOW,
        encoded
            .getDetailsOrThrow(LocalActivityMarkerUtils.MARKER_ACTIVITY_TYPE_KEY)
            .getPayloads(0));
    assertEncodedIn(
        WORKFLOW,
        encoded.getDetailsOrThrow(LocalActivityMarkerUtils.MARKER_ACTIVITY_ID_KEY).getPayloads(0));
    assertEncodedIn(
        new ActivitySerializationContext(
            NAMESPACE, WORKFLOW_ID, WORKFLOW_TYPE, "LocalAct", TASK_QUEUE, true),
        encoded
            .getDetailsOrThrow(LocalActivityMarkerUtils.MARKER_ACTIVITY_RESULT_KEY)
            .getPayloads(0));
    PollWorkflowTaskQueueResponse.Builder replayed =
        task(
            started(),
            HistoryEvent.newBuilder()
                .setEventId(5)
                .setEventType(EventType.EVENT_TYPE_MARKER_RECORDED)
                .setMarkerRecordedEventAttributes(
                    MarkerRecordedEventAttributes.newBuilder()
                        .setMarkerName(encoded.getMarkerName())
                        .putAllDetails(encoded.getDetailsMap()))
                .build());
    storage().retrieveTask(replayed, null);
    assertEquals(
        marker.getDetailsMap(),
        replayed.getHistory().getEvents(1).getMarkerRecordedEventAttributes().getDetailsMap());
  }

  @Test
  public void anUpdatesOutcomeAndRejectionAreEncodedInTheContextOfItsNexusCaller()
      throws InvalidProtocolBufferException {
    WorkflowRunStorage storage = storage();
    storage.retrieveTask(
        task(started())
            .addMessages(message(nexusUpdate("accepted")))
            .addMessages(message(nexusUpdate("rejected"))),
        null);

    RespondWorkflowTaskCompletedRequest completion =
        encoded(
            storage,
            RespondWorkflowTaskCompletedRequest.newBuilder()
                .addMessages(
                    message(
                        Acceptance.newBuilder()
                            .setAcceptedRequest(nexusUpdate("accepted"))
                            .build()))
                .addMessages(
                    message(
                        Response.newBuilder()
                            .setMeta(Meta.newBuilder().setUpdateId("accepted"))
                            .setOutcome(Outcome.newBuilder().setSuccess(payloads("result")))
                            .build()))
                .addMessages(
                    message(
                        Rejection.newBuilder()
                            .setRejectedRequest(nexusUpdate("rejected"))
                            .setFailure(applicationFailure("rejected"))
                            .build())));

    assertEncodedIn(
        WORKFLOW,
        completion
            .getMessages(0)
            .getBody()
            .unpack(Acceptance.class)
            .getAcceptedRequest()
            .getInput()
            .getArgs()
            .getPayloads(0));
    assertEncodedIn(
        NEXUS,
        completion
            .getMessages(1)
            .getBody()
            .unpack(Response.class)
            .getOutcome()
            .getSuccess()
            .getPayloads(0));
    Rejection rejection = completion.getMessages(2).getBody().unpack(Rejection.class);
    assertEncodedIn(WORKFLOW, rejection.getRejectedRequest().getInput().getArgs().getPayloads(0));
    assertEncodedIn(
        NEXUS, rejection.getFailure().getApplicationFailureInfo().getDetails().getPayloads(0));
  }

  @Test
  public void anUpdatesOutcomeAfterAReplayIsEncodedInTheContextOfItsNexusCaller()
      throws InvalidProtocolBufferException {
    WorkflowRunStorage storage = storage();
    storage.retrieveTask(
        task(
            started(),
            HistoryEvent.newBuilder()
                .setEventId(5)
                .setEventType(EventType.EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_ACCEPTED)
                .setWorkflowExecutionUpdateAcceptedEventAttributes(
                    WorkflowExecutionUpdateAcceptedEventAttributes.newBuilder()
                        .setAcceptedRequest(nexusUpdate("accepted")))
                .build()),
        null);

    RespondWorkflowTaskCompletedRequest completion =
        encoded(
            storage,
            RespondWorkflowTaskCompletedRequest.newBuilder()
                .addMessages(
                    message(
                        Response.newBuilder()
                            .setMeta(Meta.newBuilder().setUpdateId("accepted"))
                            .setOutcome(Outcome.newBuilder().setSuccess(payloads("result")))
                            .build())));

    assertEncodedIn(
        NEXUS,
        completion
            .getMessages(0)
            .getBody()
            .unpack(Response.class)
            .getOutcome()
            .getSuccess()
            .getPayloads(0));
  }

  @Test
  public void payloadsReturnedToANexusCallerHaveItsContextWithoutACodec() {
    WorkflowRunStorage storage =
        new WorkflowRunStorage(
            NAMESPACE,
            task(),
            SingleWorkerOptions.newBuilder()
                .setDataConverter(DefaultDataConverter.STANDARD_INSTANCE)
                .setExternalStorageRunner(
                    ExternalStorageRunner.create(
                        ExternalStorage.newBuilder().setDriver(driver).build(),
                        NAMESPACE,
                        PayloadCache.disabled(),
                        new NoopScope()))
                .build());
    PollWorkflowTaskQueueResponse.Builder task =
        task(
            HistoryEvent.newBuilder()
                .setEventId(1)
                .setEventType(EventType.EVENT_TYPE_WORKFLOW_EXECUTION_STARTED)
                .setWorkflowExecutionStartedEventAttributes(
                    WorkflowExecutionStartedEventAttributes.newBuilder()
                        .setPropagatedNexusSerializationContext(propagatedNexusContext()))
                .build(),
            HistoryEvent.newBuilder()
                .setEventId(5)
                .setEventType(EventType.EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_ACCEPTED)
                .setWorkflowExecutionUpdateAcceptedEventAttributes(
                    WorkflowExecutionUpdateAcceptedEventAttributes.newBuilder()
                        .setAcceptedRequest(nexusUpdate("accepted")))
                .build());
    task.addMessages(message(nexusUpdate("in-task")));
    storage.retrieveTask(task, null);

    assertEquals(
        NEXUS,
        storage.returnedNexusContext(CompleteWorkflowExecutionCommandAttributes.newBuilder()));
    assertEquals(
        NEXUS, storage.returnedNexusContext(FailWorkflowExecutionCommandAttributes.newBuilder()));
    assertEquals(NEXUS, storage.returnedNexusContext(response("accepted")));
    assertEquals(NEXUS, storage.returnedNexusContext(response("in-task")));
    assertEquals(
        NEXUS,
        storage.returnedNexusContext(
            Rejection.newBuilder().setRejectedRequest(nexusUpdate("rejected"))));
    assertNull(storage.returnedNexusContext(response("from-a-client")));
    assertNull(storage.returnedNexusContext(ScheduleActivityTaskCommandAttributes.newBuilder()));
    assertNull(storage.returnedNexusContext(CancelWorkflowExecutionCommandAttributes.newBuilder()));
  }

  @Test
  public void aResultIsNotReturnedToANexusCallerWhenNoNexusCallerStartedTheRun() {
    WorkflowRunStorage storage = storage();
    storage.retrieveTask(task(started()), null);

    assertNull(
        storage.returnedNexusContext(CompleteWorkflowExecutionCommandAttributes.newBuilder()));
    assertNull(storage.returnedNexusContext(FailWorkflowExecutionCommandAttributes.newBuilder()));
  }

  @Test
  public void aCompletionsReferencesStayPlainWithReferenceEncodingOff() {
    WorkflowRunStorage storage = new WorkflowRunStorage(NAMESPACE, task(), options(false));
    storage.retrieveTask(task(started()), null);

    RespondWorkflowTaskCompletedRequest completion =
        encoded(
            storage,
            RespondWorkflowTaskCompletedRequest.newBuilder()
                .addCommands(
                    Command.newBuilder()
                        .setCompleteWorkflowExecutionCommandAttributes(
                            CompleteWorkflowExecutionCommandAttributes.newBuilder()
                                .setResult(payloads("result")))));

    Payload result =
        completion
            .getCommands(0)
            .getCompleteWorkflowExecutionCommandAttributes()
            .getResult()
            .getPayloads(0);
    assertNotEquals(payload("result"), result);
    assertNull(ContextKeyedCodec.encodedContext(result));
  }

  @Test
  public void aDriverFailingOnALocalActivityTypeFailsTheEncodeAsAStorageFailure() {
    WorkflowRunStorage storage = storage();
    storage.retrieveTask(task(started()), null);
    RespondWorkflowTaskCompletedRequest.Builder completion =
        RespondWorkflowTaskCompletedRequest.newBuilder()
            .addCommands(
                Command.newBuilder()
                    .setRecordMarkerCommandAttributes(
                        RecordMarkerCommandAttributes.newBuilder()
                            .setMarkerName(LocalActivityMarkerUtils.MARKER_NAME)
                            .putDetails(
                                LocalActivityMarkerUtils.MARKER_ACTIVITY_TYPE_KEY,
                                payloads("LocalAct"))));
    options.getExternalStorageRunner().store(completion, null, null, CancellationToken.none());
    driver.failRetrieves(1);

    ExternalStorageException e =
        assertThrows(ExternalStorageException.class, () -> storage.encodeReferences(completion));

    assertEquals(1, driver.injectedFailures.get());
    assertTrue(
        "the driver's error must be the cause, got: " + e.getCause(),
        e.getCause().getMessage().contains("storage unavailable"));
  }

  private WorkflowRunStorage storage() {
    return new WorkflowRunStorage(NAMESPACE, task(), options);
  }

  /** Every payload is stored, and references are encoded if {@code encodeReferences} is set. */
  private SingleWorkerOptions options(boolean encodeReferences) {
    ExternalStorage.Builder storage =
        ExternalStorage.newBuilder().setDriver(driver).setPayloadSizeThreshold(0);
    return SingleWorkerOptions.newBuilder()
        .setDataConverter(
            new CodecDataConverter(
                DefaultDataConverter.STANDARD_INSTANCE, Collections.singletonList(codec)))
        .setExternalStorageRunner(
            ExternalStorageRunner.create(
                (encodeReferences ? storage : plainReferences(storage)).build(),
                NAMESPACE,
                PayloadCache.disabled(),
                new NoopScope()))
        .build();
  }

  /** Stores the payloads of {@code completion} and encodes their references, as the worker does. */
  private RespondWorkflowTaskCompletedRequest encoded(
      WorkflowRunStorage storage, RespondWorkflowTaskCompletedRequest.Builder completion) {
    options.getExternalStorageRunner().store(completion, null, null, CancellationToken.none());
    storage.encodeReferences(completion);
    return completion.build();
  }

  private static void assertEncodedIn(SerializationContext context, Payload payload) {
    assertEquals(ContextKeyedCodec.describe(context), ContextKeyedCodec.encodedContext(payload));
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

  private HistoryEvent nexusStarted() {
    HistoryEvent started = started();
    return started.toBuilder()
        .setWorkflowExecutionStartedEventAttributes(
            started.getWorkflowExecutionStartedEventAttributes().toBuilder()
                .setPropagatedNexusSerializationContext(propagatedNexusContext()))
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

  private static Request nexusUpdate(String updateId) {
    return Request.newBuilder()
        .setMeta(Meta.newBuilder().setUpdateId(updateId))
        .setInput(Input.newBuilder().setName("u").setArgs(payloads("arg")))
        .setPropagatedNexusSerializationContext(propagatedNexusContext())
        .build();
  }

  private static Response.Builder response(String updateId) {
    return Response.newBuilder().setMeta(Meta.newBuilder().setUpdateId(updateId));
  }

  private static PropagatedSerializationContext propagatedNexusContext() {
    return PropagatedSerializationContext.newBuilder()
        .setEndpoint("endpoint")
        .setService("svc")
        .setOperation("op")
        .build();
  }

  private static io.temporal.api.protocol.v1.Message message(Message body) {
    return io.temporal.api.protocol.v1.Message.newBuilder()
        .setId(body.getClass().getSimpleName())
        .setBody(Any.pack(body))
        .build();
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
