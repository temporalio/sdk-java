#!/usr/bin/env python3
"""Materialize documented committed producer sources; never reconstruct source commits."""
import argparse
import io
import json
from pathlib import Path
import re
import shutil
import subprocess
import tarfile

import history_ci


def materialize(corpus, repository, work):
    history_ci.fetch_sources(corpus, repository)
    release = json.loads((corpus / "release.json").read_text())
    cases = history_ci.validate(corpus)
    revisions = {manifest["source_revision"] for _, manifest in cases}
    versions = {manifest["sdk_version"] for _, manifest in cases}
    if revisions != {release["source_revision"]} or versions != {release["sdk_version"]}:
        raise ValueError("Capture recipe must match exactly one committed producing release")
    work.mkdir(parents=True)
    source = work / "source"
    source.mkdir()
    archive = subprocess.check_output(
        ["git", "-C", str(repository), "archive", "--format=tar", release["source_revision"]]
    )
    with tarfile.open(fileobj=io.BytesIO(archive)) as contents:
        for member in contents.getmembers():
            path = Path(member.name)
            if path.is_absolute() or ".." in path.parts or member.issym() or member.islnk():
                raise ValueError("Unsafe recorded SDK source archive")
        contents.extractall(source, filter="data")
    support = work / "support"
    destination = support / "io/temporal/testing/internal"
    destination.parent.mkdir(parents=True)
    shutil.copytree(
        source / "temporal-testing/src/main/java/io/temporal/testing/internal", destination
    )
    provenance = {
        "release": release["sdk_version"],
        "source_revision": release["source_revision"],
        "source_root": str(source.resolve()),
        "support_root": str(support.resolve()),
        "java_test_methods": release["java_test_methods"],
        "kotlin_test_methods": release["kotlin_test_methods"],
    }
    for name in ("java_source_roots", "capture_fixture_sources"):
        if name in release:
            paths = release[name]
            if not isinstance(paths, list) or not all(
                    isinstance(value, str) and not Path(value).is_absolute()
                    and ".." not in Path(value).parts for value in paths):
                raise ValueError("Capture recipe requires safe committed relative source paths")
            provenance[name] = paths
    if "junit_platform" in release:
        if not isinstance(release["junit_platform"], bool):
            raise ValueError("JUnit platform recipe option must be boolean")
        provenance["junit_platform"] = release["junit_platform"]
    if "additional_sdk_modules" in release:
        modules = release["additional_sdk_modules"]
        if not isinstance(modules, list) or not all(
                isinstance(value, str) and re.fullmatch(r"temporal-[a-z0-9-]+", value)
                for value in modules):
            raise ValueError("Capture recipe may add only named published Temporal SDK modules")
        provenance["additional_sdk_modules"] = modules
    (work / "source-provenance.json").write_text(json.dumps(provenance, indent=2) + "\n")
    return provenance


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("corpus", type=Path)
    parser.add_argument("--repository", type=Path, default=history_ci.ROOT)
    parser.add_argument("--work", type=Path, required=True)
    args = parser.parse_args()
    print(json.dumps(materialize(args.corpus.resolve(), args.repository.resolve(),
                                 args.work.resolve()), indent=2))


if __name__ == "__main__":
    main()
