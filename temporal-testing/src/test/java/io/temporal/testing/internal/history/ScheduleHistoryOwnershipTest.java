package io.temporal.testing.internal.history;

import static org.junit.jupiter.api.Assertions.*;

import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.WorkflowExecutionStatus;
import io.temporal.api.schedule.v1.*;
import io.temporal.api.workflowservice.v1.*;
import org.junit.jupiter.api.Test;

class ScheduleHistoryOwnershipTest {
  private static final String ATTEMPT = "current-attempt";

  private static CreateScheduleRequest create() {
    return CreateScheduleRequest.newBuilder()
        .setNamespace("UnitTest")
        .setScheduleId("owned-schedule")
        .setRequestId("successful-create-request")
        .setSchedule(Schedule.newBuilder().setState(ScheduleState.newBuilder().setPaused(true)))
        .build();
  }

  private static DescribeScheduleRequest describe() {
    return DescribeScheduleRequest.newBuilder()
        .setNamespace("UnitTest")
        .setScheduleId("owned-schedule")
        .build();
  }

  private static DescribeScheduleResponse snapshot(long count, String run) {
    return DescribeScheduleResponse.newBuilder()
        .setSchedule(Schedule.newBuilder().setState(ScheduleState.newBuilder().setPaused(true)))
        .setInfo(
            ScheduleInfo.newBuilder()
                .setActionCount(count)
                .addRecentActions(
                    ScheduleActionResult.newBuilder()
                        .setStartWorkflowResult(
                            WorkflowExecution.newBuilder()
                                .setWorkflowId("workflow")
                                .setRunId(run))))
        .build();
  }

  @Test
  void rootsRequireExactOwnedCreationAndCompleteSnapshotBeforeDeletion() {
    ScheduleHistoryOwnership ownership = new ScheduleHistoryOwnership(ATTEMPT);
    ownership.created(ATTEMPT, create());
    ownership.described(ATTEMPT, describe(), snapshot(1, "concrete-run"), true);
    ownership.deleted(
        ATTEMPT,
        DeleteScheduleRequest.newBuilder()
            .setNamespace("UnitTest")
            .setScheduleId("owned-schedule")
            .build());
    assertEquals("successful-create-request", ownership.evidence().get(0).get("create_request_id"));
    assertEquals(1, ownership.executions().get("UnitTest").size());
    assertEquals(
        "concrete-run", ownership.executions().get("UnitTest").iterator().next().getRunId());
    assertThrows(
        IllegalArgumentException.class,
        () -> ownership.described(ATTEMPT, describe(), snapshot(1, "concrete-run"), true));
  }

