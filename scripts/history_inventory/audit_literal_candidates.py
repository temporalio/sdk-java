"""Conservative literal SDK-rule source audit without factory execution or interpretation."""
from pathlib import Path
import collections
import json
import os
import re

stage = Path(os.environ.get("HISTORY_INVENTORY_STAGE", "build/history-corpus/maximal"))
files = [json.loads(line) for line in (stage / "java-syntax.jsonl").read_text().splitlines()]
classes = {c["name"]: {**c, "file": f} for f in files for c in f["classes"]}
canonical = {name.replace("$", "."): name for name in classes}
inventory = json.loads((stage / "inventory.json").read_text())
by_class = collections.defaultdict(list)
for row in inventory["tests"]:
    by_class[row["test_id"].split("#", 1)[0]].append(row)


def resolve(type_name, owner):
    type_name = type_name.removesuffix(".class").strip()
    if owner + "$" + type_name in classes:
        return owner + "$" + type_name
    package = owner.rsplit(".", 1)[0]
    possibilities = {type_name, package + "." + type_name}
    imports = re.findall(r"import\s+(?:static\s+)?([\w.$*]+)\s*;", classes[owner]["file"]["imports"])
    for item in imports:
        if item.endswith(".*"):
            possibilities.add(item[:-2] + "." + type_name)
        else:
            if item.rsplit(".", 1)[-1] == type_name:
                possibilities.add(item)
            elif "." in type_name and item.rsplit(".", 1)[-1] == type_name.split(".", 1)[0]:
                possibilities.add(item + "." + type_name.split(".", 1)[1])
    found = {canonical[p] for p in possibilities if p in canonical}
    return next(iter(found)) if len(found) == 1 else None


results = []
for candidate in json.loads((stage / "literal-default-candidates.json").read_text()):
    owner = candidate["class"]
    test_class = classes[owner]
    registered = [resolve(value, owner) for value in candidate["types"].split(",")]
    reasons = []
    if any(value is None for value in registered):
        reasons.append({"kind": "unresolved_registration", "expression": candidate["types"]})
    workflow_bodies = "\n".join(
        method["body"] for value in registered if value
        for method in classes[value]["methods"])
    workflow_evidence = []
    for value in registered:
        if not value:
            continue
        workflow = classes[value]
        contexts = [value]
        if "$" in value:
            contexts.append(value.rsplit("$", 1)[0])
        for context in contexts:
            for field in classes[context]["fields"]:
                if "static" not in field.get("modifiers", ""):
                    continue
                if not re.search(r"\b" + re.escape(field["name"]) + r"\b", workflow_bodies):
                    continue
                primitive = bool(re.fullmatch(
                    r"(?:boolean|byte|short|int|long|float|double|char|String|Boolean|Integer|Long|Double)",
                    field["type"]))
                immutable = "final" in field["modifiers"] and (
                    primitive or any(token in field["type"] for token in
                                     ["Logger", "Duration", "SearchAttributeKey", "ActivityOptions",
                                      "LocalActivityOptions", "RetryOptions"]))
                if not immutable:
                    reasons.append({
                        "kind": "workflow_reads_static_state_requires_manual_audit",
                        "path": classes[context]["path"], "line": field["line"],
                        "field": field["name"], "type": field["type"],
                        "initializer": field["initializer"],
                    })
        workflow_evidence.append({
            "class": value, "path": workflow["path"], "line": workflow["line"],
            "methods": [{"name": m["name"], "line": m["line"]} for m in workflow["methods"]],
        })
    if re.search(r"\b(?:System\.(?:currentTimeMillis|nanoTime)|Thread\.sleep|UUID\.randomUUID|new Random)\b", workflow_bodies):
        reasons.append({"kind": "workflow_nondeterministic_or_blocking_api_requires_scope_audit"})
    methods = []
    for row in by_class[owner]:
        if row["status"] in {"export_enabled", "approved_diagnostic_exclusion"}:
            continue
        extra = []
        relevant = "\n".join(
            m["body"] for m in test_class["methods"]
            if m["name"] == row["test_id"].split("#", 1)[1])
        if any("Ignore" in a for a in row["annotations"]):
            extra.append({"kind": "original_test_ignored", "annotations": row["annotations"]})
        if re.search(r"assumeFalse\([^;]*useExternalService|assumeTrue\([^;]*!.*useExternalService", relevant, re.S):
            extra.append({"kind": "original_test_explicitly_disables_external_server"})
        dynamic = [c for c in row["configuration_calls"] if any(
            part in c["select"] for part in
            ["newWorker", "registerWorkflowImplementation", "setDataConverter", "setInterceptors"])]
        if dynamic:
            extra.append({"kind": "test_changes_worker_or_registration", "evidence": dynamic})
        if re.search(r"Nondeterminism|NonDeterminism|PotentialDeadlock|TMPRL1101", relevant):
            extra.append({"kind": "test_asserts_replay_or_deadlock_failure_requires_manual_audit"})
        if any(x in owner for x in ["LongRunning", "LargeHistory", "LongWorkflowHistory", "Stress"]):
            extra.append({"kind": "resource_scope_requires_explicit_coordination",
                          "path": row["source_path"], "line": row["line"]})
        methods.append({
            "test_id": row["test_id"], "path": row["source_path"], "line": row["line"],
            "status": "literal_factory_candidate" if not reasons and not extra else "needs_specific_audit",
            "reasons": reasons + extra,
        })
    results.append({
        **candidate, "workflow_source_evidence": workflow_evidence, "methods": methods,
        "audit_scope": "Direct registered workflow bodies and referenced owner statics; unresolved transitive helpers remain review obligations",
    })
(stage / "literal-source-audit.json").write_text(json.dumps(results, indent=2) + "\n")
print(json.dumps({
    "classes": len(results),
    "method_statuses": dict(collections.Counter(m["status"] for r in results for m in r["methods"])),
    "reason_counts": dict(collections.Counter(reason["kind"] for r in results for m in r["methods"] for reason in m["reasons"])),
}, indent=2))
