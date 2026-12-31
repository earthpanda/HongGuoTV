#!/usr/bin/env python3
"""Create update.json from a signed APK for a GitHub Release."""
import argparse
import hashlib
import json
import shutil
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
    parser.add_argument("--apksigner-jar", type=Path, help="Defaults to lib/apksigner.jar next to aapt")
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
    apk = args.apk.resolve()
    aapt = Path(shutil.which(args.aapt) or args.aapt).resolve()
    jar = (args.apksigner_jar or aapt.parent / "lib/apksigner.jar").resolve()
    if not jar.is_file():
        parser.error("missing apksigner.jar, use --apksigner-jar")
    def run(*command):
        return subprocess.run([*command, apk.name], cwd=apk.parent, check=True,
                              capture_output=True, text=True, encoding="utf-8", errors="replace")
    result = run(aapt, "dump", "badging")
    signed = run("java", "-jar", jar, "verify", "--print-certs")
    signers = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})", signed.stdout)
    sdk = re.search(r"^sdkVersion:'(\d+)'", result.stdout, re.M)
    native = re.search(r"^native-code:(.*)", result.stdout, re.M)
    if not signers or not sdk or int(sdk[1]) <= 0:
        parser.error("missing verified certificate or minSdk")
    package_line = result.stdout.splitlines()[0]
    version_code = re.search(r"\bversionCode='(\d+)'", package_line)
    version_name = re.search(r"\bversionName='([^']+)'", package_line)
    if not version_code or not version_name or int(version_code.group(1)) <= 0:
        parser.error("cannot read APK version")
    package = re.match(r"package: name='([^']+)'", package_line)
    if not package or " split=" in package_line:
        parser.error("standalone APK required")
    if len(version_name[1]) > 64 or args.tag not in (version_name[1], "v" + version_name[1]):
        parser.error("tag and versionName must match")
    digest = hashlib.sha256()
    with args.apk.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    manifest = {
        "schemaVersion": 1,
        "distributionVersion": 1,
        "apkUrl": f"https://github.com/{args.repository}/releases/download/{quote(args.tag, safe='')}/{quote(args.apk.name, safe='')}",
        "packageName": package[1],
        "versionCode": int(version_code[1]),
        "versionName": version_name[1],
        "size": size,
        "sha256": digest.hexdigest(),
        "minSdk": int(sdk[1]),
        "supportedAbis": sorted(set(re.findall("'([^']+)'", native[1]))) if native else [],
        "signerSha256": sorted({s.lower() for s in signers}),
    }
    with args.output.open("x", encoding="utf-8", newline="\n") as out:
        json.dump(manifest, out, indent=2, ensure_ascii=False)
        out.write("\n")
    print(f"Created {args.output}")


if __name__ == "__main__":
    main()
