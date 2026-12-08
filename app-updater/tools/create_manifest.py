#!/usr/bin/env python3
"""Create update.json from a signed APK for a GitHub Release."""
import argparse
import hashlib
import json
import re
import subprocess
from pathlib import Path
from urllib.parse import quote


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", required=True, help="GitHub owner/repository")
    parser.add_argument("--tag", required=True, help="Release tag")
    parser.add_argument("--apk", required=True, type=Path, help="Signed release APK")
    parser.add_argument("--aapt", default="aapt", help="Path to Android SDK aapt executable")
    parser.add_argument("--output", required=True, type=Path, help="Output update.json path")
    args = parser.parse_args()
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,99}/[A-Za-z0-9][A-Za-z0-9_.-]{0,99}", args.repository):
        parser.error("invalid repository")
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,99}", args.tag):
        parser.error("invalid release tag")
    if not args.apk.is_file() or args.apk.suffix.lower() != ".apk":
        parser.error("APK not found")
    if args.output.exists():
        parser.error("output already exists")
    size = args.apk.stat().st_size
    if not 0 < size <= 300 * 1024 * 1024:
        parser.error("APK size is out of range")
    result = subprocess.run([args.aapt, "dump", "badging", str(args.apk)], check=True, capture_output=True, text=True, encoding="utf-8")
    package_line = result.stdout.splitlines()[0]
    version_code = re.search(r"\bversionCode='(\d+)'", package_line)
    version_name = re.search(r"\bversionName='([^']+)'", package_line)
    if not version_code or not version_name or int(version_code.group(1)) <= 0:
        parser.error("cannot read APK version")
    digest = hashlib.sha256()
    with args.apk.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    manifest = {
        "schemaVersion": 1,
        "versionCode": int(version_code.group(1)),
        "versionName": version_name.group(1),
        "apkUrl": f"https://github.com/{args.repository}/releases/download/{quote(args.tag, safe='')}/{quote(args.apk.name, safe='')}",
        "size": size,
        "sha256": digest.hexdigest(),
    }
    args.output.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"Created {args.output}")


if __name__ == "__main__":
    main()
