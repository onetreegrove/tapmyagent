"""Build local, non-debuggable ARM64 APKs from Git revisions or a QA snapshot."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import tarfile
import tempfile
import zipfile

from android_notices import collect

CLIENT = Path(__file__).resolve().parents[1]
ROOT = CLIENT.parent
TOOLS = Path(os.environ["ANDROID_HOME"]) / "build-tools/37.0.0"
PIN = Path(__file__).with_name("android-signer.sha256")
KEYS = Path.home() / ".local/share/tapmyagent/release-keys"
PACKAGE = "com.tapmyagent.client"


def output(*args):
    return subprocess.check_output(args, cwd=ROOT, text=True).strip()


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def signer(keys):
    store, password = keys / "release.p12", keys / "password"
    for path in (keys, store, password):
        require(not path.is_symlink() and path.exists() and
                path.owner() == Path.home().owner() and not path.stat().st_mode & 0o077,
                f"签名文件不存在、所有者错误或权限过宽 {path}")
    der = subprocess.check_output([
        "keytool", "-exportcert", "-alias", "tapmyagent", "-keystore", store,
        "-storepass:file", password,
    ])
    return hashlib.sha256(der).hexdigest()


def test_key(keys):
    keys.mkdir(mode=0o700)
    password = keys / "password"
    password.write_text(secrets.token_hex(32))
    subprocess.run([
        "keytool", "-genkeypair", "-alias", "tapmyagent", "-keyalg", "RSA",
        "-keysize", "2048", "-validity", "30", "-dname", "CN=TapMyAgent QA",
        "-keystore", keys / "release.p12", "-storetype", "PKCS12",
        "-storepass:file", password,
    ], check=True)


def configure_updates(tauri, package):
    app = tauri / "gen/android/app"
    if package == PACKAGE and (tauri / "mobile/AppUpdates.java").is_file():
        # No install-source permission in preview, rehearsal or historical builds.
        manifest = app / "src/release/AndroidManifest.xml"
        manifest.parent.mkdir(parents=True, exist_ok=True)
        with manifest.open("x") as f:
            f.write('<manifest xmlns:android="http://schemas.android.com/apk/res/android">'
                    '<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />'
                    '</manifest>')


def stage(work, revision, package, code):
    # Generate a fresh Android project for each build. The normal preview
    # project and its JNI namespace are never rewritten.
    commit = output("git", "rev-parse", "--verify", "--end-of-options", revision + "^{commit}")
    with tempfile.TemporaryFile() as archive:
        # Old revisions predate the shared update verifier.
        paths = ["client"]
        if output("git", "ls-tree", "--name-only", commit, "updates") == "updates":
            paths.append("updates")
        subprocess.run(["git", "archive", commit, *paths], cwd=ROOT, stdout=archive, check=True)
        archive.seek(0)
        with tarfile.open(fileobj=archive) as files:
            for entry in files:
                if entry.isdir():
                    continue
                target = work / entry.name
                require(entry.isfile() and target.resolve().is_relative_to(work), "非法构建路径")
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(files.extractfile(entry).read())
    return build(work, package, code, commit)


def workspace(work, code):
    # QA only. Include new source files without adding them to the Git index.
    paths = subprocess.check_output([
        "git", "ls-files", "-z", "--cached", "--others", "--exclude-standard", "--",
        "client/src", "client/src-tauri", "client/package.json", "client/bun.lock",
        "client/index.html", "client/mark.svg", "client/vite.config.ts", "client/tsconfig.json",
        "updates/feed.rs", "updates/public.b64", "updates/fixture.sig",
    ], cwd=ROOT)
    digest = hashlib.sha256()
    for raw in sorted(set(paths.split(b"\0")) - {b""}):
        src = ROOT / os.fsdecode(raw)
        if not src.exists() and not src.is_symlink():
            continue
        require(src.is_file() and not src.is_symlink() and src.resolve().is_relative_to(ROOT),
                "构建输入必须是仓库内的普通文件")
        data = src.read_bytes()
        digest.update(raw + b"\0" + hashlib.sha256(data).digest())
        target = work / src.relative_to(ROOT)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
    return build(work, PACKAGE + ".candidate", code, "workspace:" + digest.hexdigest())


def build(work, package, code, commit):
    client = work / "client"
    tauri = client / "src-tauri"
    config = tauri / "tauri.conf.json"
    data = json.loads(config.read_text())
    data.update(identifier=package, productName="TapMyAgent" if package == PACKAGE else "TapMyAgent QA")
    data["bundle"].setdefault("android", {}).update(versionCode=code, autoIncrementVersionCode=False)
    config.write_text(json.dumps(data, indent=2))
    env = dict(os.environ, CARGO_TARGET_DIR=str(CLIENT / "src-tauri/target"),
               VITE_ANDROID_BUILD=f'{data["version"]} ({code})')
    env["CARGO_ENCODED_RUSTFLAGS"] = "\x1f".join([
        f"--remap-path-prefix={Path.home()}=/build/home", f"--remap-path-prefix={ROOT}=/build/src",
        f"--remap-path-prefix={work}=/build/snapshot",
    ])
    def bun(*args):
        subprocess.run(["bun", *args], cwd=client, env=env, check=True)
    bun("install", "--frozen-lockfile")
    bun("run", "tauri", "android", "init", "--ci", "--skip-targets-install")
    app = tauri / "gen/android/app"
    configure_updates(tauri, package)
    # Rust registers this plugin by its fully qualified Java name.
    (app / "bridge.pro").write_text("-keep class com.tapmyagent.mobile.AndroidBridge { *; }\n")
    # Tauri 2.12 watches the old generated TauriActivity.kt but not the
    # destination directory. Invalidate only that package for a fresh project.
    subprocess.run(["cargo", "clean", "--release", "--target", "aarch64-linux-android",
                    "--offline", "-p", "tauri"], cwd=tauri, env=env, check=True)
    bun("run", "tauri", "android", "build", "--ci", "--target", "aarch64", "--apk")
    apk = app / "build/outputs/apk/universal/release/app-universal-release-unsigned.apk"
    require(apk.is_file(), "未找到未签名的 Release APK")
    if (tauri / "mobile/AppUpdates.java").is_file():
        permission = "android.permission.REQUEST_INSTALL_PACKAGES"
        declared = permission in output(TOOLS / "aapt", "dump", "permissions", apk)
        require(declared == (package == PACKAGE), "安装来源权限与发布通道不符")
    return apk, data["version"], commit


def check_apk(apk, package, code, version):
    badging = output(TOOLS / "aapt", "dump", "badging", apk)
    require(badging.startswith(f"package: name='{package}' versionCode='{code}' versionName='{version}'"),
            "包名或版本不匹配")
    require("application-debuggable" not in badging and "application-testOnly" not in badging,
            "禁止签署可调试或仅测试的应用")
    require("android.permission.ACCESS_LOCAL_NETWORK" in badging and
            "android.permission.ACCESS_NETWORK_STATE" in badging and
            f"launchable-activity: name='{package}.MainActivity'" in badging, "权限或启动入口缺失")
    require("native-code: 'arm64-v8a'" in badging.splitlines(), "预期仅包含 ARM64")
    with zipfile.ZipFile(apk) as z:
        require("lib/arm64-v8a/libtap_client.so" in z.namelist(), "客户端动态库缺失")
        for name in z.namelist():
            require(not name.lower().endswith((".key", ".p12", ".jks", ".keystore", ".pem",
                                               ".sqlite", "config.local.json")), "安装包包含本机文件")
            require(not re.search(rb"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----\s+[A-Za-z0-9+/=]{24,}",
                                  z.read(name)), "安装包中检测到私钥材料")
    subprocess.run([TOOLS / "zipalign", "-c", "-P", "16", "4", apk], check=True)


def sign(apk, target, keys, expected):
    password = "file:" + str(keys / "password")
    subprocess.run([
        TOOLS / "apksigner", "sign", "--ks", keys / "release.p12", "--ks-key-alias", "tapmyagent",
        "--ks-pass", password, "--v4-signing-enabled", "false",
        "--out", target, apk,
    ], check=True)
    verify_signature(target, expected)


def verify_signature(target, expected):
    report = output(TOOLS / "apksigner", "verify", "--verbose", "--print-certs", target)
    certs = re.findall(r" certificate SHA-256 digest: ([a-f0-9]{64})$", report, re.M)
    require(set(certs) == {expected} and "Number of signers: 1" in report.splitlines()
            and "Verified using v2 scheme (APK Signature Scheme v2): true" in report
            and "Verified using v3 scheme (APK Signature Scheme v3): true" in report,
            "签名证书或签名方案不匹配")
    subprocess.run([TOOLS / "zipalign", "-c", "-P", "16", "4", target], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="mode", required=True)
    release = commands.add_parser("android-release")
    release.add_argument("--code", type=int, required=True)
    release.add_argument("--revision", default="HEAD")
    rehearsal = commands.add_parser("android-rehearse")
    rehearsal.add_argument("--baseline", required=True)
    candidate = commands.add_parser("android-candidate")
    candidate.add_argument("--code", type=int, required=True)
    args = parser.parse_args()
    snapshot = args.mode == "android-candidate"
    qa = args.mode != "android-release"
    if args.mode == "android-rehearse":
        builds = [(1000, args.baseline), (1001, "HEAD"), (1002, args.baseline)]
    else:
        require(1 <= args.code <= 2100000000, "无效的 Android versionCode")
        builds = [(args.code, None if snapshot else args.revision)]
    package = PACKAGE + (".candidate" if snapshot else ".rehearsal" if qa else "")
    out = ROOT / "artifacts/mobile"
    out.mkdir(parents=True, exist_ok=True)
    dest = out / (f"candidate-{args.code}" if snapshot else "rehearsal" if qa else f"release-{args.code}")
    require(not dest.exists(), f"输出目录已存在，拒绝覆盖 {dest}")
    with tempfile.TemporaryDirectory(dir=out, prefix=".android-") as temp:
        base = Path(temp)
        keys = base / "keys" if qa else KEYS
        if qa:
            test_key(keys)
        expected = signer(keys)
        require(qa or expected == PIN.read_text().strip(), "正式证书与仓库指纹不一致")
        result = base / "output"
        result.mkdir()
        sums, records = [], []
        for code, revision in builds:
            with tempfile.TemporaryDirectory(dir=base) as work:
                if snapshot:
                    apk, version, commit = workspace(Path(work), code)
                else:
                    apk, version, commit = stage(Path(work), revision, package, code)
                check_apk(apk, package, code, version)
                target = result / f"TapMyAgent-{version}-{code}-arm64.apk"
                if not qa or snapshot:
                    for name, content in collect(Path(work) / "client", apk, f"构建时采集 · {commit}").items():
                        (result / name).write_bytes(content)
                        sums.append(f"{hashlib.sha256(content).hexdigest()}  {name}\n")
                sign(apk, target, keys, expected)
                sums.append(f"{hashlib.sha256(target.read_bytes()).hexdigest()}  {target.name}\n")
                records.append(dict(file=target.name, commit=commit, versionName=version, versionCode=code))
        (result / "SHA256SUMS").write_text("".join(sums))
        (result / "build.json").write_text(json.dumps(
            dict(package=package, signerSha256=expected, builds=records), indent=2) + "\n")
        result.rename(dest)
    print(dest)


if __name__ == "__main__":
    os.umask(0o077)
    # Gradle reads the shared ARM64 library after Cargo releases its lock.
    with (ROOT / "artifacts/mobile/.android-release.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        main()
