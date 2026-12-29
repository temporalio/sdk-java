# Candidate-only history replay CI

The draft workflow `.github/workflows/history-replay.yml` replays the reviewed
Java/Kotlin corpus against the candidate SDK built from the current checkout.
It does not collect new histories or modify SDK workflow implementations.
The proposed corpus is [sdk-history-corpus#13](https://github.com/temporalio/sdk-history-corpus/pull/13).

## Activation gate

`.github/history-corpus-revision.txt` intentionally contains a pending placeholder.
The workflow fails closed before checking out corpus data until a separately
reviewed change supplies the full approved corpus commit SHA. Opening this draft
does not activate a production corpus pin or make the replay workflow a required
merge check. Coordinate those changes after corpus review.

## Local replay

With JDK 17 available for historical compilation/replay and JDK 21 for the SDK
build, use the exact reviewed corpus files and their documented SDK source refs:

```sh
python3 scripts/history_ci.py validate "$CORPUS/java/1.42.0"
python3 scripts/history_capture.py "$CORPUS/java/1.42.0" \
  --work "$FRESH_PRODUCER_WORK"
./gradlew --no-daemon --max-workers=2 -p scripts/history_capture \
  -PhistoryWork="$FRESH_PRODUCER_WORK" verifyArtifacts
./gradlew --no-daemon --max-workers=2 -I scripts/history_replay.gradle historyReplayInputs
python3 scripts/history_ci.py replay "$CORPUS/java/1.42.0" \
  --compile-classpath "$FRESH_PRODUCER_WORK/published-replay-classpath.txt" \
  --kotlin-compiler-classpath "$FRESH_PRODUCER_WORK/kotlin-compiler-classpath.txt" \
  --classpath build/history-replay-inputs/candidate-classpath.txt \
  --candidate-revision "$(git rev-parse HEAD)" --require-sdk-version "$CANDIDATE_VERSION" \
  --java "$JDK17/bin/java" --javac "$JDK17/bin/javac" \
  --shards 4 --group-timeout 60 --shard-timeout 600 \
  --target 127.0.0.1:7333 --work "$FRESH_REPLAY_WORK"
```

A real owned loopback Temporal server with namespace `UnitTest` must be available
for official worker cleanup RPCs. Replay does not start workflow or activity
polling, create live Nexus endpoints, or use the embedded test server.
`scripts/history_capture.py` materializes committed historical inputs; only the
canonical harness's `verifyArtifacts` task is used. No capture task runs.

## Compilation and isolation

Producing SDK artifacts are historical compiler inputs, not a second replay
target or substitutes on the candidate runtime classpath. The canonical harness
resolves the original test dependencies, including OpenTracing's MockTracer and
Jaeger fixtures. The candidate graph includes its own Workflow Streams and
OpenTracing projects.

Historical Java sources and required helpers compile once per source revision.
Kotlin sources compile once per recorded compatible compiler/argument selection,
using the producing Kotlin version. These outputs are shared within the current
run, never a durable cross-run application cache or a corpus/release artifact.

The JVM pool defaults to four concurrent processes. Each shard loads the
candidate SDK and session ABI once. Every factory/environment/Nexus-endpoint
group receives fresh application classes, an execution thread and a
`ReplayFactory.Session`, closed before results are accepted. Historical support
classes remain in the group loader to preserve package-private helper calls.
SDK version/code-source, namespace and explicit endpoint checks remain enabled.

Different recorded environment profiles never share a process. The audited
`GlobalTracerTest` factory registers a library process-global tracer and therefore
gets an isolated one-group JVM within the same concurrency bound. It still
replays normally; this is not a failure exception or whitelist.

Group execution and cleanup have a deadline, as does each shard. A timed-out
group terminates its JVM rather than reusing possibly contaminated state.
Reports account for every assigned case, including unreported cases after a
crash or timeout. Strict validation rejects skips, missing/duplicate outcomes,
shard errors and failures.

`--seed` changes group ordering and shard assignment for state-leak checks. Use
a fresh work directory for every invocation. Reports separate historical and
launcher compilation, replay wall time and entrypoint time. Measure checkout,
dependency setup and candidate build separately; local warm-cache timings are
not hosted CI measurements. Diagnostic uploads omit compiled output and source
trees.
