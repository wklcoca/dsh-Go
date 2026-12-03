#!/usr/bin/env python3
"""Verify the built preview APK before it is uploaded.

Standalone and reproducible on any machine with the Android build-tools on PATH
(or under ANDROID_SDK_ROOT/ANDROID_HOME). Checks, in order:

  1. package id is exactly the side/preview application id;
  2. the APK is release-signed with the preview key (v1+v2+v3), not debug-signed,
     and — when an expected certificate SHA-256 is supplied — that the signer
     matches it;
  3. the bundled runtime actually carries the migrated
     `list-subagent-models-clarity.diff` patch: the manifest lists it and the
     installed dsh-tool-subagent file hashes to the patched content;
  4. the APK SHA-256 digest, and writes SHA256SUMS / apksigner.txt /
     aapt-badging.txt / metadata.txt next to it.

    python3 .github/scripts/verify_preview_apk.py --apk dist/app.apk --out-dir dist

Exit code is non-zero on the first failed check.
"""

import argparse
import datetime
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

DEFAULT_PACKAGE = "io.github.ccch1mneyyy.dsh_app.preview"
DEFAULT_PATCH = "list-subagent-models-clarity.diff"
DEFAULT_PATCH_FILE = "opt/dsh/node_modules/@deepseek-ai/dsh-tool-subagent/lib/index.js"
# sha256 of the installed file after applying the patch (== the pin's `after`).
DEFAULT_PATCH_SHA256 = "315cb0ca8a8890010bdf7250c51f479c3dfde43cef75830e3b268d703674be5d"

TAR_FLAG = {".tar.xz": "J", ".tar.gz": "z", ".tar": ""}


def die(message):
    raise SystemExit("verify-preview-apk: " + message)


def find_tool(name):
    found = shutil.which(name)
    if found:
        return found
    for env in ("ANDROID_SDK_ROOT", "ANDROID_HOME", "ANDROID_HOME"):
        sdk = os.environ.get(env)
        if not sdk:
            continue
        build_tools = os.path.join(sdk, "build-tools")
        if not os.path.isdir(build_tools):
            continue
        for version in sorted(os.listdir(build_tools), reverse=True):
            candidate = os.path.join(build_tools, version, name)
            if os.path.isfile(candidate):
                return candidate
    die(f"{name} not found on PATH or in $ANDROID_SDK_ROOT/build-tools")


def run(cmd):
    return subprocess.run(cmd, capture_output=True, text=True)


def read_badging(aapt2, apk):
    result = run([aapt2, "dump", "badging", apk])
    if result.returncode != 0:
        die(f"aapt2 dump badging failed: {result.stderr.strip()}")
    package = re.search(r"package: name='([^']+)'", result.stdout)
    if not package:
        die("aapt2 badging has no package line")
    code = re.search(r"versionCode='([^']+)'", result.stdout)
    name = re.search(r"versionName='([^']+)'", result.stdout)
    native_code = re.search(r"^native-code:\s*(.*)$", result.stdout, re.MULTILINE)
    return {
        "package": package.group(1),
        "versionCode": code.group(1) if code else "",
        "versionName": name.group(1) if name else "",
        "abis": re.findall(r"'([^']+)'", native_code.group(1)) if native_code else [],
        "badging": result.stdout.splitlines()[:3],
    }


def check_signature(apksigner, apk, expected_cert):
    result = run([apksigner, "verify", "-v", "--min-sdk-version", "21",
                  "--print-certs", apk])
    text = result.stdout + result.stderr
    if result.returncode != 0:
        die("apksigner verify failed (unsigned or invalid signature):\n" + text.strip())

    schemes = {}
    for scheme in ("v1", "v2", "v3"):
        match = re.search(r"Verified using %s scheme[^:]*: (true|false)" % scheme, text)
        schemes[scheme] = bool(match and match.group(1) == "true")
    if not all(schemes.values()):
        die("APK is not signed with all of v1/v2/v3: " +
            ", ".join(f"{k}={v}" for k, v in schemes.items()))

    dn = re.search(r"Signer[^\n]*certificate DN:\s*(.+)", text)
    dn_text = dn.group(1).strip() if dn else ""
    if "android debug" in dn_text.lower():
        die("APK is debug-signed; refusing to publish: " + dn_text)

    digest = re.search(r"Signer[^\n]*certificate SHA-256 digest:\s*([0-9a-fA-F:]+)", text)
    if not digest:
        die("apksigner did not report a signer certificate SHA-256 digest:\n" + text.strip())
    # Older and newer apksigner builds print the fingerprint with or without ':' separators.
    signer = re.sub(r"[^0-9a-fA-F]", "", digest.group(1)).lower()
    if len(signer) != 64:
        die("apksigner reported an unexpected SHA-256 fingerprint: " + digest.group(1))
    if expected_cert and signer != expected_cert.strip().lower():
        die("signer certificate SHA-256 %s != expected %s" % (signer, expected_cert))
    return {"schemes": schemes, "dn": dn_text, "certSha256": signer,
            "text": text}


def zip_entry_to_file(apk, member, destination):
    with zipfile.ZipFile(apk) as archive:
        with archive.open(member) as source, open(destination, "wb") as target:
            shutil.copyfileobj(source, target, 1024 * 1024)


