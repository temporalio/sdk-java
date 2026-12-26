# Java corpus coverage and validation

The maintained strict opt-in set contains 37 supported Java core SDK integration
test methods, not the full Java, Kotlin, Spring, or contrib test suites. Adding a
marker is not evidence that its histories replay successfully.

## Behavior groups

The original eight-method seed covers remote/local activities, side effects,
timers, continue-as-new, asynchronous children, signals and signal-with-start.
The expanded set adds:

- Typed/untyped/asynchronous updates, validators and update-handler failures,
  update-with-local-activities and update-with-start.
- Workflow ID conflict policies, workflow initialization success/failure,
  polymorphic workflow dispatch and cancellation.
- Remote/local activity failures and retry markers.
- Generic/Optional payloads, signal/query serialization and local-activity/query
  consistency.
- Memo upsert with the original explicitly reconstructed worker interceptor.
- Two synchronous Nexus scenarios with mandatory captured endpoint inputs.

Queries, activities and Nexus handlers run in the original integration tests.
History replay checks their durable workflow consequences; it does not
re-execute those client assertions, queries, activities or handlers.

## Accounting

The recorded breadth experiment included the now-excluded reset diagnostic:
38 distinct current-checkout method definitions and 61 histories. These historical
counts are preserved as experiment evidence, not the maintained selection count.
All methods eventually passed on the real dev server:
the initial run had eight setup failures after a SQLite `interrupted (9)` store
fault, and the unchanged eight methods passed after restarting the owned server
with the CI SQLite pragmas. Both attempts remain recorded.

| Producing input | Capture-passing added definitions | Added histories | Producing replay | Checkout replay | Latest replay |
|---|---:|---:|---|---|---|
| Released SDK `1.26.2` | 20 of 21 attempted | 21 | 21 pass | 21 pass | 21 pass |
| Released SDK `1.29.0` | 25 of 25 attempted | 27 | 26 pass, 1 fail | 26 pass, 1 fail | 26 pass, 1 fail |
| Released SDK `1.31.0` | 27 of 27 attempted | 30 | 29 pass, 1 fail | 29 pass, 1 fail | 29 pass, 1 fail |
| Current checkout, including seed | 38 of 38 unique definitions | 61 | Same as checkout | 60 pass, 1 fail | 60 pass, 1 fail |

The supplied checkout is the unchanged SDK implementation based on
`6d09a341c14daeddf9b3795cd43721de770fec2c`, reporting wire version `1.38.0`
and build version `1.38.0-SNAPSHOT`. It is not the later published 1.38.0 release.
Latest validation uses published `1.41.1` artifacts separately.

All successfully captured histories were attempted. No failure was whitelisted,
converted into a pass, repaired, or silently skipped. The same application
bytecode was used across each producing/candidate/latest runtime comparison.

Counting a definition as replay-eligible only when **all** its retained histories
pass every target gives 37 current definitions. Including the prior eight-method
release seed, complete release-validated coverage is 28 definitions on `1.26.2`,
32 on `1.29.0`, and 34 on `1.31.0`. These counts are neither runnable-instance
counts nor history counts.

## Reset diagnostic

`UpdateTest.testUpdateResets` is excluded from the maintained strict export
selection. Its `@Test`, original test/workflow bodies and SDK replay behavior are
unchanged. The diagnostic captures are not fully replay-eligible:

- On `1.26.2`, the original integration test fails its reset update-order
  assertion. That failed test exports no histories.
- In current, `1.29.0` and `1.31.0` captures, the reset successor history passes.
  The original, terminated run fails the stock replayer at event 16,
  `EVENT_TYPE_WORKFLOW_EXECUTION_TERMINATED`, with an
  `InternalWorkflowTaskException` caused by
  `IllegalArgumentException: Unexpected event`.
- The failure reproduces on the producing SDKs, checkout runtime and published
  `1.41.1`; it is not repaired by choosing the latest runtime.

The runner reports each original/successor separately and continues after a
case failure, while retaining a nonzero overall result. Passing successors are
not discarded merely because their factory group also contains a failure.
`case_results` and `compiled_groups` in replay reports preserve the individual
outcomes and bytecode provenance.

Exact case paths, concrete run IDs, exceptions, original release/source commits,
dependency hashes and logs are in
`build/history-corpus/breadth/coverage.json` and its referenced reports.
The original captures and their actual failure statuses remain unchanged.
Both the failed original terminated runs and the passing successors are retained;
removing the export marker does not remove either run or its per-case result.

## Explicit exclusions and configuration limits

- Missing release methods or classes are not replaced by current source or
  current recordings. Older Nexus rule/endpoint differences are current-only
  until separately audited.
- Parameterized versioning tests change workflow implementation options and need
  factories preserving those values; their 51 lexical `@Test` occurrences are
  not automatically 51 replay-eligible cases.
- Extra/inherited per-test rules, rule methods and `RuleChain` are fail-closed.
  `@ClassRule` workflows reading a live static test environment are not opted in.
- Mutable workflow-global counters/signals, deliberately nondeterministic cases,
  implementation-swapping tests and embedded/time-skipping-only scenarios are
  excluded.
- Signed-payload/custom-converter cases with extra rules, external payload
  stores and semantic interceptors need faithful configuration/restore support;
  they are not marked simply because a default-factory replay might pass.
- Server-side schedules and independently constructed service clients are outside
  the current rule-owned start observer scope. Unit/API-validation-only tests,
  many worker lifecycle tests, and tests creating no durable workflow commands
  do not automatically yield corpus cases.

The inventory in `build/history-corpus/breadth-audit-before.json` counts lexical
`@Test` occurrences by suite. It is an audit index, not a claim that every entry
is an applicable or collected integration scenario.
