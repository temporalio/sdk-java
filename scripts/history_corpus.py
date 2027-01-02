"""Shared validation, source extraction and compiler inputs for candidate-only replay CI."""
from functools import lru_cache
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
TESTS = "temporal-sdk/src/test"
SUPPORT = "temporal-testing/src/main/java/io/temporal/testing/internal"
LAUNCHER = ROOT / SUPPORT / "history/ReplayMain.java"
SESSION_ABI = ROOT / SUPPORT / "history/ReplayFactory.java"
MAIN_CLASS = "io.temporal.testing.internal.history.ReplayMain"
SDK_CLASSES = (
    "io/temporal/client/WorkflowClient.class",
    "io/temporal/worker/Worker.class",
    "io/temporal/worker/WorkerFactory.class",
    "io/temporal/workflow/Workflow.class",
    "io/temporal/serviceclient/Version.class",
    "io/temporal/serviceclient/WorkflowServiceStubs.class",
)


def git(repository, *args):
    return subprocess.check_output(["git", "-C", str(repository), *args])


def directory_digest(directory, excluded_classes=()):
    digest = hashlib.sha256()
    files = []
    for path in directory.rglob("*"):
        if not path.is_file():
            continue
        relative = path.relative_to(directory).as_posix()
        if any(relative == name + ".class"
               or (relative.startswith(name + "$") and relative.endswith(".class"))
               for name in excluded_classes):
            continue
        files.append(path)
    for path in sorted(files):
        digest.update(str(path.relative_to(directory)).encode() + b"\0")
        digest.update(hashlib.sha256(path.read_bytes()).digest())
    return {"files": len(files), "sha256": digest.hexdigest()}


def historical_application_digest(directory):
    return directory_digest(directory, (
        "io/temporal/testing/internal/history/ReplayMain",
        "io/temporal/testing/internal/history/ReplayFactory",
    ))


def snapshot_harness(work):
    directory = work / "harness"
    directory.mkdir()
    paths, hashes = [], {}
    for original in (LAUNCHER, SESSION_ABI):
        data = original.read_bytes()
        copy = directory / original.name
        copy.write_bytes(data)
        paths.append(copy)
        hashes[original.name] = hashlib.sha256(data).hexdigest()
    return paths, hashes


@lru_cache(maxsize=None)
def classpath_manifest(classpath):
    entries, origins = [], {}
    for entry in classpath.split(os.pathsep):
        path = Path(entry).resolve()
        if path.is_dir():
            entry_digest = directory_digest(path)
            contains = [name for name in SDK_CLASSES if (path / name).is_file()]
            uri = path.as_uri() + "/"
        elif path.is_file():
            entry_digest = {"sha256": hashlib.sha256(path.read_bytes()).hexdigest()}
            with zipfile.ZipFile(path) as archive:
                contains = [name for name in SDK_CLASSES if name in archive.namelist()]
            uri = path.as_uri()
        else:
            raise ValueError("Missing classpath entry: " + str(path))
        entries.append({"path": str(path), **entry_digest, "sdk_classes": contains})
        for name in contains:
            origins.setdefault(name, uri)
    if set(origins) != set(SDK_CLASSES):
        raise ValueError("Classpath lacks required SDK implementation classes")
    return {"entries": entries, "sdk_origins": origins}


def cases(directory):
    found = []
    for path in sorted(directory.rglob("manifest.json")):
        if any(part.startswith(".staging-") for part in path.parts):
            continue
        manifest = json.loads(path.read_text())
        if manifest.get("schema_version") != 1 or manifest.get("sdk") != "java":
            raise ValueError("Unsupported Java case: " + str(path))
        if not re.fullmatch(r"[0-9a-f]{40}", manifest["source_revision"]):
            raise ValueError("Expected immutable source commit: " + str(path))
        if not re.fullmatch(r"[A-Za-z_$][A-Za-z0-9_$.]*", manifest["replay_factory"]):
            raise ValueError("Invalid factory class: " + str(path))
        for name, checksum in [("history.json", "history_sha256"),
                               ("history.pb", "history_protobuf_sha256")]:
            if hashlib.sha256((path.parent / name).read_bytes()).hexdigest() != manifest[checksum]:
                raise ValueError("History checksum mismatch: " + str(path.parent / name))
        if manifest["workflow_environment"] != "local":
            raise ValueError("Only local-server cases are supported: " + str(path))
        if "nexus_endpoint" in manifest and (
                not isinstance(manifest["nexus_endpoint"], str) or not manifest["nexus_endpoint"].strip()):
            raise ValueError("Invalid recorded Nexus endpoint: " + str(path))
        found.append((path.parent.resolve(), manifest))
    if not found:
        raise ValueError("No cases in " + str(directory))
    return found


def extract(repository, revision, destination):
    """Extract committed tests/support only, never an SDK implementation or Git history."""
    tracked = git(repository, "ls-tree", "-r", "--name-only", revision).decode().splitlines()
    roots = sorted({match.group(1) for path in tracked
                    if (match := re.match(r"(.+/src/[^/]*test[^/]*)/", path, re.I))})
    archive = git(repository, "archive", "--format=tar", revision, *roots, SUPPORT)
    destination.mkdir(parents=True, exist_ok=True)
    with tarfile.open(fileobj=io.BytesIO(archive)) as source:
        for entry in source.getmembers():
            path = Path(entry.name)
            if path.is_absolute() or ".." in path.parts or entry.issym() or entry.islnk():
                raise ValueError("Unsafe source archive member: " + entry.name)
        source.extractall(destination, filter="data")
    support = destination / "support"
    package = support / "io/temporal/testing/internal"
    package.parent.mkdir(parents=True, exist_ok=True)
    shutil.copytree(destination / SUPPORT, package)
    # Collection/launcher implementations come from the frozen run inputs, not application sources.
    for name in ("ExportHistory.java", "HistoryCollector.java", "ReplayMain.java", "ReplayFactory.java"):
        (package / "history" / name).unlink(missing_ok=True)
    sourcepath = [destination / TESTS / "java", support]
    sourcepath += [destination / root / language for root in roots for language in ("java", "kotlin")
                   if (destination / root / language).is_dir()
                   and destination / root / language not in sourcepath]
    return sourcepath


def factory_source(sourcepath, factory, language):
    suffix = ".kt" if language == "kotlin" else ".java"
    relative = factory.split("$", 1)[0].replace(".", "/") + suffix
    matches = [root / relative for root in sourcepath if (root / relative).is_file()]
    if len(matches) != 1:
        raise ValueError("Expected one committed factory source: " + relative)
    return matches[0]


def kotlin_compiler(args, expected_version):
    path = getattr(args, "kotlin_compiler_classpath", None)
    if path is None:
        raise ValueError("Kotlin histories require the producing compiler classpath")
    classpath = path.read_text().strip()
    dependencies = []
    for entry in classpath.split(os.pathsep):
        jar = Path(entry).resolve()
        if not jar.is_file() or jar.suffix != ".jar":
            raise ValueError("Kotlin compiler classpath must contain pinned JAR files: " + entry)
        dependencies.append({"path": str(jar), "sha256": hashlib.sha256(jar.read_bytes()).hexdigest()})
    command = [args.java, "-cp", classpath, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler"]
    identity = subprocess.check_output([*command, "-version"], stderr=subprocess.STDOUT, text=True)
    match = re.search(r"kotlinc-jvm (\S+)", identity)
    if not match or match.group(1) != expected_version:
        raise ValueError("Producing Kotlin compiler mismatch: " + identity)
    return command, {"version": expected_version, "identity": identity, "dependencies": dependencies}
