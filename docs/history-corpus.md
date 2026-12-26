# SDK test history corpus

This opt-in SDK test infrastructure captures original histories from passing tests
against a separately configured, real local Temporal dev server. Normal tests are
unchanged. The embedded Java test server and time-skipping environments are not
capture backends. Cloud endpoints, TLS, custom channels, custom headers and credential providers
are rejected.

## Opt in a test

Add a public, zero-argument factory to committed test sources and annotate each
compatible test method:

```java
public static class HistoryReplayFactory implements ReplayFactory {
  @Override
  public Session create() {
    return ReplaySessions.defaults(ParentWorkflow.class, ChildWorkflow.class);
  }
}

@Test
@ExportHistory(HistoryReplayFactory.class)
public void testParent() {
  // Existing test code, using SDKTestWorkflowRule.
}
```

The types above are in `io.temporal.testing.internal.history`; this is internal
SDK test infrastructure, not a supported public SDK feature.

One factory must support every collected execution from that test, including
children and continue-as-new, retry and cron successors. For nondefault converters,
interceptors, workflow implementation factories or worker options, implement a
`ReplayFactory.Session` explicitly. Construct a `WorkflowClient`, `WorkerFactory`
and unstarted `Worker`, register the original implementations, and call
`worker.replayWorkflowExecution(history)`. Close the factory and service stubs
in the session's `close`. Do not start a worker, fetch live histories, execute
new workflows, or construct `TestWorkflowEnvironment` during replay. The official
worker cleanup API can contact the configured real dev server.

Expose the actual configured client namespace through `Session.namespace()`.
The runner checks it against every case's manifest before replay, because
workflows can observe their namespace. `ReplaySessions.defaults` uses the SDK
test namespace `UnitTest`, not the client library's generic `default` namespace.

For the selected standard SDK tests, default data converters and workflow/worker
implementation options are unchanged. The only intentionally omitted worker
interceptor is the source-audited `TracingWorkerInterceptor`: its diagnostic trace
is filtered during replay and it forwards workflow command/callback inputs and
results unchanged. Its original-test teardown assertions still run during
capture. This is not a general rule to drop interceptors; any semantic converter,
codec, plugin or interceptor requires an explicit compatible factory.
Selected tests do not override worker/cache options. Activity implementations,
live polling settings and JUnit timeouts are not needed because replay polls no
live workflow or activity tasks. Original workflow start/retry/search
attribute/memo settings remain in the saved history.

Factories must not depend on live test instances, fixtures, credentials, process
global workflow state, or capture-time closures. Tests that switch incompatible
implementations/configurations for the same workflow type must not opt in.
Deliberately nondeterministic/deadlocking workflows and tests that delete their
executions before collection are excluded.

### Nexus endpoint input

Nexus factories must explicitly accept the effective endpoint captured from the
test rule:

```java
public static class HistoryReplayFactory implements ReplayFactory.WithNexusEndpoint {
  @Override
  public Session create(String endpoint) {
    return NexusReplaySessions.create(endpoint, "TestNexusService1", TestNexus.class);
  }
}
```

Capture persists `nexus_endpoint` from `SDKTestWorkflowRule.getNexusEndpoint()`,
not from workflow history. The runner passes this recorded value directly to
the factory and isolates histories with different endpoint configurations.
`NexusReplaySessions` configures the normal workflow implementation's default
and per-service `NexusServiceOptions`, matching the test rule's registration.
It neither creates a live endpoint/service nor infers configuration from events.
Missing endpoint input, an endpoint passed to a non-Nexus factory, or mixed
endpoint configurations fail clearly. Non-Nexus factories require no endpoint.

## Collect

### Coverage accounting

See [coverage and validation](history-corpus-coverage.md) for the audited suite
selection, current/release matrix, and the explicitly scoped reset diagnostic.

The reset-only selection validated at `b9341794` contains 37 supported method
definitions. Additional opt-ins require their own capture/replay receipts; source
discovery counts are not validation counts.
Opt-ins cover the seed activity/timer/child/signal cases plus update validation,
update failures, asynchronous and typed/untyped updates, update-with-start,
activity retry/failure, cancellation, query/local-activity interactions, generic
and Optional payloads, polymorphic dispatch, workflow initialization, memo upsert,
client conflict policies, and focused synchronous Nexus operations.

