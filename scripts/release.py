"""Assemble one local distribution. Never create a tag or publish a release."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

from mac_release import ROOT, TARGETS, output, package, require, version
sys.path.insert(0, str(ROOT / "updates"))
import sign

DEST = ROOT / "artifacts/distribution"
COMMON = {"INSTALL.md", "PRIVACY.md", "THIRD_PARTY.md", "NOTICES.txt", "build.json"}


def checksum(folder, names):
    lines = []
    for name in sorted(names):
        path = folder / name
        require(path.is_file() and not path.is_symlink() and path.stat().st_size, f"交付文件异常 {name}")
        digest = hashlib.sha256()
        with path.open("rb") as src:
            for chunk in iter(lambda: src.read(1024 * 1024), b""):
                digest.update(chunk)
        lines.append(f"{digest.hexdigest()}  {name}\n")
    return "".join(lines)


def verify_notices(folder):
    index = (folder / "THIRD_PARTY.md").read_text(encoding="utf-8")
    ids = set(re.findall(r"\b[0-9a-f]{16}\b", index))
    parts = re.split(rb"^===== ([0-9a-f]{16}) =====\n", (folder / "NOTICES.txt").read_bytes(), flags=re.M)
    require(ids and not parts[0] and len(ids) * 2 + 1 == len(parts), "许可清单与原文数量不符")
    for key, body in zip(parts[1::2], parts[2::2]):
        digest = hashlib.sha256(body.strip()).hexdigest()[:16]
        require(digest == key.decode() and digest in ids, "许可原文已变更或未被引用")
        ids.remove(digest)


def finish(folder, names):
    require({f.name for f in folder.iterdir()} == names, "交付目录文件不符")
    with (folder / "SHA256SUMS").open("x") as f:
        f.write(checksum(folder, names))
    subprocess.run(["shasum", "-a", "256", "-c", "SHA256SUMS"], cwd=folder, check=True)


def android(folder, code, signed):
    # SDK and JDK are only required for Android packaging.
    os.environ.setdefault("ANDROID_HOME", os.environ.get("ANDROID_SDK_ROOT", str(Path.home() / "Library/Android/sdk")))
    java = Path(os.environ.get("JAVA_HOME", "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"))
    if java.is_dir():
        os.environ["JAVA_HOME"] = str(java)
        os.environ["PATH"] = str(java / "bin") + os.pathsep + os.environ["PATH"]
    from android_delivery import verify, NOTICES
    from android_release import TOOLS
    source = ROOT / "artifacts/mobile" / (("release-" if signed else "candidate-") + str(code))
    require(not source.is_symlink() and source.is_dir() and not any(p.is_symlink() for p in source.iterdir()),
            "缺少安全的 Android 构建目录，请先构建相应渠道的 APK")
    files, row = verify(source, code, candidate=not signed)
    require(all(name in files for name in NOTICES), "缺少构建时的许可清单")
    apk = row["file"]
    for name, data in files.items():
        (folder / name).write_bytes(data)
    permissions = output(TOOLS / "aapt", "dump", "permissions", folder / apk)
    require(("android.permission.REQUEST_INSTALL_PACKAGES" in permissions) == signed, "安装权限与渠道不符")
    with zipfile.ZipFile(folder / apk) as bundle:
        for name in bundle.namelist():
            data = bundle.read(name)
            require(os.fsencode(Path.home()) not in data and os.fsencode(ROOT) not in data,
                    f"APK 含本机路径 {name}")
    build = json.loads(files["build.json"])
    if signed:
        require(row["commit"] == output("git", "rev-parse", "HEAD"), "请在对应的构建提交上组装正式包")
    else:
        build["source"] = row.pop("commit")
        build["builds"] = [row]
    return build, row["versionName"], {apk}


def assemble(args):
    mac = args.product == "gateway"
    require(mac == (args.code is None), "仅 Android 必须提供 --code")
    require(mac or 1 <= args.code <= 2100000000, "Android 构建编号无效")
    require(not args.notarize or (mac and args.signed), "仅签名 Mac 包可申请公证")
    require(bool(args.key) == bool(args.notes), "清单签名需要同时指定私钥和更新说明")
    require(not args.key or (args.signed and (not mac or args.notarize)), "演练包或未经公证的 Mac 包不能生成正式更新")
    head = output("git", "rev-parse", "HEAD")
    dirty = bool(output("git", "status", "--porcelain"))
    require(not args.signed or not dirty, "正式组装需要干净的已提交代码")
    channel = "signed" if args.signed else "internal"
    dest = DEST / f"{args.product}-{version() if mac else args.code}-{channel}"
    require(not dest.exists() and not dest.is_symlink(), "输出目录已存在，拒绝覆盖")
    DEST.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=DEST) as tmp:
        folder = Path(tmp) / "files"
        folder.mkdir()
        if mac:
            build = package(folder, args.signed, args.notarize)
            ver = build["version"]
            names = {f"TapMyAgent-Mac-{ver}-{arch}.pkg" for arch in TARGETS}
            tag = f"tauri-gateway-v{ver}"
            guide = "mac-install.md"
        else:
            build, ver, names = android(folder, args.code, args.signed)
            tag = f"tauri-android-v{ver}-{args.code}"
            guide = "android-install.md"
        verify_notices(folder)
        # Validate file names, tag, size and version using the updater's own format.
        sign.manifest(tag, folder, "")
        if not args.signed:
            renamed = {}
            for name in names:
                path = Path(name)
                renamed[name] = f"{path.stem}-internal{path.suffix}"
                (folder / name).rename(folder / renamed[name])
            if not mac:
                build["builds"][0]["file"] = renamed[build["builds"][0]["file"]]
            names = set(renamed.values())
        build.update(channel=channel, head=head, dirty=dirty, updateSigned=bool(args.key))
        if args.signed:
            build["tag"] = tag
        (folder / "build.json").write_text(json.dumps(build, indent=2, ensure_ascii=False) + "\n")
        shutil.copyfile(ROOT / "docs" / guide, folder / "INSTALL.md")
        shutil.copyfile(ROOT / "docs/privacy.md", folder / "PRIVACY.md")
        if args.key:
            require(not args.key.resolve().is_relative_to(DEST.resolve()), "签名私钥不能放在交付目录")
            sign.sign(tag, folder, args.notes.read_text(encoding="utf-8"), args.key)
            names.add("update.json")
        finish(folder, names | COMMON)
        folder.rename(dest)
    print(dest)


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("product", choices=["gateway", "android"])
    parser.add_argument("--code", type=int)
    parser.add_argument("--signed", action="store_true", help="Use Developer ID or a pinned release APK")
    parser.add_argument("--notarize", action="store_true", help="Submit signed Mac packages to Apple")
    parser.add_argument("--key", type=Path, help="Sign the update manifest using a private key outside the distribution")
    parser.add_argument("--notes", type=Path)
    assemble(parser.parse_args())
