"""Sign an already assembled local release. No network requests or publication."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess

PUBLIC = Path(__file__).with_name("public.b64")


def manifest(tag, folder, notes):
    match = re.fullmatch(
        r"tauri-(android|gateway)-v((0|[1-9][0-9]?)\.(0|[1-9][0-9]{0,2})\."
        r"(0|[1-9][0-9]{0,2})(?:-rc\.([1-9][0-9]?))?)(?:-([1-9][0-9]{0,9}))?", tag)
    if not match:
        raise ValueError("无效的更新标签")
    platform, version, major, minor, patch, rc, build = match.groups()
    if rc == "99" or len(notes) > 3500:
        raise ValueError("候选版本号或更新说明长度无效")
    if platform == "android":
        if not build or int(build) > 2_100_000_000:
            raise ValueError("Android 标签需要有效的构建编号")
        code = int(build)
        product = "com.tapmyagent.client"
        files = {"android": f"TapMyAgent-{version}-{code}-arm64.apk"}
    else:
        if build:
            raise ValueError("网关标签不能包含 Android 构建编号")
        product = "tapmyagent-gateway"
        code = ((int(major) * 1000 + int(minor)) * 1000 + int(patch)) * 100 + int(rc or 99)
        files = {a: f"TapMyAgent-Mac-{version}-{a}.pkg" for a in ("arm64", "x86_64")}
    data = dict(product=product, version=version, code=code, notes=notes)
    for field, filename in files.items():
        path = folder / filename
        if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= 200_000_000:
            raise ValueError(f"缺少有效的安装包 {filename}")
        digest = hashlib.sha256()
        with path.open("rb") as f:
            for chunk in iter(lambda: f.read(1024 * 1024), b""):
                digest.update(chunk)
        data[field] = digest.hexdigest()
    return json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode()


def sign(tag, folder, notes, key):
    if key.is_symlink() or not key.is_file() or key.stat().st_mode & 0o077 or key.stat().st_uid != os.getuid():
        raise ValueError("需使用本人所有的私有密钥文件")
    if key.resolve().is_relative_to(folder.resolve()):
        raise ValueError("签名密钥不能放在发布目录")
    payload = manifest(tag, folder, notes)
    public = subprocess.check_output(["openssl", "rsa", "-in", key, "-RSAPublicKey_out", "-outform", "DER"])
    if public != base64.b64decode(PUBLIC.read_bytes().strip(), validate=True):
        raise ValueError("签名密钥与程序内置公钥不匹配")
    signature = subprocess.check_output(["openssl", "dgst", "-sha256", "-sign", key], input=payload)
    envelope = dict(payload=base64.b64encode(payload).decode(), signature=base64.b64encode(signature).decode())
    blob = json.dumps(envelope).encode()
    if len(blob) > 65536:
        raise ValueError("更新清单过大")
    with (folder / "update.json").open("xb") as out:
        out.write(blob)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tag")
    parser.add_argument("folder", type=Path)
    parser.add_argument("--notes", type=Path, required=True)
    parser.add_argument("--key", type=Path, required=True)
    args = parser.parse_args()
    sign(args.tag, args.folder, args.notes.read_text(encoding="utf-8"), args.key)