`UpdateTest.testUpdateResets` remains an ordinary integration test but is excluded
from strict history export because its original terminated run fails stock replay.
Its original captures, passing successors and exact failures remain diagnostic
artifacts; they are not whitelisted or rewritten.

### Additional fixture and language boundaries

The internal `JupiterHistoryExport` adapter is explicitly registered on supported
JUnit5 classes with `@ExtendWith`. Their `TestWorkflowExtension` fixtures must
select a real local server explicitly in capture mode; there is no global
embedded-to-real substitution. Histories stage before fixture transport cleanup.
Public `TestWatcher` outcomes include setup, body and per-test cleanup failures.
Publication runs in `AfterAll`, so a publication error fails the container instead
of becoming an ignored watcher exception. Additional extensions, class lifecycle
methods, automatic extension discovery and ambiguous fixtures fail closed.

JUnit4 tests may retain an audited passive `TestName` diagnostic rule only with
explicit ordering: the SDK rule has a lower `@Rule(order=...)` value and wraps
the diagnostic's entire lifecycle. Unordered, outer, arbitrary, class and method
rules remain unsupported.

Kotlin factories declare the exact producing compiler in
`@ExportHistory(..., kotlinCompilerVersion = "1.9.24")`. Replay requires a separate
producing artifact classpath and `--kotlin-compiler-classpath FILE`. The compiler
version is checked, every tool JAR is hashed, and the committed Kotlin source is
compiled to Java 8 bytecode before candidate execution. Java is never substituted
for a historical Kotlin workflow. Preserve custom converters and worker options
explicitly with `ReplaySessions.withConfiguration`.

For independent all-module source discovery, see
[`scripts/history_inventory/README.md`](../scripts/history_inventory/README.md).
Its pending-review rows are not exclusions or claims of maximal validated coverage.

Java Spring integration tests in `temporal-spring-boot-autoconfigure` and
`contrib/temporal-spring-ai` are explicitly exempt from history export by scope
decision. Their test IDs and source/producer
evidence remain in discovery with an approved scope-exception label; do not treat
that label as evidence of embedded-only behavior or replay incompatibility.
Original Spring tests and backend defaults are unchanged. No Spring capture
adapter or substitute replay context is part of this approach.

Count these separately:

- **Opted-in definitions:** methods carrying the annotation; this alone is not
  replay validation.
- **Current validated:** the original test passes on the configured real server,
  contributes a history with a completed workflow task, and all retained histories
  pass the requested runtime targets.
- **Release validated:** the original method/workflow exists at that release,
  passes using its actual release SDK, and its histories pass producing/candidate
  replay. A current opt-in never implies released coverage.

Parameterized instances and concrete histories are separate counts. One method
can create several runs; some runs may be omitted because no workflow task
completed. Histories capture durable workflow behavior, not re-execution of
client assertions, queries, activities, or Nexus handlers during replay.

Do not opt in fixtures whose workflow decisions depend on mutable process-global
state, tests that deliberately swap implementations or cause nondeterminism,
embedded-only tests, server-side schedule starts outside the observer scope,
or extra-rule/`@ClassRule` fixtures. Parameterized versioning flags, custom
converters/codecs and semantic interceptors need factories reproducing their
actual configuration. External payload stores remain unsupported.

Supply an existing dev-server endpoint. The collector does not download or start
a server and does not require a particular dev-server implementation. For example,
start a Temporal CLI dev server in another terminal:

```sh
temporal server start-dev --port 7333 --http-port 7343 \
  --namespace UnitTest --search-attribute CustomKeywordField=Keyword
```

Commit the tests, replay factories, support sources, scripts and Gradle
configuration before collecting. Capture checks these paths against `HEAD`,
including staged and nonignored new files. The SDK implementation itself may
have changes.

```sh
USE_EXTERNAL_SERVICE=true \
TEMPORAL_SERVICE_ADDRESS=127.0.0.1:7333 \
TEMPORAL_TEST_HISTORY_DIR="$PWD/build/history-corpus/fresh" \
./gradlew --offline --max-workers=2 :temporal-sdk:test \
  --tests 'io.temporal.workflow.ContinueAsNewNoArgsTest'
```

