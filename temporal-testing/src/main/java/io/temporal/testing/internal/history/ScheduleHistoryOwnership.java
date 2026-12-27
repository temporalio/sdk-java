package io.temporal.testing.internal.history;

import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.schedule.v1.ScheduleActionResult;
import io.temporal.api.workflowservice.v1.CreateScheduleRequest;
import io.temporal.api.workflowservice.v1.DeleteScheduleRequest;
import io.temporal.api.workflowservice.v1.DescribeScheduleRequest;
import io.temporal.api.workflowservice.v1.DescribeScheduleResponse;
import io.temporal.api.workflowservice.v1.PatchScheduleRequest;
import io.temporal.api.workflowservice.v1.UpdateScheduleRequest;
import java.util.*;

/** Schedule executions are accepted only through an exact attempt-owned, quiescent schedule. */
final class ScheduleHistoryOwnership {
  private final String attempt;
  private final Map<String, Owned> schedules = new LinkedHashMap<>();

  private static final class Owned {
    final CreateScheduleRequest create;
    final Set<String> actions = new LinkedHashSet<>();
    final Set<WorkflowExecution> executions = new LinkedHashSet<>();
    long actionCount;
    boolean finalSnapshot;
    boolean deleted;

    Owned(CreateScheduleRequest create) {
      this.create = create;
    }
  }

  ScheduleHistoryOwnership(String attempt) {
    this.attempt = attempt;
  }

  private void checkAttempt(String observed) {
    if (!attempt.equals(observed)) {
      throw new IllegalArgumentException(
          "Schedule observation belongs to another capture attempt.");
    }
  }

  private static String key(String namespace, String id) {
    if (namespace.isEmpty() || id.isEmpty()) {
      throw new IllegalArgumentException(
          "Schedule ownership requires exact namespace and schedule ID.");
    }
    return namespace + "\n" + id;
  }

  synchronized void created(String observed, CreateScheduleRequest request) {
    checkAttempt(observed);
    if (request.getRequestId().isEmpty()) {
      throw new IllegalArgumentException("Successful schedule creation requires its request ID.");
    }
    String key = key(request.getNamespace(), request.getScheduleId());
    if (schedules.containsKey(key)) {
      throw new IllegalArgumentException("Repeated schedule ownership/generation is ambiguous.");
    }
    if (!request.getSchedule().getState().getPaused()) {
      throw new IllegalArgumentException("Schedule capture requires original paused schedules.");
    }
    schedules.put(key, new Owned(request));
  }

  synchronized boolean owns(String namespace, String id) {
    return schedules.containsKey(key(namespace, id));
  }

  synchronized void patched(String observed, PatchScheduleRequest request) {
    checkAttempt(observed);
    if (!owns(request.getNamespace(), request.getScheduleId())
        || !request.getPatch().getUnpause().isEmpty()) {
      throw new IllegalArgumentException(
          "Unowned/unpaused schedule mutation is outside capture scope.");
    }
    schedules.get(key(request.getNamespace(), request.getScheduleId())).finalSnapshot = false;
  }

  synchronized void updated(String observed, UpdateScheduleRequest request) {
    checkAttempt(observed);
    if (!owns(request.getNamespace(), request.getScheduleId())
        || !request.getSchedule().getState().getPaused()) {
      throw new IllegalArgumentException(
          "Unowned/unpaused schedule update is outside capture scope.");
    }
    schedules.get(key(request.getNamespace(), request.getScheduleId())).finalSnapshot = false;
  }

  synchronized void described(
      String observed,
      DescribeScheduleRequest request,
      DescribeScheduleResponse response,
      boolean finalSnapshot) {
    checkAttempt(observed);
    Owned owned = schedules.get(key(request.getNamespace(), request.getScheduleId()));
    if (owned == null || owned.deleted) {
      throw new IllegalArgumentException(
          "Unowned or stale schedule description cannot supply roots.");
    }
    if (!response.getSchedule().getState().getPaused()) {
      throw new IllegalArgumentException(
          "Unpaused schedules have no bounded final action snapshot.");
    }
    for (ScheduleActionResult action : response.getInfo().getRecentActionsList()) {
      WorkflowExecution execution = action.getStartWorkflowResult();
      if (execution.getWorkflowId().isEmpty() || execution.getRunId().isEmpty()) {
        throw new IllegalArgumentException("Schedule action lacks concrete workflow/run IDs.");
      }
      owned.actions.add(
          action.getScheduleTime().toString()
              + "\n"
              + action.getActualTime().toString()
              + "\n"
              + execution.getWorkflowId()
              + "\n"
              + execution.getRunId());
      owned.executions.add(execution);
    }
    owned.actionCount = response.getInfo().getActionCount();
    if (owned.actions.size() > owned.actionCount) {
      throw new IllegalArgumentException("Schedule action count regressed or ownership changed.");
    }
    if (finalSnapshot) {
      if (response.getInfo().getBufferSize() != 0 || owned.actionCount != owned.actions.size()) {
        throw new IllegalArgumentException(
            "Incomplete schedule action accounting; capture is blocked.");
      }
      owned.finalSnapshot = true;
    }
  }

  synchronized void deleted(String observed, DeleteScheduleRequest request) {
    checkAttempt(observed);
    Owned owned = schedules.get(key(request.getNamespace(), request.getScheduleId()));
    if (owned == null || !owned.finalSnapshot) {
      throw new IllegalArgumentException(
          "Schedule deletion lacks an owned complete prior snapshot.");
    }
    owned.deleted = true;
  }

  synchronized List<DescribeScheduleRequest> pendingSnapshots() {
    List<DescribeScheduleRequest> requests = new ArrayList<>();
    for (Owned owned : schedules.values()) {
      if (!owned.deleted) {
        requests.add(
            DescribeScheduleRequest.newBuilder()
                .setNamespace(owned.create.getNamespace())
                .setScheduleId(owned.create.getScheduleId())
                .build());
      }
    }
    return requests;
  }

  synchronized List<Map<String, Object>> evidence() {
    List<Map<String, Object>> result = new ArrayList<>();
    for (Owned owned : schedules.values()) {
      if (!owned.finalSnapshot) {
        throw new IllegalArgumentException("Schedule has no final complete owned snapshot.");
      }
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("capture_attempt", attempt);
      item.put("namespace", owned.create.getNamespace());
      item.put("schedule_id", owned.create.getScheduleId());
      item.put("create_request_id", owned.create.getRequestId());
      item.put("action_count", owned.actionCount);
      List<Map<String, String>> runs = new ArrayList<>();
      for (WorkflowExecution execution : owned.executions) {
        Map<String, String> run = new LinkedHashMap<>();
        run.put("workflow_id", execution.getWorkflowId());
        run.put("run_id", execution.getRunId());
        runs.add(run);
      }
      item.put("executions", runs);
      result.add(item);
    }
    return result;
  }

  synchronized Map<String, Set<WorkflowExecution>> executions() {
    evidence();
    Map<String, Set<WorkflowExecution>> result = new LinkedHashMap<>();
    for (Owned owned : schedules.values()) {
      result
          .computeIfAbsent(owned.create.getNamespace(), ignored -> new LinkedHashSet<>())
          .addAll(owned.executions);
    }
    return result;
  }
}
