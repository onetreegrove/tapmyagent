"""Resolve a release tag, stage versions in disposable checkouts, and assemble verified assets."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess

ROOT = Path(__file__).resolve().parents[1]


def version(tag):
    m = re.fullmatch(r"v(0|[1-9][0-9]?)\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})(?:-rc\.([1-9][0-9]?))?", tag)
    if not m:
        raise ValueError("Expected vX.Y.Z or vX.Y.Z-rc.N")
    major, minor, patch, rc = m.groups()
    stage = int(rc) if rc else 99
    code = ((int(major) * 1000 + int(minor)) * 1000 + int(patch)) * 100 + stage
    if not 35 < code <= 2100000000 or rc == "99":
        raise ValueError("Version outside Android versionCode range (RC 1..98)")
    return tag[1:], code


def replace(path, pattern, replacement):
    text, count = re.subn(pattern, replacement, path.read_text(), flags=re.M)
    if count != 1:
        raise ValueError(f"Expected one version field in {path}")
    path.write_text(text)


def android_version(tag):
    name, code = version(tag)
    return dict(tag=tag, versionName=name, versionCode=code)


def check_apk(badging, root=ROOT, tag=None):
    fields = json.loads((root / "android/release-version.json").read_text())
    expected = android_version(tag or fields["tag"])
    attrs = dict(re.findall(r"(\w+)='([^']*)'", badging.splitlines()[0]))
    if fields != expected or any(attrs.get(k) != str(expected[k]) for k in ("versionName", "versionCode")):
        raise ValueError(f"Rebuild the APK for {expected['tag']} ({expected['versionCode']})")
    return expected["versionName"]


def prepare(tag, root=ROOT):
    fields = android_version(tag)
    name = fields["versionName"]
    (root / "android/release-version.json").write_text(json.dumps(fields, indent=2) + "\n")
    for file in ("Cargo.toml", "Cargo.lock"):
        replace(root / "server-rs" / file, r'^(name = "tapmyagent"\nversion = )".*"$', rf'\g<1>"{name}"')


def git(*args):
    return subprocess.check_output(["git", *args], text=True, cwd=ROOT).strip()


def assemble(tag):
    name, code = version(tag)
    src = ROOT / "incoming"
    out = ROOT / "dist"
    out.mkdir()
    files = {}
    for arch in ("arm64", "x86_64"):
        files[f"TapMyAgent-Mac-{name}-{arch}.pkg"] = src / f"mac-{arch}/TapMyAgent-Mac-{name}-{arch}-internal.pkg"
        files[f"TapMyAgent-Mac-{name}-{arch}-notices.zip"] = src / f"mac-{arch}/TapMyAgent-Mac-notices.zip"
    files[f"TapMyAgent-Android-{name}.apk"] = src / f"android-signed/TapMyAgent-Android-{name}-signed.apk"
    files[f"TapMyAgent-Android-{name}-notices.zip"] = src / "android-unsigned/TapMyAgent-Android-notices.zip"
    sums = []
    for filename, path in sorted(files.items()):
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        if Path(str(path) + ".sha256").read_text().split() != [digest, path.name]:
            raise ValueError(f"Bad checksum for {filename}")
        shutil.copyfile(path, out / filename)
        sums.append(f"{digest}  {filename}\n")
    (out / "SHA256SUMS").write_text("".join(sums))
    previous = next((t for t in git("tag", "--merged", "HEAD", "--sort=-version:refname", "-l", "v*").splitlines()
                     if re.fullmatch(r"v\d+\.\d+\.\d+", t) and t != tag and git("rev-list", "-1", t) != git("rev-parse", "HEAD")), "")
    log = git("log", "--no-merges", "-50", "--format=%h %s", previous + "..HEAD" if previous else "HEAD")
    entries = "\n".join("- " + line.replace("@", "＠").replace("<", "&lt;")[:200] for line in log.splitlines())
    pin = (ROOT / "android/release-signer.sha256").read_text().strip()
    notes = f"""## TapMyAgent {name}

- Android · versionCode {code} · 签名证书 SHA-256 `{pin}`
- macOS · Apple Silicon 选择 arm64，Intel 选择 x86_64。安装包未经 Developer ID 签名和 Apple 公证。
- 请先核对 SHA256SUMS。[安装与升级指南](https://github.com/onetreegrove/tapmyagent/blob/{git('rev-parse', 'HEAD')}/docs/release.md)

## 变更记录（最多 50 条）

{entries}
"""
    (ROOT / "release-notes.md").write_text(notes)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["validate", "prepare", "assemble", "check-apk"])
    parser.add_argument("tag", nargs="?")
    args = parser.parse_args()
    if args.action == "check-apk":
        import sys
        print(check_apk(sys.stdin.read(), tag=args.tag))
        sys.exit(0)
    if not args.tag:
        parser.error("Expected a tag")
    print(*version(args.tag))
    if args.action == "prepare":
        prepare(args.tag)
    elif args.action == "assemble":
        assemble(args.tag)