  @Test
  void unownedStaleDuplicateAndMissingRunIdsAreRejected() {
    ScheduleHistoryOwnership ownership = new ScheduleHistoryOwnership(ATTEMPT);
    assertThrows(
        IllegalArgumentException.class,
        () -> ownership.described(ATTEMPT, describe(), snapshot(1, "run"), true));
    assertThrows(IllegalArgumentException.class, () -> ownership.created("old-attempt", create()));
    ownership.created(ATTEMPT, create());
    assertThrows(IllegalArgumentException.class, () -> ownership.created(ATTEMPT, create()));
    assertThrows(
        IllegalArgumentException.class,
        () -> ownership.described("old-attempt", describe(), snapshot(1, "run"), true));
    assertThrows(
        IllegalArgumentException.class,
        () -> ownership.described(ATTEMPT, describe(), snapshot(1, ""), true));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ownership.described(
                ATTEMPT,
                describe().toBuilder().setNamespace("unowned-namespace").build(),
                snapshot(1, "run"),
                true));
  }

  @Test
  void incompleteActionListsAndBufferedOrUnpausedSchedulesFailClosed() {
    ScheduleHistoryOwnership ownership = new ScheduleHistoryOwnership(ATTEMPT);
    ownership.created(ATTEMPT, create());
    ownership.described(ATTEMPT, describe(), snapshot(2, "one-of-two"), false);
    assertThrows(IllegalArgumentException.class, ownership::evidence);
    assertThrows(
        IllegalArgumentException.class,
        () -> ownership.described(ATTEMPT, describe(), snapshot(2, "one-of-two"), true));
    ScheduleHistoryOwnership buffered = new ScheduleHistoryOwnership(ATTEMPT);
    buffered.created(ATTEMPT, create());
    DescribeScheduleResponse response =
        snapshot(1, "run").toBuilder()
            .setInfo(snapshot(1, "run").getInfo().toBuilder().setBufferSize(1))
            .build();
    assertThrows(
        IllegalArgumentException.class,
        () -> buffered.described(ATTEMPT, describe(), response, true));
  }

  private static DescribeScheduleResponse automaticSnapshot(ScheduleState state) {
    return snapshot(1, "run").toBuilder()
        .setSchedule(
            Schedule.newBuilder()
                .setState(state)
                .setSpec(
                    ScheduleSpec.newBuilder()
                        .addInterval(
                            IntervalSpec.newBuilder()
                                .setInterval(
                                    com.google.protobuf.Duration.newBuilder().setSeconds(1)))))
        .build();
  }

  @Test
  void onlyExplicitExhaustedBudgetOrProvenEmptySpecCanReplacePausedState() {
    ScheduleHistoryOwnership ownership = new ScheduleHistoryOwnership(ATTEMPT);
    ownership.created(ATTEMPT, create());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ownership.described(
                ATTEMPT, describe(), automaticSnapshot(ScheduleState.getDefaultInstance()), true));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ownership.described(
                ATTEMPT,
                describe(),
                automaticSnapshot(
                    ScheduleState.newBuilder()
                        .setLimitedActions(true)
                        .setRemainingActions(1)
                        .build()),
                true));
    ownership.described(
        ATTEMPT,
        describe(),
        automaticSnapshot(
            ScheduleState.newBuilder().setLimitedActions(true).setRemainingActions(0).build()),
        true);
    assertEquals(
        "explicit_limited_actions_exhausted", ownership.evidence().get(0).get("final_quiescence"));
    ScheduleHistoryOwnership empty = new ScheduleHistoryOwnership(ATTEMPT);
    empty.created(ATTEMPT, create());
    empty.described(
        ATTEMPT,
        describe(),
        snapshot(1, "run").toBuilder()
            .setSchedule(Schedule.newBuilder().setSpec(ScheduleSpec.getDefaultInstance()))
            .build(),
        true);
    assertEquals("empty_execution_spec", empty.evidence().get(0).get("final_quiescence"));
  }

  @Test
  void pendingTriggersAndSubsequentMutationsPreventPromotionUntilANewSnapshot() {
    ScheduleHistoryOwnership ownership = new ScheduleHistoryOwnership(ATTEMPT);
    ownership.created(ATTEMPT, create());
    assertTrue(ownership.mutationStarted(ATTEMPT, "UnitTest", "owned-schedule", "trigger"));
    assertThrows(
        IllegalArgumentException.class,
        () -> ownership.described(ATTEMPT, describe(), snapshot(1, "run"), true));
    ownership.mutationFinished(ATTEMPT, "UnitTest", "owned-schedule", "trigger");
    ownership.described(ATTEMPT, describe(), snapshot(1, "run"), true);
    assertTrue(ownership.mutationStarted(ATTEMPT, "UnitTest", "owned-schedule", "update"));
    assertThrows(IllegalArgumentException.class, ownership::evidence);
    assertThrows(
        IllegalArgumentException.class,
        () -> ownership.mutationFinished("old-attempt", "UnitTest", "owned-schedule", "update"));
    ownership.mutationFinished(ATTEMPT, "UnitTest", "owned-schedule", "update");
    assertThrows(IllegalArgumentException.class, ownership::evidence);
    ownership.described(ATTEMPT, describe(), snapshot(1, "run"), true);
    assertEquals(0, ownership.evidence().get(0).get("outstanding_mutations"));
  }

  @Test
  void statusChangesAreNotAdditionalActionsAndMutationInvalidatesFinalSnapshot() {
    ScheduleHistoryOwnership ownership = new ScheduleHistoryOwnership(ATTEMPT);
    ownership.created(ATTEMPT, create());
    DescribeScheduleResponse first = snapshot(1, "run");
    ownership.described(ATTEMPT, describe(), first, false);
    DescribeScheduleResponse completed =
        first.toBuilder()
            .setInfo(
                first.getInfo().toBuilder()
                    .setRecentActions(
                        0,
                        first.getInfo().getRecentActions(0).toBuilder()
                            .setStartWorkflowStatus(
                                WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_COMPLETED)))
            .build();
    ownership.described(ATTEMPT, describe(), completed, true);
    assertEquals(1L, ownership.evidence().get(0).get("action_count"));
    ownership.patched(
        ATTEMPT,
        PatchScheduleRequest.newBuilder()
            .setNamespace("UnitTest")
            .setScheduleId("owned-schedule")
            .build());
    assertThrows(IllegalArgumentException.class, ownership::evidence);
  }
}