`TEMPORAL_TEST_HISTORY_DIR` enables capture. A JVM property
`temporal.test.historyDir`, when supplied to the **test JVM**, takes precedence.
Only annotated methods using `SDKTestWorkflowRule` are collected. Use Gradle's
`--rerun-tasks` or a fresh output location when repeating an otherwise up-to-date
test task.

Capture observes successful start, signal-with-start, reset and update-with-start
RPCs made through that rule's service stubs. Other independently constructed
clients, subprocesses, schedules, and broader-scoped fixtures are outside the
capture scope. All history pages are fetched using the concrete run ID, then
recorded child starts and successor IDs are followed recursively.

Histories are staged after the test body and JUnit `@After` methods, before
rule-owned stubs close. Publication happens only after that rule's lifecycle and
its teardown checks succeed. Failed or skipped tests discard staged cases.
Capture requires exactly one `SDKTestWorkflowRule` field and rejects all additional
per-test `@Rule` fields/methods, including inherited rules and `RuleChain`.
An inner rule cannot observe an outer rule's later cleanup failure; ambiguous
rule configurations therefore fail closed, with the affected declarations in the
error. Class/suite-scoped fixtures are outside the per-test capture scope.
Collection failures fail the test rather than silently dropping cases.

Open executions contribute their current history prefix, without waiting,
terminating workflows, or advancing time. Executions with no completed workflow
task contribute no replay case.

## Case format

```text
<destination>/<producing-sdk-version>/<recipe-sha256>/<history-protobuf-sha256>/
  manifest.json
  history.json
  history.pb
```

The manifest records the producing SDK version, immutable test-source commit,
test method identity, factory class, replay environment, namespace, workflow type,
workflow ID, concrete run ID, closed status and both history checksums.
Endpoint-aware factories additionally record the effective `nexus_endpoint`.
`history.json` is the SDK's original full history JSON serialization.
`history.pb` preserves the original fetched protobuf messages, including payload
bytes and unknown fields; replay uses this lossless representation.

Every fresh history variant is retained until replay. Only byte-identical repeats
of the same recipe share a directory. Complete case directories are moved into
place atomically. Ignore `.staging-*` directories left by interrupted processes.
The corpus does not contain Git history or copies of workflow implementations.
External payload-store capture/restoration is not implemented: do not opt in
tests using external payload stores, including in-memory stores, until they have
an explicit capture/restore implementation. Never use S3/GCS/private credentials.

## Replay against a candidate SDK

Build the candidate SDK and resolve its test dependencies, without running its
test suite:

```sh
./gradlew --offline --max-workers=2 :temporal-sdk:historyReplayClasspath
python3 scripts/history_corpus.py replay build/history-corpus/fresh \
  --target 127.0.0.1:7333 \
  --work build/history-corpus/replay-candidate
```

For historical releases, compile the committed original application/test classes
with the producing release's artifact classpath, then run that unchanged bytecode
against the candidate:

```sh
python3 scripts/history_corpus.py replay build/history-corpus/release-cases \
  --compile-classpath build/history-corpus/producing-release-classpath.txt \
  --classpath build/history-corpus/replay-classpath.txt \
  --require-sdk-version 1.38.0 \
  --target 127.0.0.1:7333 \
  --work build/history-corpus/replay-historical
```

Use the candidate's actual version for `--require-sdk-version`, not the newest
available release tag. The SDK checkout's normal Git-based versioning determines
its development version.

The orchestration script requires Python 3.12 or later. Use a new `--work`
directory per invocation. `--repository` selects the local SDK
Git object database; every recorded source commit must be available there.
`--java` and `--javac` select the toolchain. Use a JDK supporting `--release 8`.
The candidate checkout currently requires JDK 21 to build its multi-release JAR,
while the replay source itself is Java 8-compatible.

The runner extracts only committed test/support sources and compiles the recorded
factory and historical workflow/helper sources with Java 8 bytecode compatibility.
`--compile-classpath` selects the producing SDK artifacts and is checked against
each group's recorded producing version. Run separately per producing release.
Omit it to compile against the runtime classpath, for example for current cases
or a separate source-compatibility diagnostic.

