#!/usr/bin/env python3
"""Discover test definitions with real Java/Kotlin syntax trees, never executing fixtures."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
TOOLS = Path(__file__).resolve().parent
STAGE = ROOT / "build/history-corpus/maximal"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--kotlin-parser-classpath", type=Path, required=True,
                        help="File listing pinned Kotlin compiler/PSI JARs and dependencies")
    args = parser.parse_args()
    STAGE.mkdir(parents=True, exist_ok=True)
    tracked = subprocess.check_output(["git", "ls-files", "-z"], cwd=ROOT).decode().split("\0")
    commands = []

    def execute(command):
        commands.append(list(map(str, command)))
        subprocess.run(command, cwd=ROOT, check=True)

    compiler = args.kotlin_parser_classpath.read_text().strip()
    dependencies = []
    for entry in compiler.split(os.pathsep):
        jar = Path(entry).resolve()
        if not jar.is_file() or jar.suffix != ".jar":
            raise ValueError("Parser dependencies must be pinned JAR files: " + entry)
        dependencies.append({"path": str(jar), "sha256": hashlib.sha256(jar.read_bytes()).hexdigest()})
    for suffix, name in [(".java", "java"), (".kt", "kotlin")]:
        paths = [path for path in tracked if path.endswith(suffix) and "/src/" in path]
        (STAGE / ("tracked-" + name + ".txt")).write_text("\n".join(paths) + "\n")
    javac, java = args.java_home / "bin/javac", args.java_home / "bin/java"
    classes = STAGE / "tool-classes"
    classes.mkdir(exist_ok=True)
    execute([javac, "-proc:none", "-source", "8", "-target", "8",
             "-d", classes, TOOLS / "SourceInventory.java"])
    classpath = str(classes) + os.pathsep + compiler
    execute([javac, "-proc:none", "-source", "8", "-target", "8", "-cp", classpath,
             "-d", classes, TOOLS / "KotlinSourceInventory.java"])
    execute([java, "-Xmx1g", "-cp", classes, "SourceInventory", ROOT,
             STAGE / "tracked-java.txt", STAGE / "java-syntax.jsonl",
             STAGE / "java-parse-diagnostics.jsonl"])
    execute([java, "-Xmx1g", "-cp", classpath, "KotlinSourceInventory",
             STAGE / "tracked-kotlin.txt", STAGE / "kotlin-syntax.jsonl",
             STAGE / "kotlin-parse-diagnostics.jsonl"])
    for language in ["java", "kotlin"]:
        errors = STAGE / (language + "-parse-diagnostics.jsonl")
        if errors.read_text().strip():
            raise ValueError("Resolve parser diagnostics before claiming coverage: " + str(errors))
    for script in ["build_inventory.py", "expand_variants.py", "audit_literal_candidates.py"]:
        execute([sys.executable, TOOLS / script])
    receipt = {
        "source_revision": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
        "commands": commands, "parser_dependencies": dependencies,
        "java": subprocess.check_output([java, "-version"], stderr=subprocess.STDOUT, text=True),
        "javac": subprocess.check_output([javac, "-version"], stderr=subprocess.STDOUT, text=True),
        "tool_sha256": {path.name: hashlib.sha256(path.read_bytes()).hexdigest()
                        for path in sorted(TOOLS.iterdir()) if path.is_file()},
        "semantics": "Syntax evidence only; pending classifications are not exclusions or producer proofs",
    }
    (STAGE / "discovery-receipt.json").write_text(json.dumps(receipt, indent=2) + "\n")


if __name__ == "__main__":
    os.chdir(ROOT)
    main()
