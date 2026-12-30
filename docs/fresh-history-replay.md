# Fresh history replay

`./gradlew --no-daemon --max-workers=2 freshHistory -PtestServer=dev-server`
captures histories from `@ExportHistory`-annotated JUnit tests in the SDK,
Kotlin, and testing modules. This is an advisory PR check, not a corpus publisher or an
approved-corpus replay. It needs a JDK (21 in CI), Python 3.10+, and the
repository's normal Gradle dependencies and dev server. Use a fresh work path
with `-PfreshHistoryWork=...` when repeating the check. To inspect a focused
capture locally, use Gradle's `--tests` on the module's capture task, for example:

```sh
./gradlew :temporal-sdk:freshHistoryCapture -PtestServer=dev-server \
  -PfreshHistoryWork=build/fresh-timer --tests 'io.temporal.workflow.TimerTest'
```

That command only captures. Run `freshHistory` for the full strict replay check.

The annotation on a compiled test is the enrollment rule. Select the same
annotations and local dev-server profile for release collection; use the
packaged artifact rather than the checkout SDK for the producing runtime in
that context. This PR lane does not configure a release publisher.

Capture requires passing JUnit outcomes for all enrolled methods. Capture or
publication errors fail the Gradle test task. Individual tests may export no
histories, including when a run has no completed workflow task and therefore
no durable commands to replay. The lane fails if the aggregate export is
empty. Embedded-server-only tests are not enrolled.

`WorkflowStubRespectRunIdTest#terminateFollowFirstRunId`,
`SyncTest#testWorkflowTermination`, and
`WorkflowClosedRunningActivityTest#activitySeesActivityNotExistException`
remain ordinary tests. The SDK does not currently replay the histories they
produce with a final `WORKFLOW_EXECUTION_TERMINATED` event. The last test
is parameterized; enrollment is at method level, so its cancellation and
timeout instances are also outside export.

Replay uses the checkout-built application test classes and the same SDK
build, with at most two live replay JVMs and a fresh application classloader
and replay session per factory/configuration group. Each raw case must pass;
there is no deduplication, replay allowlist, corpus pin, or backfill. Captures
and bytecode are local build outputs and are not uploaded in CI. Ordinary
Gradle `test` runs do not enable export.
