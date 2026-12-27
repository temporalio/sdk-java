# Owned schedule capture

Schedule discovery is opt-in through
`ReplayFactory.WithOwnedSchedules`. It does not use namespace visibility or
guess run IDs. It is limited to reviewed, sequential tests with a provable final
quiescent state; manual triggers/backfills are not rewritten.

The collector records ownership only after a successful `CreateSchedule` RPC
with an exact namespace, schedule ID, and creation request ID in this capture
attempt. Concrete workflow/run IDs come only from that owned schedule's
`DescribeSchedule` recent actions. It takes a final read-only snapshot before
forwarding deletion.

A final snapshot must be paused, have an explicitly enabled limited-action budget
of zero, or have an empty execution spec with no calendars, intervals, or cron
expressions. A default zero is not an exhausted budget. It must have no buffered
actions or outstanding mutation/trigger RPCs, and account for every reported
action. Action identity excludes eventually consistent workflow status,
so a status update does not create an extra action. Missing run IDs, unowned or
stale schedules, repeated ownership generations, non-quiescent state, and
truncated action accounting block the entire capture. They are not interpreted
as no-history results. A later mutation invalidates the prior final snapshot.

Each case retains attempt ownership and concrete execution evidence in its
manifest. Histories still require a completed workflow task and a passing final
test lifecycle. The JSON, protobuf, and payload bytes are not normalized.

Still-automatic schedules and schedules with unaccounted actions remain
explicitly blocked. Supporting them requires a stronger complete ownership
snapshot, not a visibility scan or a scenario change.