def tar_extract_member(tarball, patch_file, workdir):
    """Return the bytes of the one member ending in patch_file, or None."""
    ext = next((e for e in TAR_FLAG if tarball.endswith(e)), None)
    if ext is None:
        return None
    flag = TAR_FLAG[ext]
    listing = run(["tar", ("-t%sf" % flag), tarball])
    if listing.returncode != 0:
        die(f"tar listing failed for {tarball}: {listing.stderr.strip()}")
    matches = [line for line in listing.stdout.splitlines()
               if line.rstrip("/").endswith("/" + patch_file) or line == patch_file]
    if not matches:
        return None
    if len(matches) > 1:
        die(f"{tarball}: multiple {patch_file} members: {matches}")
    extracted = subprocess.run(["tar", ("-x%sOf" % flag), tarball, matches[0]],
                               capture_output=True)
    if extracted.returncode != 0:
        die(f"tar extract failed for {matches[0]} in {tarball}")
    return extracted.stdout


def check_runtime_patch(apk, patch, patch_file, patch_sha):
    with zipfile.ZipFile(apk) as archive:
        entries = archive.namelist()
        if "assets/runtime/manifest.json" not in entries:
            die("APK has no assets/runtime/manifest.json")
        manifest = json.loads(archive.read("assets/runtime/manifest.json"))
        applied = manifest.get("dshPatches", [])
        if patch not in applied:
            die("runtime manifest does not list %s (has: %s)" %
                (patch, ", ".join(applied) or "<none>"))
        tarballs = [name for name in entries
                    if name.startswith("assets/runtime/")
                    and name.endswith((".tar.xz", ".tar.gz", ".tar"))]

    if not tarballs:
        die("APK has no bundled runtime archive under assets/runtime/")
    workdir = tempfile.mkdtemp(prefix="preview-runtime-")
    try:
        for member in sorted(tarballs):
            local = os.path.join(workdir, os.path.basename(member))
            zip_entry_to_file(apk, member, local)
            data = tar_extract_member(local, patch_file, workdir)
            if data is None:
                continue
            actual = hashlib.sha256(data).hexdigest()
            if actual != patch_sha:
                die("installed %s sha256 %s != patched %s" %
                    (patch_file, actual, patch_sha))
            return {"archive": member, "patchFile": patch_file,
                    "sha256": actual, "applied": applied}
    finally:
        shutil.rmtree(workdir, ignore_errors=True)
    die("no runtime archive contained %s" % patch_file)


def main():
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--apk", required=True)
    parser.add_argument("--package", default=DEFAULT_PACKAGE)
    parser.add_argument("--expect-version", required=True)
    parser.add_argument("--expect-cert-sha256", default="")
    parser.add_argument("--patch", default=DEFAULT_PATCH)
    parser.add_argument("--patch-file", default=DEFAULT_PATCH_FILE)
    parser.add_argument("--patch-sha256", default=DEFAULT_PATCH_SHA256)
    parser.add_argument("--out-dir", default="dist")
    args = parser.parse_args()

    apk = os.path.abspath(args.apk)
    if not os.path.isfile(apk):
        die("APK not found: " + apk)
    os.makedirs(args.out_dir, exist_ok=True)

    aapt2 = find_tool("aapt2")
    apksigner = find_tool("apksigner")

    badging = read_badging(aapt2, apk)
    if badging["package"] != args.package:
        die("package id %r != expected %r" % (badging["package"], args.package))
    if badging["versionName"] != args.expect_version:
        die("versionName %r != expected %r" % (badging["versionName"], args.expect_version))
    if badging["abis"] != ["arm64-v8a"]:
        die("native-code %r != expected arm64-v8a only" % badging["abis"])
    if not badging["versionCode"].isdigit() or int(badging["versionCode"]) <= 1:
        die("versionCode %r looks like the placeholder, not a build minute" %
            badging["versionCode"])

    signature = check_signature(apksigner, apk, args.expect_cert_sha256)
    runtime = check_runtime_patch(apk, args.patch, args.patch_file, args.patch_sha256)

    sha = hashlib.sha256()
    with open(apk, "rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            sha.update(block)
    apk_sha = sha.hexdigest()

    base = os.path.basename(apk)
    with open(os.path.join(args.out_dir, "SHA256SUMS"), "w") as out:
        out.write("%s  %s\n" % (apk_sha, base))
    with open(os.path.join(args.out_dir, "apksigner.txt"), "w") as out:
        out.write(signature["text"])
    with open(os.path.join(args.out_dir, "aapt-badging.txt"), "w") as out:
        out.write("\n".join(badging["badging"]) + "\n")
    metadata = [
        "package=%s" % badging["package"],
        "versionName=%s" % badging["versionName"],
        "versionCode=%s" % badging["versionCode"],
        "apk_sha256=%s" % apk_sha,
        "signer_cert_sha256=%s" % signature["certSha256"],
        "signature_schemes=%s" % ",".join(k for k, v in signature["schemes"].items() if v),
        "runtime_patch=%s" % args.patch,
        "runtime_patch_file_sha256=%s" % runtime["sha256"],
        "runtime_archive=%s" % runtime["archive"],
        "git_sha=%s" % os.environ.get("GITHUB_SHA", ""),
        "git_ref=%s" % os.environ.get("GITHUB_REF_NAME", ""),
        "built_utc=%s" % datetime.datetime.now(datetime.timezone.utc)
        .strftime("%Y-%m-%dT%H:%M:%SZ"),
    ]
    with open(os.path.join(args.out_dir, "metadata.txt"), "w") as out:
        out.write("\n".join(metadata) + "\n")
    print("\n".join(metadata))
    print("verify-preview-apk: OK")


if __name__ == "__main__":
    main()