Each factory group runs in a separate JVM using **only** its newly compiled
application/test classes and the candidate `--classpath`. Compiler-only SDK jars
are never appended to the runtime. Current test classes are excluded. Committed
factory configuration helpers take precedence over candidate helpers; only the
collection/launcher ABI comes from the current infrastructure. SDK implementation
classes must not appear in the application output, and the loaded SDK and service
classes' code-source locations are checked against the runtime classpath.

Reports record classpath file hashes, SDK origins, compiler and runtime toolchains,
the producing compilation SDK version, application bytecode fingerprints and exact
compiler/runtime commands. Version checks and code-source checks prevent old
SDK classes from silently shadowing the candidate.

Historical harness helpers may implement older internal interfaces that no longer
compile against the candidate, even though their unused methods do not affect
workflow replay. Producing-artifact compilation tests Java binary compatibility;
success does **not** claim those helpers have current-source compatibility.
Compilation errors and runtime linkage errors, including `AbstractMethodError`,
are explicit failures. The runner never rewrites a workflow, inserts an SDK shim,
falls back to current workflow code, or automatically whitelists a failure.

Replay consumes only saved histories and constructs no Java test server, but it
is not guaranteed to be fully offline: official `WorkerFactory` cleanup can call
`GetSystemInfo` and `ShutdownWorker`. Supply a real local dev-server endpoint
with `--target` or `TEMPORAL_SERVICE_ADDRESS`; there is no implicit target.
These cleanup RPCs do not fetch histories or create workflow executions.
Every case in a
factory group is attempted even if another case fails. Load/compilation failures
are reported separately from case-scoped replay failures. Logs and a group-level
`report.json` remain under `--work`; any failed group gives a nonzero exit status.
No failure is automatically whitelisted.

Validate fresh cases twice: once against the producing release's actual SDK,
then against the current candidate. `--require-sdk-version VERSION` additionally
checks the loaded SDK version. A historical run must use that release's original
tests/workflows; only collection plumbing and compatible replay factories may be
backported. Never produce an older-version case with newer workflow logic.

Only replay trusted corpora: committed factories and workflows execute local
code. Old test sources may need dependencies documented by their original release.

## Publication planning

After all fresh cases replay successfully, create a read-only deduplication plan:

```sh
python3 scripts/history_corpus.py dedup build/history-corpus/fresh \
  --against /path/to/approved/java \
  --output build/history-corpus/deduplication.json
```

This does not publish, delete, rewrite or import any case. SDK version, source
commit and test identity do not themselves distinguish equivalent cases.
Equivalence requires matching the committed non-engine source dependency
superset, factory, namespace, recorded Nexus endpoint, replay environment and
conservative history structure.
The superset includes tests, support code, dependency/build configuration and
other repository files, excluding only the core SDK and service-client
implementation under test. Unrelated edits can prevent deduplication, but
unresolved dependencies outside one test module are not silently ignored.
This intentionally avoids interpreting arbitrary Java factories.

Only event timestamps and server task IDs are normalized. IDs/relationships,
identities, payloads, command durations, failures, SDK flags, marker control data
and unknown JSON attributes remain significant. Protobuf unknown fields or missing
source commits make comparisons unresolved. Unproved comparisons are retained
and reported with reasons. These rules deliberately miss duplicates rather than
discard uncertain coverage.

The parent corpus workflow owns central imports. Fresh cases, reports, toolchains
and experiment artifacts belong under the SDK's ignored `build/history-corpus`.

### Historical source archives

When running a capture-only backport from a plain source archive inside the
workspace, set `TEMPORAL_TEST_HISTORY_SOURCE_REVISION` to its full local committed
backport SHA and `TEMPORAL_TEST_HISTORY_SOURCE_ROOT` to the extracted archive.
Every scoped source file is checked against that Git commit, including unexpected
extra files. The SDK repository's object database must contain the commit.
`TEMPORAL_TEST_HISTORY_EXPECTED_SDK_VERSION` optionally checks the producing SDK
loaded by the test JVM. Old Java releases use `USE_DOCKER_SERVICE=true` for their
existing external-server mode; provide that flag as well as the modern
`USE_EXTERNAL_SERVICE=true`. Both flags are recorded for source reconstruction.
