"""Publish an externally version-verified APK, then atomically swap latest.json.

Use the version fields verified by Android build tools. Run this on the VPS
against an uploaded APK; it needs no service restart and never edits source.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
from datetime import datetime, timezone
import uuid
import zipfile

from public_site import ReleaseStore


def digest(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def publish(apk: Path, directory: Path, version_code: int, version_name: str,
            notes: str, base_url: str = "https://control.example.invalid",
            expected_sha256: str | None = None) -> dict:
    if version_code <= 0 or not version_name.strip() or len(version_name) > 80:
        raise ValueError("Invalid Android version fields")
    if not re.fullmatch(r"https://[A-Za-z0-9.-]+(?::[0-9]+)?", base_url):
        raise ValueError("An HTTPS public origin is required")
    with zipfile.ZipFile(apk) as archive:
        if not {"AndroidManifest.xml", "classes.dex"}.issubset(archive.namelist()):
            raise ValueError("Not an Android APK")
        if archive.testzip() is not None:
            raise ValueError("APK ZIP integrity check failed")
    sha = digest(apk)
    if expected_sha256 and sha != expected_sha256.lower():
        raise ValueError("APK SHA256 differs from the verified build artifact")
    directory = directory.resolve()
    directory.mkdir(parents=True, exist_ok=True)
    previous = ReleaseStore(directory, base_url).latest()
    if previous["available"]:
        if version_code < previous["versionCode"]:
            raise ValueError("Refusing to publish an older versionCode")
        if version_code == previous["versionCode"]:
            if sha == previous["sha256"] and version_name == previous["versionName"]:
                return previous
            raise ValueError("A different APK already uses this versionCode")
    name = f"controlmyphone-{version_code}-{sha[:12]}.apk"
    target = directory / name
    temp_apk = directory / ("." + uuid.uuid4().hex + ".part")
    temp_manifest = directory / ("." + uuid.uuid4().hex + ".json.tmp")
    try:
        with apk.open("rb") as source, temp_apk.open("wb") as stream:
            shutil.copyfileobj(source, stream)
            stream.flush()
            os.fsync(stream.fileno())
        if digest(temp_apk) != sha:
            raise ValueError("APK changed while it was being published")
        os.replace(temp_apk, target)
        metadata = {
            "available": True,
            "versionCode": version_code,
            "versionName": version_name,
            "downloadUrl": base_url + "/downloads/" + name,
            "releaseNotes": notes,
            "sha256": sha,
            "fileSize": target.stat().st_size,
            "publishedAt": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
        }
        with temp_manifest.open("w", encoding="utf-8", newline="\n") as stream:
            json.dump(metadata, stream, ensure_ascii=False, indent=2)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
        # Validate the exact bytes before making this release visible.
        validation_dir = directory
        if ReleaseStore(validation_dir, base_url).apk_path(name) is None:
            raise ValueError("APK is not readable at its public path")
        os.replace(temp_manifest, directory / "latest.json")
        return metadata
    finally:
        temp_apk.unlink(missing_ok=True)
        temp_manifest.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--release-dir", type=Path, default=Path(__file__).resolve().parent / "releases")
    parser.add_argument("--version-code", required=True, type=int)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--release-notes", required=True)
    parser.add_argument("--expected-sha256", required=True)
    parser.add_argument("--base-url", default="https://control.example.invalid")
    args = parser.parse_args()
    result = publish(args.apk, args.release_dir, args.version_code, args.version_name,
                     args.release_notes, args.base_url, args.expected_sha256)
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
