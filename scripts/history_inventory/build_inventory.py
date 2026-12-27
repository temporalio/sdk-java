"""Source-evidence inventory; pending review is never a proved exclusion."""
from pathlib import Path
import collections
import hashlib
import json
import os
import re
import subprocess

ROOT = Path(os.environ.get("HISTORY_INVENTORY_ROOT", Path.cwd()))
STAGE = Path(os.environ.get("HISTORY_INVENTORY_STAGE", ROOT / "build/history-corpus/maximal"))
REVISION = os.environ.get("HISTORY_INVENTORY_REVISION") or subprocess.check_output(
    ["git", "rev-parse", "HEAD"], text=True).strip()
IGNORE_PRIOR_DECISIONS = os.environ.get("HISTORY_INVENTORY_IGNORE_PRIOR_DECISIONS") == "True"
files = []
for language in ["java", "kotlin"]:
    for line in (STAGE / (language + "-syntax.jsonl")).read_text().splitlines():
        row = json.loads(line)
        if row.get("source_sha256") != hashlib.sha256((ROOT / row["path"]).read_bytes()).hexdigest():
            raise ValueError("Stale syntax facts; rerun discovery: " + row["path"])
        row["language"] = language
        files.append(row)
classes = {c["name"]: {**c, "file": f} for f in files for c in f["classes"]}
simple_names = collections.defaultdict(list)
for name in classes:
    simple_names[name.rsplit(".", 1)[-1].rsplit("$", 1)[-1]].append(name)
TESTS = {"Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate", "Theory"}
SETUP = {"Before", "After", "BeforeEach", "AfterEach", "BeforeAll", "AfterAll"}
FIXTURES = [
    "SDKTestWorkflowRule", "TestWorkflowRule", "TestWorkflowEnvironment",
    "TestWorkflowExtension", "TestServer", "TestServicesStarter", "TestActivityEnvironment",
]
PRODUCER = re.compile(
    r"(?:^|\.)(?:start|execute|signalWithStart|startUpdateWithStart|executeUpdateWithStart|"
    r"startWorkflowExecution|signalWithStartWorkflowExecution|resetWorkflowExecution|"
    r"executeMultiOperation|createSchedule|newWorkflowStub|newUntypedWorkflowStub)$")
SYNTHETIC = re.compile(r"TestHistoryBuilder|HistoryBuilder|new HistoryEvent|setHistory\(")


def ann_names(annotations):
    return {
        re.match(r"@(?:\w+:)?([\w.]+)", a).group(1).split(".")[-1]
        for a in annotations
    }


def resolve_type(value, owner):
    value = re.sub(r"<.*>", "", value).strip().split("(", 1)[0]
    if value in classes:
        return value
    package = owner.rsplit(".", 1)[0]
    if package + "." + value in classes:
        return package + "." + value
    matches = simple_names.get(value.rsplit(".", 1)[-1], [])
    return matches[0] if len(matches) == 1 else None


def context(owner):
    result, pending = [], [owner]
    while pending:
        name = pending.pop()
        if name not in classes or name in result:
            continue
        result.append(name)
        base = resolve_type(classes[name].get("extends", ""), name)
        if base:
            pending.append(base)
        if "$" in name:
            pending.append(name.rsplit("$", 1)[0])
    return result


def reachable(owner, method):
    contexts = context(owner)
    methods = collections.defaultdict(list)
    for name in contexts:
        for item in classes[name]["methods"]:
            methods[item["name"]].append((name, item))
    queue = [(owner, method)]
    queue += [(name, item) for name in contexts for item in classes[name]["methods"]
              if ann_names(item["annotations"]) & SETUP or item["name"] == "<init>"]
    found, seen = [], set()
    while queue:
        name, item = queue.pop()
        key = (name, item["name"], item["line"])
        if key in seen:
            continue
        seen.add(key)
        found.append((name, item))
        for call in item["calls"]:
            selected = call["select"].rsplit(".", 1)[-1]
            if "." not in call["select"] or call["select"].startswith(("this.", "super.")):
                queue += methods.get(selected, [])
    return found


