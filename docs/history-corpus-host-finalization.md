# Exact host outcome finalization

Ordinary export keeps its existing lifecycle guards. A test with an unordered
`TestName` diagnostic rule can instead use a separate worker quarantine and
host-side outcome reconciliation. This mode does **not** authorize arbitrary
`RuleChain`, `@ClassRule`, or additional semantic rules.

`scripts/history_capture_host.py` owns a fresh work directory and a random
capture-session UUID for one original mapped test. It invokes the canonical
Gradle `Test` task, not a replacement test runner. The SDK worker writes only to
the session's quarantine; it cannot write promoted output in this mode.

After the actual Gradle process finishes, finalization requires:

- Exit code zero and fresh final JUnit XML.
- No failed, skipped, or suite/cleanup-error outcomes.
- Exactly one final result for each runner class/method-instance identity.
- An exact identity match for every quarantined manifest, without parameter-name
  normalization or guessing.
- The same fresh capture-session UUID in every candidate.
- Valid original JSON/protobuf checksums and an explicit quarantine policy.

The whole input set is validated before any promoted directory is created.
Promotion copies original files byte-for-byte and writes a
`host-finalization.json` receipt containing instance evidence and file hashes.
Old attempts, duplicate identities, missing results, corrupted bytes, and
failed/skipped/ambiguous outcomes remain quarantined. They are not whitelisted.

Example, after preparing the immutable source recipe and starting its real
local server:

```sh
python3 scripts/history_capture_host.py \
  --source-provenance /path/to/source-provenance.json \
  --test-id 'original.TestClass#originalMethod' \
  --target 127.0.0.1:7333 \
  --work build/history-host-attempt
```

Use a new work directory each time. The wrapper creates its session internally;
callers do not reuse session IDs or JUnit output from another attempt.
`scripts/history_finalize.py` is the validation/promotion implementation, not a
way to override runner failures.

Both producing-SDK and candidate-SDK replay remain required after promotion,
followed by publication planning and strict replay of the final staged bytes.
