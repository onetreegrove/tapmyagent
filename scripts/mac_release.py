"""Stage the Mac gateway. Only an explicit signed build contacts Apple."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "client/scripts"))
from android_notices import library_notices, notice_files

TARGETS = {"arm64": "aarch64-apple-darwin", "x86_64": "x86_64-apple-darwin"}
LOCATION = "/usr/local/libexec/tapmyagent"
IDENTIFIER = "com.tapmyagent.gateway"


def output(*args):
    return subprocess.check_output(args, cwd=ROOT, text=True).strip()


def run(*args):
    subprocess.run(args, cwd=ROOT, check=True)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def notices():
    packages = {}
    for target in TARGETS.values():
        graph = json.loads(output("cargo", "metadata", "--offline", "--locked", "--format-version", "1",
                                  "--manifest-path", "gateway/Cargo.toml", "--filter-platform", target))
        for pkg in graph["packages"]:
            if pkg["id"] != graph["resolve"]["root"]:
                packages[pkg["id"]] = (pkg["name"], pkg["version"], pkg["license"],
                                       Path(pkg["manifest_path"]).parent)
    lines = ["# Mac 网关第三方依赖清单", "",
             "合并 Apple Silicon 与 Intel 的 Cargo 锁定依赖。包含构建工具与宏，原文编号对应 NOTICES.txt。", ""]
    texts, sources, _ = library_notices(lines, [("Rust", packages.values())])
    return notice_files(lines + sources, texts)


def version():
    manifest = (ROOT / "gateway/Cargo.toml").read_text()
    return re.search(r'^version = "([^"]+)"$', manifest, re.M)[1]


def check_payload(path, arch, expected):
    require(path.is_file() and not path.is_symlink(), "网关文件异常")
    require(output("xcrun", "lipo", "-archs", path) == arch, "网关架构不符")
    run("codesign", "--verify", "--strict", path)
    require(output(path, "--version") == "tapmyagent " + expected, "程序版本不符")


def verify(pkg, binary, arch, expected, signed):
    with tempfile.TemporaryDirectory() as temp:
        expanded = Path(temp) / "expanded"
        run("/usr/sbin/pkgutil", "--expand-full", pkg, expanded)
        fields = ET.parse(expanded / "PackageInfo").getroot().attrib
        require(fields.get("identifier") == IDENTIFIER and fields.get("version") == expected
                and fields.get("install-location") == LOCATION, "PKG 标识、版本或路径错误")
        payload = expanded / "Payload"
        tool = payload / "tapmyagent"
        require(not (expanded / "Scripts").exists() and not payload.is_symlink()
                and list(payload.iterdir()) == [tool] and tool.read_bytes() == binary.read_bytes(),
                "PKG 内容与构建不符")
        check_payload(tool, arch, expected)
        if signed:
            require("Developer ID Installer:" in output("/usr/sbin/pkgutil", "--check-signature", pkg),
                    "未找到 Developer ID Installer 签名")
        run(sys.executable, ROOT / "gateway/tests/distribution.py", tool)


def package(dest, signed=False, notarize=False):
    require(not notarize or signed, "公证前需要签名")
    if signed:
        for var, prefix in (("MAC_APP_IDENTITY", "Developer ID Application: "),
                            ("MAC_INSTALLER_IDENTITY", "Developer ID Installer: ")):
            require(os.environ.get(var, "").startswith(prefix), f"缺少 {var}")
    if notarize:
        require(os.environ.get("NOTARY_PROFILE"), "缺少 NOTARY_PROFILE")
    expected = version()
    run("bash", "scripts/build-mac-release.sh")
    for arch, target in TARGETS.items():
        pkg = dest / f"TapMyAgent-Mac-{expected}-{arch}.pkg"
        with tempfile.TemporaryDirectory() as temp:
            payload = Path(temp) / "payload"
            payload.mkdir()
            binary = payload / "tapmyagent"
            shutil.copyfile(ROOT / "artifacts/mac-build" / target / "release/tapmyagent", binary)
            binary.chmod(0o755)
            args = []
            if signed:
                run("codesign", "--force", "--timestamp", "--options", "runtime", "--sign",
                    os.environ["MAC_APP_IDENTITY"], binary)
                args = ["--sign", os.environ["MAC_INSTALLER_IDENTITY"], "--timestamp"]
            else:
                run("codesign", "--force", "--sign", "-", binary)
            check_payload(binary, arch, expected)
            run("pkgbuild", "--root", payload, "--install-location", LOCATION,
                "--identifier", IDENTIFIER, "--version", expected, "--ownership", "recommended", *args, pkg)
            verify(pkg, binary, arch, expected, signed)
    if notarize:
        for pkg in sorted(dest.glob("*.pkg")):
            run("xcrun", "notarytool", "submit", pkg, "--keychain-profile", os.environ["NOTARY_PROFILE"], "--wait")
            run("xcrun", "stapler", "staple", pkg)
            run("xcrun", "stapler", "validate", pkg)
            run("spctl", "--assess", "--type", "install", pkg)
    for name, content in notices().items():
        (dest / name).write_bytes(content)
    return dict(version=expected, architectures=list(TARGETS), signing="Developer ID" if signed else "ad-hoc binary, unsigned PKG",
                notarized=notarize)
