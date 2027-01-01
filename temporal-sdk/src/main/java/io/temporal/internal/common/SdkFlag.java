package io.temporal.internal.common;

/**
 * SdkFlag represents a flag used to help version the sdk internally to make breaking changes in
 * workflow logic.
 */
public enum SdkFlag {
  UNSET(0),
  /*
   * Changes behavior of GetVersion to not yield if no previous call existed in history.
   */
  SKIP_YIELD_ON_DEFAULT_VERSION(1),
  /*
   * Changes behavior of GetVersion to never yield.
   *
   * Enabled: 1.34.0
   */
  SKIP_YIELD_ON_VERSION(2),
  /*
   * Changes behavior of CancellationScope to cancel children in a deterministic order.
   */
  DETERMINISTIC_CANCELLATION_SCOPE_ORDER(3),
  /*
   * Changes behavior of Workflow.await(duration, condition) to cancel the timer if the
   * condition is resolved before the timeout.
   *
   * Enabled: 1.40.0
   */
  CANCEL_AWAIT_TIMER_ON_CONDITION(4),
  /*
   * Changes replay behavior of GetVersion to wait for the matching marker event before executing
   * the callback.
   *
   * Introduced: 1.36.0
   *
   * Enabled: 1.40.0
   *
   * Bug: https://github.com/temporalio/sdk-java/issues/2796
   */
  VERSION_WAIT_FOR_MARKER(5),
  /*
   * Schedules detected Async stub calls on workflow threads, like Async lambdas. This preserves
   * command ordering when equivalent Async calls take different execution paths, such as a stub
   * method reference versus a lambda that invokes the same stub method.
   *
   * Introduced: 1.41.0
   *
   * Enabled: (pending)
   *
   * Bug: https://github.com/temporalio/sdk-java/issues/2989
   */
  SCHEDULE_ASYNC_STUB_OPERATIONS(6),
  /*
   * Resolves skipped mutable-side-effect invocations after all command events in their replayed
   * workflow task have been applied. An invocation still waiting for a marker at that point
   * cancels its replay placeholder and returns the cached value. This lets its callback run at
   * that task's workflow time, before the next task advances time or delivers signals.
   *
   * Eligibility is determined when each invocation is created. Enabling the flag on a later
   * task must not retime earlier invocations whose placeholders are still pending.
   *
   * Introduced: 1.41.0
   *
   * Enabled: (pending)
   *
   * Bug: https://github.com/temporalio/sdk-java/issues/3163
   */
  MUTABLE_SIDE_EFFECT_REPLAY_RECOVERY(7),
  /*
   * Changes behavior of Promise.allOf to fail if an input promise had already failed before the
   * call.
   *
   * Enabled: (pending)
   *
   * Bug: https://github.com/temporalio/sdk-java/issues/2046
   */
  FAIL_ALL_OF_ON_COMPLETED_FAILURE(8),
  UNKNOWN(Integer.MAX_VALUE);

  private final int value;

  SdkFlag(int value) {
    this.value = value;
  }

  public boolean compare(int i) {
    return value == i;
  }

  public static SdkFlag getValue(int id) {
    SdkFlag[] as = SdkFlag.values();
    for (int i = 0; i < as.length; i++) {
      if (as[i].compare(id)) return as[i];
    }
    return SdkFlag.UNKNOWN;
  }

  public int getValue() {
    return value;
  }
}
