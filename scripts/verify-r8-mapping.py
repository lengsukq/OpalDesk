#!/usr/bin/env python3
"""Resolve and verify the immutable R8 mapping associated with an APK."""
import argparse
import hashlib
from pathlib import Path
import uuid
import zipfile


def digest(path):
    sha = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(65536), b""):
            sha.update(chunk)
    return sha.hexdigest()


def properties(data):
    return dict(line.split("=", 1) for line in data.splitlines()
                if line and not line.startswith("#") and "=" in line)


def verify(apk, archive):
    with zipfile.ZipFile(apk) as package:
        meta = properties(package.read("assets/sentry-debug-meta.properties").decode("ascii"))
    mapping_id = str(uuid.UUID(meta["io.sentry.ProguardUuids"]))
    folder = archive / mapping_id
    association = properties((folder / "association.properties").read_text())
    if association != {"uuid": mapping_id, "apkSha256": digest(apk),
                       "mappingSha256": digest(folder / "mapping.txt")}:
        raise ValueError("APK and R8 mapping association mismatch")
    return mapping_id


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--archive", type=Path, default=Path(".opaldesk-r8-mappings"))
    args = parser.parse_args()
    print(verify(args.apk, args.archive))
