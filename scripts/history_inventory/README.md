# Java history-producer discovery

Run from the repository root with a JDK and the pinned Kotlin compiler/PSI
dependency classpath written as a platform-separated list of JAR files:

```sh
python3 scripts/history_inventory/discover.py \
  --java-home "$JAVA_HOME" \
  --kotlin-parser-classpath build/history-corpus/maximal/kotlin-parser-jars.txt
```

The tools parse all tracked Java and Kotlin files under `src`, including helpers
and alternate module/test source sets. They do not initialize fixtures, connect
to servers, execute tests, interpret arbitrary factories, or generate workflows.
Java uses the public compiler tree API; Kotlin uses its pinned compiler PSI.
The discovery helpers use Java 8 source syntax but compile against the installed
JDK compiler API, which is not included in `javac --release 8`'s Java SE API image.

To inventory a different immutable release without carrying over another
release's failure or eligibility decisions, first materialize its plain source
archive and pass explicit inputs:

```sh
python3 scripts/history_inventory/discover.py \
  --java-home "$JAVA_HOME" \
  --kotlin-parser-classpath /path/to/pinned-kotlin-parser-classpath.txt \
  --source-root /path/to/original-release-archive \
  --source-revision FULL_RELEASE_COMMIT \
  --output build/history-corpus/release-inventory \
  --ignore-prior-decisions
```

The Git commit supplies the tracked input list; source hashes refer to the
selected archive. Test classification includes all source sets whose names
contain `test`, case-insensitively, including `jackson3Tests` and
`virtualThreadTests`. Source definitions and their parameter-provider evidence
remain separate from actual captured instances. Prior-release exclusions are
not automatically evidence about a new release.

Outputs are under `build/history-corpus/maximal`:

- `inventory.json`: source method definitions, fixture/backend evidence, local
  helper/start calls, configuration, time control, and test-level review status.
- `runnable-variants.json`: concrete/inherited runnable-ID candidates and
  parameter-provider evidence. Definitions and provider expressions are not
  counted as executed instances.
- `literal-source-audit.json`: focused source evidence for literal-registration
  candidates, including original workflow references and state/control concerns.
  This is a review aid, not an automatic eligibility decision.
- `discovery-receipt.json`: source revision, exact commands, JDK versions, tool
  hashes, and parser dependency hashes. Nonempty parser diagnostics fail discovery.

Every syntax input is hashed. Analysis rejects stale syntax facts if the source
has changed. The inventory records dirty working-tree state separately from its
base commit; use a clean committed source snapshot for publication evidence.

**Pending audit is neither a concrete exclusion nor proof of a history producer.**
In particular, no fixture/start proof in the local syntactic call graph does not
rule out unresolved cross-class drivers. Review those rows before claiming
complete producer accounting. The structural candidate scan does not replace
source/configuration review or actual capture and producing/candidate replay.

`decisions.json` keeps explicit test-level findings and approved scope exceptions
separate from syntactic candidates. Spring integration scope exceptions retain
the original producer assessment and evidence rather than calling every exempt
test a history producer or a non-producer.
