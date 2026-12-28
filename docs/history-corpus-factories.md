# Java/Kotlin 1.42.0 replay factory source

This release source ref is one collection/replay-factory commit directly on
original `v1.42.0` (`9fb5bfc614a3aec043e6a704c2fc99421834b6d0`), not a merge
of collection batches. Original workflow/test implementations and their
configuration remain unchanged. Opt-in capture markers and explicit factories
are combined into a single source tree; collection uses the reviewed real-server,
exact-host-outcome and quiescent-schedule guards.

Replay tooling is independently pinned at
`history-corpus/tooling/java-replay-10bfac65`; this factory ref does not replace
or update that tool ref, SDK main, or production corpus pins.

## Manifest source semantics

- `source_revision` is the exact fetchable source of the workflow implementation,
  compatible replay factory and reconstruction inputs used by the replay runner.
- When a previously captured history is repinned to this equivalent source tree,
  `capture_source_revision` records its actual original capture-source commit.
  It is provenance only, not an extra source-fetch requirement.
- A fresh capture records its actual capture source. If capture and replay source
  are the same, an absent `capture_source_revision` means `source_revision` also
  identifies capture source.
- Producing SDK release, workflow/run IDs, payloads, history JSON and history
  protobuf remain those actually recorded. Repinning does not assert that old
  recordings were produced from this combined commit.

Old capture commits need not stay fetchable after separately approved ref cleanup:
the recorded SHA preserves provenance, while the combined release ref supplies
the equivalent implementations and factories required for replay.

Some opt-in methods are diagnostic capture scenarios rather than strict corpus
cases. Corpus case indexes, not the presence of an export annotation, determine
which histories passed both producing-SDK and candidate-SDK strict replay.

No hostname replacement or other privacy transformation is authorized by source
repinning. Original captures and raw failure receipts remain separate from any
publication candidate.
