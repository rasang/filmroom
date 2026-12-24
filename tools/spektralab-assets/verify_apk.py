#!/usr/bin/env python3
"""Verify the exact stock artwork and source records packaged in a Filmroom APK.

Read-only: no extract, install, signature verification, or claim about rendered exports.
Run against the source checkout used to build the supplied APK.
"""
from argparse import ArgumentParser
from collections import Counter
from hashlib import sha256
from pathlib import Path
import json
import zipfile

DEFAULT_ASSETS = Path(__file__).resolve().parents[2] / "app/src/main/assets"

def retired_artwork(name):
    return (name.startswith(("assets/fixed135/", "assets/medium120/", "assets/cinema35/", "assets/cinema8/"))
            and name.lower().endswith((".png", ".webp")))

def local_assets(root):
    required = {}

    def add(path, expected_digest=None, expected_size=None):
        relative = path.relative_to(root).as_posix()
        data = path.read_bytes()
        digest = sha256(data).hexdigest()
        if expected_digest is not None and digest != expected_digest:
            raise ValueError(f"Source manifest hash mismatch: {relative}")
        if expected_size is not None and len(data) != expected_size:
            raise ValueError(f"Source manifest size mismatch: {relative}")
        # Source evidence is still checked even for atlases excluded from the APK.
        if not retired_artwork(f"assets/{relative}"):
            required[f"assets/{relative}"] = (len(data), digest)
        return data

    def read(path):
        return json.loads(add(path))

    for name in ("ATTRIBUTION.txt", "EXPANSION-ATTRIBUTION.txt",
                 "EXPANSION-PROFILES-NOTICE.md", "GPL-3.0.txt", "NOTICE.md"):
        add(root / "licenses/spektralab" / name)
    add(root / "fixed135/SPEKTRALAB-EXPANSION-NOTICES.md")
    rolls = read(root / "film-rolls/spektralab-expansion.json")
    edges = read(root / "fixed135/spektralab-expansion.json")
    if not rolls["assets"] or not edges["assets"]:
        raise ValueError("Empty expansion artwork manifest")
    if rolls["legacyPhysicalAliases"] != edges["physicalAliases"]:
        raise ValueError("The roll and 135 manifests disagree on physical aliases")
    for row in rolls["assets"]:
        add(root / "film-rolls" / row["path"], row["sha256"], row["bytes"])
    for row in edges["assets"]:
        add(root / row["path"], row["sha256"], row["bytes"])
    for path in sorted((root / "medium120").glob("v*/*-evidence.json")):
        row = read(path)
        add(root / row["path"], row["sha256"], row["encoded_bytes"])
    for folder in ("cinema35", "cinema8"):
        for path in sorted((root / folder).glob("*-evidence.json")):
            row = read(path)
            if not row.get("registered", False):
                raise ValueError(f"Unregistered cinema candidate bundled: {path.name}")
            add(path.parent / row["asset"], row["sha256"], row.get("encoded_bytes"))
    for path in sorted((root / "independent-border").rglob("*")):
        if path.is_file():
            add(path)
    add(root / "fixed135/PROVENANCE-AND-NOTICES.md")
    return required

def verify_apk(apk, expected):
    with zipfile.ZipFile(apk) as archive:
        names = Counter(archive.namelist())
        failures = [f"retired border in APK: {name}" for name in names if retired_artwork(name)]
        for name, (size, expected_digest) in expected.items():
            if names[name] != 1:
                failures.append(f"{'missing' if not names[name] else 'duplicate'}: {name}")
                continue
            if archive.getinfo(name).file_size != size:
                failures.append(f"size mismatch: {name}")
                continue
            if sha256(archive.read(name)).hexdigest() != expected_digest:
                failures.append(f"byte mismatch: {name}")
        if failures:
            raise ValueError("\n".join(failures))
    return len(expected)

def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--assets-root", type=Path, default=DEFAULT_ASSETS)
    args = parser.parse_args()
    try:
        count = verify_apk(args.apk, local_assets(args.assets_root))
    except (ValueError, OSError, zipfile.BadZipFile) as exc:
        parser.exit(1, f"{exc}\n")
    print(f"Verified {count} packaged stock, border and provenance entries against source.")

if __name__ == "__main__":
    main()
