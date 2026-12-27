# Approved Java/Kotlin corpus replay

CI replays reviewed original histories, not a newly recorded test run. The SDK
under test comes from this checkout. Historical test/workflow implementations
come from their exact recorded SDK commits and are compiled against their
producing published SDK artifacts before running against the candidate.

## Trust and pin sequencing

The workflow reads `.github/history-corpus-revision.txt` and checks out only
`temporalio/sdk-history-corpus` at that full commit. A tag, branch, missing pin,
or placeholder fails. Source pins in `java/sources.json` may name only
`temporalio/sdk-java`; each documented ref must fetch to the exact recorded
source commit. Source commits are not reconstructed from patches.

Before enabling or landing the CI change:

1. Publish and retain the reviewed SDK capture/factory source ref. The initial
   release uses source commit
   `aa020f4a62d42e616ff9d8639cac0137436a3ec9`, parent upstream `v1.42.0`
   (`9fb5bfc614a3aec043e6a704c2fc99421834b6d0`). Its local ref is
   `refs/heads/history-corpus/releases/1.42.0-first`; it must be available from
   the documented trusted SDK remote before remote replay can work.
2. Land the separately reviewed Java/Kotlin corpus, containing original final
   bytes and their case index.
3. Replace the pending corpus pin with that actual reviewed corpus commit.
   Do not invent a commit or add a conditional skip while it is pending.

The first set is produced only by published SDK `1.42.0`. Older experiments and
the supplied historical SDK checkout are not release provenance for this set.
Spring Boot and Spring AI integration tests are explicitly scope-exempt.

## Equivalent replay commands

With Java 21 running Gradle, Java 17 available for historical compilation and
execution, and a real local cleanup server at `127.0.0.1:7333`:

```sh
python3 scripts/history_ci.py validate /path/to/corpus/java
python3 scripts/history_ci.py fetch-sources /path/to/corpus/java
./gradlew --no-daemon --max-workers=2 \
  -I scripts/history_replay.gradle historyReplayInputs
python3 scripts/history_corpus.py replay /path/to/corpus/java \
  --compile-classpath build/history-replay-inputs/producing-classpath.txt \
  --classpath build/history-replay-inputs/candidate-classpath.txt \
  --kotlin-compiler-classpath build/history-replay-inputs/kotlin-compiler-classpath.txt \
  --java "$JAVA17_HOME/bin/java" --javac "$JAVA17_HOME/bin/javac" \
  --target 127.0.0.1:7333 --work build/history-replay
python3 scripts/history_ci.py strict-report \
  /path/to/corpus/java build/history-replay/report.json
```

Use a fresh replay output directory. The build task resolves the producing SDK
and Kotlin compiler separately from the current SDK JARs. Provenance records
dependency hashes, compiler commands, SDK code-source identities, application
bytecode fingerprints and per-case results. A different producer release needs
an explicit matching `-PhistoryProducingSdk=...` build input.

The final-byte case index includes manifests, JSON and lossless protobuf files.
Every indexed case must be discovered exactly once and every replay result must
be `pass`. There is no expected-failure list, broad skip, or live export step.
The real CLI server is used only because official worker cleanup may contact
the service; workers are never started to poll or produce workflows during
replay. The workflow checksum-pins its CLI archive and shuts down its owned
process. It never uses the embedded Java test server.

For local validation against an unmodified disposable upstream checkout,
`-PhistoryHarnessSdkRoot=/path/to/harness/sdk` supplies only the required replay
infrastructure sources. This does not replace the candidate's SDK implementation.
The production CI job uses its own checkout and needs no such override.

## Reproduce capture, separately from CI

After documented SDK source refs are durably available:

```sh
python3 scripts/history_capture.py /path/to/corpus/java \
  --repository . --work build/history-recapture
./gradlew --no-daemon --max-workers=2 \
  -Pkotlin.compiler.execution.strategy=in-process \
  -p scripts/history_capture \
  -PhistoryWork="$PWD/build/history-recapture" \
  -PhistoryTarget=127.0.0.1:7333 captureJava captureKotlin verifyArtifacts
```

Run capture with JDK 17 and the separately managed, checksum-verified real local
server documented by the corpus release. The script fetches existing documented
commits and extracts plain source archives; it does not patch workflow logic,
create replacement implementations, or bundle Git history.
Only passing tests publish. Capture is not part of the SDK replay CI job.
