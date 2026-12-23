#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Build app-mirror debug APK and install it on a connected Android phone.

Usage:
  python script/deploy-to-phone.py
  python script/deploy-to-phone.py --no-build
  python script/deploy-to-phone.py --connect 192.168.3.16:39007
  python script/deploy-to-phone.py --no-launch
"""
import argparse
import os
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ADB_CANDIDATES = [
    os.environ.get("ANDROID_HOME", "") + r"\platform-tools\adb.exe",
    os.environ.get("ANDROID_SDK_ROOT", "") + r"\platform-tools\adb.exe",
    r"D:\Android\Sdk\platform-tools\adb.exe",
]
APK_REL = r"app-mirror\build\outputs\apk\debug\app-mirror-debug.apk"
PACKAGE = "com.orbit"
ACTIVITY = "com.orbit/com.orbit.SplashActivity"


def find_adb():
    for c in ADB_CANDIDATES:
        if c and Path(c).is_file():
            return c
    # fall back to PATH
    for name in ("adb.exe", "adb"):
        try:
            out = subprocess.run(["where", name], capture_output=True, text=True)
            if out.returncode == 0 and out.stdout.strip():
                return out.stdout.strip().splitlines()[0]
        except Exception:
            pass
    return None


def run(cmd, **kw):
    print("+ " + " ".join(str(x) for x in cmd), flush=True)
    return subprocess.run(cmd, **kw)


def adb_devices(adb):
    out = subprocess.run([adb, "devices"], capture_output=True, text=True)
    serials = []
    for line in out.stdout.splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            serials.append(parts[0])
    return serials


def pick_serial(serials):
    # prefer an IP:port style serial over mDNS names
    for s in serials:
        if ":" in s and s.split(":")[0].count(".") == 3:
            return s
    return serials[0] if serials else None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--no-build", action="store_true")
    ap.add_argument("--no-launch", action="store_true")
    ap.add_argument("--connect", default="")
    ap.add_argument("--task", default="app-mirror:assembleDebug")
    ap.add_argument("--apk", default=APK_REL)
    args = ap.parse_args()

    adb = find_adb()
    if not adb:
        print("ERROR: adb not found. Set ANDROID_HOME or install platform-tools.", file=sys.stderr)
        return 1
    print(f"adb: {adb}", flush=True)

    if args.connect:
        run([adb, "connect", args.connect])

    serials = adb_devices(adb)
    if not serials:
        print("No device connected.")
        print("  1) USB: enable Developer options -> USB debugging, plug cable, tap 'Allow'.")
        print("  2) Wireless: Developer options -> Wireless debugging -> Pair device,")
        print("     then: adb pair <ip:pair-port>  and  --connect <ip:port>")
        run([adb, "devices"])
        return 1

    serial = pick_serial(serials)
    print(f"Device(s): {', '.join(serials)}", flush=True)
    if len(serials) > 1:
        print(f"Multiple entries; using: {serial}", flush=True)

    if not args.no_build:
        # force JDK 23
        jdk = r"D:\java\jdk-23"
        if Path(jdk, "bin", "java.exe").is_file():
            os.environ["JAVA_HOME"] = jdk
            os.environ["PATH"] = jdk + r"\bin;" + os.environ["PATH"]
        print(f"\nBuilding ({args.task}) ...", flush=True)
        r = run([str(ROOT / "gradlew.bat"), args.task], cwd=str(ROOT))
        if r.returncode != 0:
            print(f"FAIL: Gradle build failed (exit {r.returncode}).", file=sys.stderr)
            return r.returncode

    apk = ROOT / args.apk
    if not apk.is_file():
        print(f"FAIL: APK not found: {apk}", file=sys.stderr)
        return 1
    size_mb = apk.stat().st_size / (1024 * 1024)
    print(f"APK: {apk} ({size_mb:.1f} MB)", flush=True)

    print("\nInstalling ...", flush=True)
    proc = subprocess.run([adb, "-s", serial, "install", "-r", "-d", str(apk)],
                         capture_output=True, text=True)
    out = (proc.stdout or "") + (proc.stderr or "")
    print(out, flush=True)
    if proc.returncode != 0:
        if "UPDATE_INCOMPATIBLE" in out:
            print("Signatures differ; uninstalling existing com.orbit first ...", flush=True)
            subprocess.run([adb, "-s", serial, "uninstall", PACKAGE])
            proc = subprocess.run([adb, "-s", serial, "install", "-r", "-d", str(apk)],
                                 capture_output=True, text=True)
            print((proc.stdout or "") + (proc.stderr or ""), flush=True)
        if proc.returncode != 0:
            print(f"FAIL: adb install failed (exit {proc.returncode}).", file=sys.stderr)
            return proc.returncode

    if not args.no_launch:
        print(f"\nLaunching {ACTIVITY} ...", flush=True)
        run([adb, "-s", serial, "shell", "am", "start", "-n", ACTIVITY])
        run([adb, "-s", serial, "shell", "monkey", "-p", PACKAGE,
             "-c", "android.intent.category.LAUNCHER", "1"])

    print(f"\nDONE - installed on {serial}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
