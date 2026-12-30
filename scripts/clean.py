"""Preview or prune rebuildable caches. Keep debug dependencies by default."""
import argparse
import os
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CLIENT = "client/src-tauri/target"
GATEWAY = "gateway/target"
RC = ("rc2-checkout", "rc3-2d2297f", "pairing-rc4", "version-rc5")
CACHES = [
    *(f"{base}/{part}" for base in (CLIENT, GATEWAY)
      for part in ("debug/incremental", "release", "x86_64-pc-windows-gnu")),
    f"{CLIENT}/aarch64-apple-ios",
    f"{CLIENT}/aarch64-apple-ios-sim",
    f"{CLIENT}/aarch64-linux-android/release",
    "client/src-tauri/gen/apple/Externals/arm64",
    "build/main-cache/android/app/build",
    *(f"artifacts/{rc}/android/app/build" for rc in RC),
    "artifacts/mac-build",
    *(f"artifacts/{rc}/artifacts/mac-build" for rc in RC),
]
DEEP_CACHES = [
    # Keep top-level binaries, the Android JNI symlink target and app bundles.
    *(f"{base}/debug/{part}"
      for base in (CLIENT, GATEWAY, f"{CLIENT}/aarch64-linux-android")
      for part in ("deps", ".fingerprint", "build")),
    f"{CLIENT}/aarch64-linux-android/debug/incremental",
    "client/src-tauri/gen/android/app/build/intermediates",
]
KEEP = (".pem", ".key", ".crt", ".cer", ".der", ".p12", ".pfx", ".jks",
        ".keystore", ".mobileprovision", ".sqlite", ".sqlite3", ".db",
        ".apk", ".aab", ".ipa", ".dmg", ".pkg", ".zip")


def prune(folder, apply, seen):
    size = 0
    for base, dirs, files in os.walk(folder, topdown=False, followlinks=False):
        for name in files:
            path = Path(base, name)
            if path.is_symlink() or name.lower().endswith(KEEP) or name.startswith(".env"):
                continue
            stat = path.stat()
            inode = (stat.st_dev, stat.st_ino)
            if inode not in seen:
                size += stat.st_blocks * 512
                if stat.st_nlink > 1:
                    seen.add(inode)
            if apply:
                path.unlink()
        if apply and not os.listdir(base):
            os.rmdir(base)
    return size


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply", action="store_true", help="delete the listed caches")
    parser.add_argument("--deep", action="store_true",
                        help="also prune host and Android debug dependency caches")
    args = parser.parse_args()
    os.chdir(ROOT)
    targets = []
    for relative in CACHES + (DEEP_CACHES if args.deep else []):
        path = ROOT / relative
        if not path.is_dir():
            continue
        if path.resolve() != path or subprocess.check_output(
            ["git", "ls-files", "--", relative]
        ) or subprocess.run(["git", "check-ignore", "-q", "--", relative]).returncode:
            raise SystemExit(f"拒绝清理非忽略目录、跟踪文件或链接路径 {relative}")
        targets.append(path)
    seen = set()
    total = 0
    for path in targets:
        size = prune(path, args.apply, seen)
        if size:
            print(f"{size / 2**20:8.1f} MiB  {path.relative_to(ROOT)}")
        total += size
    print("已清理" if args.apply else "预览，未删除", f"{total / 2**30:.2f} GiB")


if __name__ == "__main__":
    main()
