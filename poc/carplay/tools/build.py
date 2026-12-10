#!/usr/bin/env python3
"""Build the standalone wireless CarPlay PoC APK without Gradle.

Downloads, when explicitly requested, are confined to the ignored build tree.
Google's published package hashes are checked before any archive is unpacked.
"""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import stat
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[3]
POC = ROOT / "poc/carplay"
OUT = ROOT / "build/carplay-poc"
TOOLS = OUT / "toolchains"
PACKAGES = [
    ("platform-35_r02.zip", "0bb560a90a7a2cbd0dd8348224d518b638fe7949", "android-35/android.jar"),
    ("build-tools_r35_linux.zip", "2cfaa0bbb2336e9ec18ed3ecea84fa2e2af607bc", "android-15/lib/d8.jar"),
]
BC_NAME = "bcprov-jdk18on-1.87.jar"
BC_SHA256 = "12d2d3dd82a9ec15e92ec7c7943ee64f6097c6dc12c07e984f1693b77565b9aa"
BC = OUT / "deps" / BC_NAME


def run(args, **kwargs):
    print("+", " ".join(map(str, args)), flush=True)
    return subprocess.run(list(map(str, args)), check=True, **kwargs)


def digest(path, algorithm="sha256"):
    h = hashlib.new(algorithm)
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def unpack(archive, destination):
    with zipfile.ZipFile(archive) as z:
        for member in z.infolist():
            target = destination / member.filename
            if not target.resolve().is_relative_to(destination.resolve()):
                raise ValueError("Archive member escapes build directory")
            mode = member.external_attr >> 16
            if member.is_dir():
                target.mkdir(parents=True, exist_ok=True)
                continue
            target.parent.mkdir(parents=True, exist_ok=True)
            if stat.S_ISLNK(mode):
                link = z.read(member).decode()
                if not (target.parent / link).resolve().is_relative_to(destination.resolve()):
                    raise ValueError("Archive symlink escapes build directory")
                if not target.is_symlink():
                    target.symlink_to(link)
            else:
                with z.open(member) as source, target.open("wb") as output:
                    shutil.copyfileobj(source, output)
                if mode & 0o111:
                    target.chmod(0o755)


def prepare(fetch):
    TOOLS.mkdir(parents=True, exist_ok=True)
    for name, expected, marker in PACKAGES:
        archive = TOOLS / name
        if not archive.exists():
            if not fetch:
                raise SystemExit(f"Missing {archive}; rerun with --fetch or place the official archive there")
            partial = archive.with_suffix(".partial")
            run(["curl", "-fL", "--connect-timeout", "15", "--max-time", "600", "-o", partial,
                 "https://dl.google.com/android/repository/" + name])
            partial.replace(archive)
        if digest(archive, "sha1") != expected:
            raise SystemExit(f"Package checksum mismatch: {archive}")
        if not (TOOLS / marker).exists():
            print("Unpacking", name, flush=True)
            unpack(archive, TOOLS)
    BC.parent.mkdir(exist_ok=True)
    if not BC.exists():
        if not fetch:
            raise SystemExit(f"Missing {BC}; rerun with --fetch")
        run(["curl", "-fL", "--connect-timeout", "15", "--max-time", "180", "-o", BC,
             "https://repo.maven.apache.org/maven2/org/bouncycastle/bcprov-jdk18on/1.87/" + BC_NAME])
    if digest(BC) != BC_SHA256:
        raise SystemExit("Pairing cryptography dependency checksum mismatch")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fetch", action="store_true", help="download missing pinned Google archives")
    parser.add_argument("--prepare-only", action="store_true")
    args = parser.parse_args()
    prepare(args.fetch)
    if args.prepare_only:
        return
    android_jar = TOOLS / "android-35/android.jar"
    sdk = TOOLS / "android-15"
    classes = OUT / "classes"
    dex = OUT / "dex"
    for directory in [classes, dex]:
        if directory.exists():
            shutil.rmtree(directory)
        directory.mkdir()
    sources = sorted((POC / "android/src").rglob("*.java")) + sorted((ROOT / "carplay/src/main/java").rglob("*.java"))
    if not sources:
        raise SystemExit("Android sources missing")
    run(["javac", "--release", "8", "-Xlint:all,-options", "-classpath", str(android_jar) + ":" + str(BC), "-d", classes, *sources])
    run(["java", "-cp", sdk / "lib/d8.jar", "com.android.tools.r8.D8", "--min-api", "29",
         "--lib", android_jar, "--output", dex, BC, *sorted(classes.rglob("*.class"))])
    unsigned = OUT / "unsigned.apk"
    run([sdk / "aapt2", "link", "-I", android_jar, "--manifest", POC / "android/AndroidManifest.xml", "-o", unsigned])
    with zipfile.ZipFile(unsigned, "a", compression=zipfile.ZIP_DEFLATED) as z:
        for item in sorted(dex.glob("*.dex")):
            z.write(item, item.name)
        for item in sorted((POC / "third_party").iterdir()):
            if item.is_file() and not item.name.endswith(".py"):
                z.write(item, "assets/licenses/" + item.name)
    aligned = OUT / "aligned.apk"
    run([sdk / "zipalign", "-f", "4", unsigned, aligned])
    key = OUT / "poc-debug.keystore"
    if not key.exists():
        run(["keytool", "-genkeypair", "-keystore", key, "-storepass", "android", "-keypass", "android",
             "-alias", "poc", "-keyalg", "RSA", "-keysize", "2048", "-validity", "3650",
             "-dname", "CN=Local CarPlay PoC, O=Development", "-noprompt"])
    apk = OUT / "CarPlayPoC.apk"
    run(["java", "-jar", sdk / "lib/apksigner.jar", "sign", "--ks", key, "--ks-key-alias", "poc",
         "--ks-pass", "pass:android", "--key-pass", "pass:android", "--out", apk, aligned])
    run(["java", "-jar", sdk / "lib/apksigner.jar", "verify", "--verbose", apk])
    source_paths = [POC / "android/AndroidManifest.xml", Path(__file__).resolve(), *sources,
                    *sorted(path for path in (POC / "third_party").iterdir() if path.is_file() and path.suffix != ".py")]
    artifacts = {apk.name: {"sha256": digest(apk), "bytes": apk.stat().st_size}}
    manifest = {"min_sdk": 29, "target_sdk": 31, "compile_sdk": 35, "native_libraries": [], "artifacts": artifacts,
                "dependencies": {BC_NAME: BC_SHA256},
                "packages": {name: {"sha1": checksum, "sha256": digest(TOOLS / name)}
                             for name, checksum, _ in PACKAGES},
                "source_sha256": {str(path.relative_to(ROOT)): digest(path) for path in source_paths},
                "scope": "wireless Bluetooth/iAP2 and app-scoped Wi-Fi setup; legacy and HAP media sessions; no wired USB",
                "validation": {"apk_signature": "verified", "head_unit": "not tested", "device": "not tested"}}
    (OUT / "build-manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(json.dumps(artifacts, indent=2))


if __name__ == "__main__":
    main()
