"""Record inherited runnable IDs separately from source definitions and data variants."""
from pathlib import Path
import collections
import json
import os
import re

stage = Path(os.environ.get("HISTORY_INVENTORY_STAGE", "build/history-corpus/maximal"))
files = [json.loads(line) for language in ["java", "kotlin"]
         for line in (stage / (language + "-syntax.jsonl")).read_text().splitlines()]
classes = {c["name"]: {**c, "file": f} for f in files for c in f["classes"]}
simple = collections.defaultdict(list)
for name in classes:
    simple[name.rsplit(".", 1)[-1].rsplit("$", 1)[-1]].append(name)


def annotations(method):
    return {re.match(r"@(?:\w+:)?([\w.]+)", a).group(1).split(".")[-1]
            for a in method["annotations"]}


def parent(name):
    text = classes[name].get("extends", "")
    base = re.sub(r"<.*>", "", text).strip().split("(", 1)[0].split(",", 1)[0]
    if base in classes:
        return base
    package = name.rsplit(".", 1)[0]
    if package + "." + base in classes:
        return package + "." + base
    matches = simple.get(base.rsplit(".", 1)[-1], [])
    return matches[0] if len(matches) == 1 else None


rows = []
abstract = []
for name, cls in classes.items():
    if not re.search(r"/src/[^/]*test[^/]*/", cls["path"], re.I):
        continue
    if "anonymous@" in name or cls.get("kind") not in {"CLASS", "RECORD"}:
        continue
    if "abstract" in cls.get("modifiers", ""):
        abstract.append(name)
        continue
    chain, current, seen = [], name, set()
    while current and current not in seen:
        chain.append(current); seen.add(current); current = parent(current)
    shadowed = set()
    providers = [
        {"class": owner, "source": classes[owner]["path"], "line": method["line"],
         "name": method["name"], "body": method["body"], "annotations": method["annotations"]}
        for owner in chain for method in classes[owner]["methods"]
        if "Parameters" in annotations(method)
    ]
    for owner in chain:
        for method in classes[owner]["methods"]:
            signature = (method["name"], method["parameters"])
            if signature in shadowed:
                continue
            shadowed.add(signature)
            if not annotations(method) & {"Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "Theory"}:
                continue
            rows.append({
                "runnable_id_candidate": name + "#" + method["name"],
                "declaring_id": owner + "#" + method["name"],
                "inherited": owner != name,
                "runnable_source": cls["path"],
                "declaration_source": classes[owner]["path"], "line": method["line"],
                "class_chain": chain,
                "method_parameters": method["parameters"],
                "variant_annotations": [
                    a for context in chain for a in classes[context]["annotations"]
                    if any(word in a for word in ["RunWith", "Parameterized"])
                ] + [a for a in method["annotations"] if "Parameters" in a],
                "parameter_provider_evidence": providers,
                "instance_expansion": "Confirm with public runner discovery/receipts; source ID is not an instance count",
            })
result = {
    "runnable_id_candidates": rows, "abstract_source_classes": abstract,
    "summary": {"candidate_ids": len(rows), "inherited_ids": sum(r["inherited"] for r in rows),
                "parameterized_source_ids": sum(bool(r["variant_annotations"]) for r in rows)},
}
(stage / "runnable-variants.json").write_text(json.dumps(result, indent=2) + "\n")
print(json.dumps(result["summary"], indent=2))