rows = []
for file in files:
    if not re.search(r"/src/[^/]*test[^/]*/", file["path"], re.I):
        continue
    for cls in file["classes"]:
        for method in cls["methods"]:
            if not (ann_names(method["annotations"]) & TESTS):
                continue
            owner = cls["name"]
            chain = context(owner)
            fields = [(name, field) for name in chain for field in classes[name]["fields"]]
            calls = [
                {"path": classes[name]["path"], "method": item["name"], **call}
                for name, item in reachable(owner, method) for call in item["calls"]
            ]
            initializers = "\n".join(str(field["initializer"]) for _, field in fields)
            fixture_types = sorted({
                fixture for fixture in FIXTURES
                if any(fixture in (field["type"] + " " + str(field["initializer"]))
                       for _, field in fields)
                or any(fixture in call["select"] for call in calls)
            })
            workflow_fields = [
                {"owner": name, **field} for name, field in fields
                if any(marker in field["type"] for marker in
                       ["Workflow", "Worker", "Client", "Rule", "Extension", "Environment"])
                or any(marker in str(field["initializer"]) for marker in FIXTURES)
            ]
            rules = [
                {"owner": name, **field} for name, field in fields
                if ann_names(field["annotations"]) & {"Rule", "ClassRule", "RegisterExtension"}
            ]
            evidence = [call for call in calls if PRODUCER.search(call["select"])]
            body = "\n".join(item["body"] for _, item in reachable(owner, method))
            config_text = initializers + "\n" + body
            spring = any("SpringBootTest" in a for name in chain
                         for a in classes[name]["annotations"])
            if "SDKTestWorkflowRule" in fixture_types:
                backend = "real_server_capable_via_existing_external_service_mode"
            elif re.search(r"setUseExternalService\s*\(\s*true|ExternalServiceTestConfigurator", config_text):
                backend = "explicit_external_configuration_present_review_effective_target"
            elif fixture_types or spring:
                backend = "current_fixture_default_embedded_requires_real_server_feasibility_audit"
            else:
                backend = "no_fixture_backend_identified"
            timers = [
                call for call in calls
                if re.search(r"(?:sleep|registerDelayedCallback|setInitialTime|setUseTimeskipping|lockTimeSkipping)", call["select"])
            ]
            configs = [
                call for call in calls
                if re.search(r"(?:setWorkflowTypes|setWorkflowClientOptions|setWorkerFactoryOptions|"
                             r"setWorkerOptions|setNamespace|registerWorkflowImplementation|"
                             r"setDataConverter|setInterceptors|newWorker|setUseExternalService)", call["select"])
            ]
            existing = "ExportHistory" in ann_names(method["annotations"])
            test_id = owner + "#" + method["name"]
            reasons = []
            if existing:
                status = "export_enabled"
                reasons.append("Committed export annotation; validation receipts tracked separately")
            elif not IGNORE_PRIOR_DECISIONS and test_id == "io.temporal.workflow.updateTest.UpdateTest#testUpdateResets":
                status = "approved_diagnostic_exclusion"
                reasons.append("Original terminated run fails stock replay at event16; raw original/successor diagnostics preserved")
            elif file["language"] == "kotlin" and (fixture_types or evidence):
                status = "pending_kotlin_replay_source_and_configuration_audit"
                reasons.append("Kotlin history producer candidate; original release source, fixtures and replay configuration require audit")
            elif any(r["type"] != "SDKTestWorkflowRule" or "ClassRule" in ann_names(r["annotations"])
                     for r in rules) and (fixture_types or evidence):
                status = "pending_alternate_fixture_or_rule_lifecycle_audit"
                reasons.append("Original rule/extension configuration is not the supported single SDKTestWorkflowRule lifecycle")
            elif "SDKTestWorkflowRule" in fixture_types:
                status = "pending_factory_and_behavior_audit"
                reasons.append("Existing real-server path; literal registrations/options, workflow state and test-specific behavior still require review")
            elif fixture_types or spring:
                status = "pending_real_server_fixture_audit"
                reasons.append("Original fixture/backend must be audited; embedded recordings are not authorized")
            elif evidence:
                status = "pending_direct_or_helper_driver_audit"
                reasons.append("Workflow/client-shaped call found without supported collector fixture; inspect actual receiver/driver")
            elif SYNTHETIC.search(config_text):
                status = "synthetic_or_replay_only_source_evidence"
                reasons.append("History builder/replay source evidence, no discovered real-server workflow fixture")
            else:
                status = "no_history_start_proof_in_discovered_local_call_graph"
                reasons.append("No workflow fixture/start evidence found; unresolved cross-class helpers are not proof of no history")
            providers = [
                {"path": classes[name]["path"], "line": item["line"], "annotations": item["annotations"],
                 "name": item["name"], "body": item["body"]}
                for name in chain for item in classes[name]["methods"]
                if "Parameters" in ann_names(item["annotations"])
            ]
            variants = [a for a in method["annotations"] if "Parameters" in a]
            variants += [a for name in chain for a in classes[name]["annotations"]
                         if any(word in a for word in ["RunWith", "Parameterized", "ActiveProfiles", "SpringBootTest"])]
            rows.append({
                "test_id": test_id, "module": file["path"].split("/src/", 1)[0],
                "language": file["language"], "source_path": file["path"], "line": method["line"],
                "source_sha256": hashlib.sha256((ROOT / file["path"]).read_bytes()).hexdigest(),
                "annotations": method["annotations"], "signature_parameters": method["parameters"],
                "class_context": chain, "fixture_types": fixture_types, "fixture_fields": workflow_fields,
                "rules": rules, "backend_assessment": backend, "status": status, "reasons": reasons,
                "start_or_driver_evidence": evidence, "configuration_calls": configs,
                "time_control_evidence": timers, "variant_annotations": variants,
                "variant_provider_evidence": providers, "instance_count": None,
                "instance_count_reason": "Definition inventory; parameter/provider expansion must be confirmed by test discovery/runtime receipts",
            })

