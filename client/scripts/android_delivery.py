"""Verify a local release without the signing key and assemble a review ZIP."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile
import zipfile

from android_notices import collect
from android_release import CLIENT, PACKAGE, PIN, ROOT, check_apk, output, require, verify_signature

NOTICES = ("THIRD_PARTY.md", "NOTICES.txt")


def sha(data):
    return hashlib.sha256(data).hexdigest()


def checksums(files):
    return "".join(f"{sha(data)}  {name}\n" for name, data in sorted(files.items()))


def verify(folder, code, *, candidate=False):
    data = json.loads((folder / "build.json").read_bytes())
    package = PACKAGE + ".candidate" if candidate else PACKAGE
    pinned = PIN.read_text().strip()
    pin = data["signerSha256"]
    require(data["package"] == package and re.fullmatch("[0-9a-f]{64}", pin) and
            (pin != pinned if candidate else pin == pinned), "包名或签名指纹不符")
    require(len(data["builds"]) == 1, "应仅包含一个正式构建")
    row = data["builds"][0]
    version, commit = row["versionName"], row["commit"]
    require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:[-+][A-Za-z0-9.+-]+)?", version)
            and re.fullmatch("workspace:[0-9a-f]{64}" if candidate else "[0-9a-f]{40}", commit), "无效的版本或提交")
    name = f"TapMyAgent-{version}-{code}-arm64.apk"
    require(row["versionCode"] == code and row["file"] == name, "构建编号或文件名不符")
    require(set(data) == {"package", "signerSha256", "builds"} and
            set(row) == {"versionName", "versionCode", "file", "commit"}, "构建记录包含意外字段")
    files = {name: (folder / name).read_bytes()}
    if any((folder / n).exists() for n in NOTICES):
        for n in NOTICES:
            files[n] = (folder / n).read_bytes()
            require(files[n].strip(), "许可文件为空")
    actual = (folder / "SHA256SUMS").read_text().splitlines()
    require(sorted(actual) == sorted(checksums(files).splitlines()), "文件摘要或清单不符")
    check_apk(folder / name, package, code, version)
    verify_signature(folder / name, pin)
    files["build.json"] = (json.dumps(data, indent=2) + "\n").encode()
    return files, row


def reconstruct(row, apk):
    # Older builds didn't archive their resolved dependency graph.
    commit = row["commit"]
    manifest = json.loads(output("git", "show", f"{commit}:client/package.json"))
    current = json.loads((CLIENT / "package.json").read_bytes())
    for data in (manifest, current):
        data.pop("scripts", None)
    require(manifest == current, "依赖输入有变化 package.json")
    for name in ("bun.lock", "src-tauri/Cargo.lock", "src-tauri/Cargo.toml",
                 "src-tauri/build.rs", "src-tauri/tauri.conf.json"):
        original = output("git", "show", f"{commit}:client/{name}")
        require(original == (CLIENT / name).read_text().strip(), f"依赖输入有变化 {name}")
    return collect(CLIENT, apk, f"构建后补录 · {commit} · Android 依赖使用本机生成工程离线解析。")


def deliver(folder, code, backfill):
    files, row = verify(folder, code)
    if NOTICES[0] not in files:
        require(backfill, "历史构建缺少许可清单，核对依赖后用 --backfill 补录")
        files.update(reconstruct(row, folder / row["file"]))
    files["PRIVACY.md"] = (ROOT / "docs/privacy.md").read_bytes()
    files["INSTALL.md"] = (ROOT / "docs/android-install.md").read_bytes()
    files["SHA256SUMS"] = checksums(files).encode()
    # Only explicitly selected files are delivered. Never zip the working tree.
    dest = folder.parent / f"delivery-{code}"
    require(not dest.exists(), f"输出目录已存在，拒绝覆盖 {dest}")
    with tempfile.TemporaryDirectory(dir=folder.parent) as tmp:
        result = Path(tmp) / "output"
        result.mkdir()
        archive = result / row["file"].replace(".apk", ".zip")
        with zipfile.ZipFile(archive, "x", compression=zipfile.ZIP_DEFLATED) as bundle:
            for name, data in sorted(files.items()):
                bundle.writestr(name, data)
        with zipfile.ZipFile(archive) as bundle:
            require(set(bundle.namelist()) == set(files) and
                    all(bundle.read(n) == b for n, b in files.items()), "交付包校验失败")
        for name in NOTICES:
            (result / name).write_bytes(files[name])
        (result / "SHA256SUMS").write_text(checksums({archive.name: archive.read_bytes()}))
        result.rename(dest)
    return dest / archive.name


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--code", type=int, required=True)
    parser.add_argument("--backfill", action="store_true", help="reconstruct notices for older builds")
    args = parser.parse_args()
    print(deliver(ROOT / "artifacts/mobile" / f"release-{args.code}", args.code, args.backfill))
