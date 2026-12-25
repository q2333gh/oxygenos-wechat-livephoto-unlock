#!/usr/bin/env python3
"""Build and sign the WeChat OEM LivePhoto Gate Xposed module.

Requirements:
- Python 3.9+
- JDK 11+ (javac, keytool)
- Android SDK build-tools 36.x and platforms/android-36

The Android SDK is located through ANDROID_HOME, ANDROID_SDK_ROOT, or the
default Windows path %LOCALAPPDATA%\\Android\\Sdk.
"""
from __future__ import annotations

import os
import shutil
import subprocess
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
REPO = ROOT.parent
BUILD = ROOT / "build"
DIST = REPO / "dist"
API_JAR = ROOT / "libs" / "api-82.jar"
KEYSTORE = ROOT / "debug.keystore"


def find_sdk() -> Path:
    candidates = [
        os.environ.get("ANDROID_HOME"),
        os.environ.get("ANDROID_SDK_ROOT"),
    ]
    local = os.environ.get("LOCALAPPDATA")
    if local:
        candidates.append(str(Path(local) / "Android" / "Sdk"))
    for c in candidates:
        if c and (Path(c) / "platforms").is_dir():
            return Path(c)
    raise SystemExit("Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT.")


def pick_build_tools(sdk: Path) -> Path:
    bt_root = sdk / "build-tools"
    versions = sorted(bt_root.iterdir(), reverse=True)
    for v in versions:
        if v.is_dir() and (v / "d8.bat").exists():
            return v
        if v.is_dir() and (v / "d8").exists():
            return v
    raise SystemExit(f"No usable build-tools under {bt_root}")


def pick_android_jar(sdk: Path) -> Path:
    root = sdk / "platforms"
    preferred = root / "android-36" / "android.jar"
    if preferred.exists():
        return preferred
    jars = sorted(root.glob("android-*/android.jar"), reverse=True)
    if jars:
        return jars[0]
    raise SystemExit("No platforms/android-*/android.jar found")


def tool(bt: Path, name: str) -> str:
    for suffix in (".bat", ".exe", ""):
        p = bt / (name + suffix)
        if p.exists():
            return str(p)
    found = shutil.which(name)
    if found:
        return found
    raise SystemExit(f"Android build-tool not found: {name}")


def run(cmd: list[str]) -> None:
    print("+", " ".join(cmd))
    subprocess.check_call(cmd)


def main() -> None:
    sdk = find_sdk()
    bt = pick_build_tools(sdk)
    android_jar = pick_android_jar(sdk)
    if not API_JAR.exists():
        raise SystemExit(f"Missing {API_JAR}. Place the Xposed API 82 jar there.")
    BUILD.mkdir(exist_ok=True)
    DIST.mkdir(exist_ok=True)
    classes = BUILD / "classes"
    classes.mkdir(exist_ok=True)
    dex_dir = BUILD / "dex"
    dex_dir.mkdir(exist_ok=True)

    run([
        "javac", "-encoding", "UTF-8", "--release", "11",
        "-classpath", str(android_jar) + os.pathsep + str(API_JAR),
        "-d", str(classes),
        str(ROOT / "src" / "local" / "oxygenos" / "wx" / "livephoto" / "oemgate" / "MainHook.java"),
    ])

    class_files = [str(p) for p in classes.rglob("*.class")]
    run([tool(bt, "d8"), "--min-api", "26", "--output", str(dex_dir), *class_files])

    unsigned = BUILD / "unsigned.apk"
    run([
        tool(bt, "aapt2"), "link", "-o", str(unsigned),
        "-I", str(android_jar),
        "--manifest", str(ROOT / "AndroidManifest.xml"),
        "--min-sdk-version", "26", "--target-sdk-version", "35",
        "-A", str(ROOT / "assets"),
    ])

    with zipfile.ZipFile(unsigned, "a") as zf:
        zf.write(dex_dir / "classes.dex", "classes.dex")

    aligned = BUILD / "aligned.apk"
    run([tool(bt, "zipalign"), "-f", "4", str(unsigned), str(aligned)])

    if not KEYSTORE.exists():
        run([
            "keytool", "-genkeypair",
            "-keystore", str(KEYSTORE),
            "-storepass", "android", "-keypass", "android",
            "-alias", "androiddebugkey",
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
            "-dname", "CN=Android Debug,O=Android,C=US",
        ])

    signed = DIST / "wx_livephoto_oem_gate.apk"
    run([
        tool(bt, "apksigner"), "sign",
        "--ks", str(KEYSTORE),
        "--ks-pass", "pass:android",
        "--key-pass", "pass:android",
        "--out", str(signed),
        str(aligned),
    ])
    print("built", signed, signed.stat().st_size)


if __name__ == "__main__":
    main()