decisions = {} if IGNORE_PRIOR_DECISIONS else json.loads(
    (Path(__file__).parent / "decisions.json").read_text())
for row in rows:
    decision = decisions.get(row["test_id"])
    if decision:
        row["status"] = decision["status"]
        row["reasons"] = [decision["reason"]]
        row["reviewed_evidence"] = decision["evidence"]
    for exception in decisions.get("__approved_scope_exceptions__", []):
        if row["module"] in exception["modules"]:
            row["producer_assessment_before_scope_exception"] = row["status"]
            row["approved_scope_exception"] = exception["reason"]
            if row["status"] != "not_a_workflow_history_producer":
                row["status"] = exception["status"]
            row["reasons"].append(exception["reason"])

summary = {
    "source_revision": REVISION,
    "working_tree_status": ("Materialized immutable source archive"
                            if os.environ.get("HISTORY_INVENTORY_ARCHIVE") == "True"
                            else subprocess.check_output(["git", "status", "--porcelain"], text=True)),
    "java_ast_files": sum(f["language"] == "java" for f in files),
    "kotlin_psi_files": sum(f["language"] == "kotlin" for f in files),
    "test_definitions": len(rows), "export_enabled": sum(row["status"] == "export_enabled" for row in rows),
    "status_counts": dict(collections.Counter(row["status"] for row in rows)),
    "backend_counts": dict(collections.Counter(row["backend_assessment"] for row in rows)),
    "module_counts": dict(collections.Counter(row["module"] for row in rows)),
    "completeness": "All tracked Java/Kotlin src test source files parsed; pending evidence rows are not exclusions or completed producer proof",
}
(STAGE / "inventory.json").write_text(json.dumps({"summary": summary, "tests": rows}, indent=2) + "\n")
(STAGE / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
candidate_classes = collections.defaultdict(list)
for row in rows:
    if row["status"] == "pending_factory_and_behavior_audit":
        candidate_classes[row["test_id"].split("#", 1)[0]].append(row)
candidates = []
for owner, methods in candidate_classes.items():
    fields = [f for f in methods[0]["fixture_fields"] if f["type"] == "SDKTestWorkflowRule"]
    initializer = fields[0]["initializer"] if len(fields) == 1 else ""
    match = re.search(r"\.setWorkflowTypes\((.*?)\)\s*(?:\.|$)", initializer, re.S)
    if not match or not re.fullmatch(
            r"\s*[\w.$]+\.class(?:\s*,\s*[\w.$]+\.class)*\s*", match.group(1)):
        continue
    setters = re.findall(r"\.(set\w+|registerSearchAttribute)\(", initializer)
    if any(name not in {
            "setWorkflowTypes", "setActivityImplementations", "setTestTimeoutSeconds",
            "setUseTimeskipping"} for name in setters):
        continue
    candidates.append({
        "class": owner, "path": methods[0]["source_path"], "types": match.group(1),
        "definitions": len(methods), "methods": [r["test_id"].split("#", 1)[1] for r in methods],
    })
(STAGE / "literal-default-candidates.json").write_text(json.dumps(candidates, indent=2) + "\n")
print(json.dumps(summary, indent=2))
