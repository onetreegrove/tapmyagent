"""Collect dependency declarations and bundled texts without compiling or downloading."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET
import zipfile


def read_json(*command, cwd):
    return json.loads(subprocess.check_output(command, cwd=cwd))


def rust_packages(client):
    data = read_json("cargo", "metadata", "--offline", "--locked", "--format-version", "1",
                     "--filter-platform", "aarch64-linux-android", "--features",
                     "tauri/custom-protocol", cwd=client / "src-tauri")
    nodes = {n["id"]: n for n in data["resolve"]["nodes"]}
    root = data["resolve"]["root"]
    queue, seen = [root], set()
    while queue:
        current = queue.pop()
        if current in seen:
            continue
        seen.add(current)
        for dep in nodes[current]["deps"]:
            if any(k["kind"] is None for k in dep["dep_kinds"]):
                queue.append(dep["pkg"])
    for p in data["packages"]:
        if p["id"] in seen and p["id"] != root:
            yield p["name"], p["version"], p["license"], Path(p["manifest_path"]).parent


def web_packages(client):
    lock = read_json("bun", "-e", 'console.log(JSON.stringify(Bun.JSONC.parse('
                     'await Bun.file("bun.lock").text())))', cwd=client)
    queue = list(lock["workspaces"][""]["dependencies"])
    seen = set()
    while queue:
        name = queue.pop()
        if name in seen:
            continue
        seen.add(name)
        folder = client / "node_modules" / name
        pkg = json.loads((folder / "package.json").read_text())
        entry = lock["packages"][name]
        if pkg["name"] != name or entry[0] != name + "@" + pkg["version"]:
            raise ValueError(f"前端依赖与锁文件不符 {name}")
        yield name, pkg["version"], pkg["license"], folder
        queue.extend(entry[2].get("dependencies", {}))


def pom_license(coordinate, seen=()):
    if coordinate in seen or not re.fullmatch(r"[\w.+-]+:[\w.+-]+:[\w.+-]+", coordinate):
        raise ValueError(f"无效的 Maven 依赖 {coordinate}")
    gradle = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
    folder = (gradle / "caches/modules-2/files-2.1").joinpath(*coordinate.split(":"))
    files = list(folder.glob("*/*.pom"))
    if len(files) != 1:
        raise ValueError(f"无法确定唯一的本地 POM {coordinate}")
    pom = ET.parse(files[0])
    names = [n.text for n in pom.findall("./{*}licenses/{*}license/{*}name")]
    if names:
        return " / ".join(names)
    parent = pom.find("./{*}parent")
    if parent is None:
        raise ValueError(f"没有许可声明 {coordinate}")
    return pom_license(":".join(parent.findtext("{*}" + field)
                                for field in ("groupId", "artifactId", "version")), seen + (coordinate,))


def android_packages(client):
    project = client / "src-tauri/gen/android"
    init = Path(__file__).with_name("android-dependencies.gradle").resolve()
    report = subprocess.check_output([
        "./gradlew", "--offline", "--no-configuration-cache", "--console=plain", "-q",
        "-I", init, ":app:reportReleaseLibraries",
    ], cwd=project, text=True)
    lines = [line[14:] for line in report.splitlines() if line.startswith("TMA_LIBRARIES ")]
    if len(lines) != 1:
        raise ValueError("未找到 Android 运行库列表")
    for coord in json.loads(lines[0]):
        name, version = coord.rsplit(":", 1)
        yield name, version, pom_license(coord)


# These crates omit the workspace license in their published tarballs.
# Only reuse sibling texts checked against the specified upstream revisions.
SUPPLEMENTS = {
    ("alloc-stdlib", "0.3.0"): ("alloc-no-stdlib", "LICENSE",
        "dropbox/rust-alloc-no-stdlib/0a81fd6928ea3b33c8cd484aa4575d50ffb98012/LICENSE"),
    ("delegate", "0.13.5"): ("crc32fast", "LICENSE-APACHE",
        "kobzol/rust-delegate/b129d4cbf4cc499eff7743365dcb0fe5d8d2e820/LICENSE-APACHE"),
    ("jni-sys-macros", "0.4.1"): ("jni-sys", "LICENSE-MIT",
        "jni-rs/jni-sys/64d77b7a5f119d7b55b4e2c169a4668067ff59e6/LICENSE-MIT"),
    ("ndk", "0.9.0"): (None, "ndk-MIT.txt",
        "rust-mobile/ndk/49bbbba16c58ff63cb8a0ad0eca5a9fb7ecaec25/LICENSE-MIT"),
    ("ndk-sys", "0.6.0+11769913"): (None, "ndk-MIT.txt",
        "rust-mobile/ndk/49bbbba16c58ff63cb8a0ad0eca5a9fb7ecaec25/LICENSE-MIT"),
    ("ndk-context", "0.1.1"): (None, "ndk-MIT.txt",
        "rust-windowing/android-ndk-rs/10f2ba388fca20f7349996ebae26ccda7a6fda5c/LICENSE-MIT"),
    ("russh", "0.67.1"): ("zeroize", "LICENSE-APACHE",
        "warp-tech/russh/44cdd087752f990b02e32ed6558c39050d3bc715/LICENSE.txt"),
    ("russh-cryptovec", "0.66.2"): ("zeroize", "LICENSE-APACHE",
        "warp-tech/russh/783e717f416b0d57b4d85ffb64de6853fb519634/LICENSE.txt"),
    ("russh-util", "0.66.0"): ("zeroize", "LICENSE-APACHE",
        "warp-tech/russh/407355ec6e961934e35c0da37ba3a14cf3a40068/LICENSE.txt"),
    ("selectors", "0.38.0"): ("cssparser", "LICENSE",
        "servo/stylo/572ecba2d1600e7c3d490586692a209faf703baa/selectors/lib.rs"),
}


def library_notices(lines, groups):
    texts, sources = {}, []
    def include(data):
        # Keep upstream text intact. Identical notices share a single entry.
        text = data.decode("utf-8-sig").strip()
        if not text:
            raise ValueError("许可文件为空")
        key = hashlib.sha256(text.encode()).hexdigest()[:16]
        texts[key] = text
        return key

    pattern = re.compile(r"^(?:licen[sc]e|notice|copying|copyright)(?:$|[._-])", re.I)
    for title, packages in groups:
        rows = sorted(packages)
        folders = {row[0]: row[3] for row in rows}
        lines.extend([f"## {title} · {len(rows)}", "", "| 名称 | 版本 | 许可声明 | 原文编号 |",
                      "| --- | --- | --- | --- |"])
        for name, version, license_name, folder in rows:
            if not license_name:
                raise ValueError(f"未声明许可 {name}")
            candidates = [f for f in folder.iterdir() if pattern.match(f.name)]
            if name in ("aws-lc-sys", "ring"):
                candidates.extend(folder.glob("*/**/LICENSE*"))
            keys = sorted({include(p.read_bytes()) for p in candidates
                           if p.is_file() and not p.is_symlink() and p.suffix not in (".rs", ".py")})
            if not keys and (name, version) in SUPPLEMENTS:
                sibling, filename, url = SUPPLEMENTS[name, version]
                base = folders[sibling] if sibling else Path(__file__).parent / "licenses"
                keys = [include((base / filename).read_bytes())]
                sources.append(f"- [{name} {version}](https://raw.githubusercontent.com/{url}) · {keys[0]}")
            if not keys:
                raise ValueError(f"缺少许可文件，请核对 {name} {version}")
            refs = ", ".join(keys)
            lines.append(f"| {name} | {version} | {license_name} | {refs} |")
        lines.append("")
    return texts, sources, include


def notice_files(lines, texts):
    return {"THIRD_PARTY.md": ("\n".join(lines) + "\n").encode(),
            "NOTICES.txt": "".join(f"===== {k} =====\n{v}\n\n" for k, v in sorted(texts.items())).encode()}


def collect(client, apk, source):
    lines = ["# Android 第三方依赖清单", "", source, "",
             "按 Android ARM64 的 Cargo 普通依赖、Bun 生产依赖和 Gradle Release 运行库列出。"
             "清单可能包含宏、编译器或优化时移除的代码，不代表逐项二进制归属鉴定。"
             "Tauri 的 Android 工程计入 Rust 的 tauri 包。原文编号对应 NOTICES.txt。", ""]
    texts, sources, include = library_notices(lines, (
        ("Rust", rust_packages(client)), ("JavaScript", web_packages(client))))
    android = sorted(android_packages(client))
    lines.extend([f"## Android · {len(android)}", "", "| Maven 坐标 | 版本 | POM 许可声明 |",
                  "| --- | --- | --- |"])
    lines.extend(f"| {name} | {version} | {license_name} |" for name, version, license_name in android)
    lines.extend(["", "## APK 中的附加声明", ""])
    with zipfile.ZipFile(apk) as archive:
        for path in sorted(archive.namelist()):
            if path.startswith("META-INF/") and re.search(r"(?:LICENSE|NOTICE)(?:\.[a-z]+)?$", path, re.I):
                lines.append(f"- {path} · {include(archive.read(path))}")
    lines.extend(["", "## 补充许可来源", "", "以下包的源码归档缺少顶层许可文件。"
                  "selectors 的源码声明使用 MPL-2.0，原文沿用 cssparser 的 MPL-2.0 文本。"
                  "其余条目按上游工作区许可补充。Android 许可名称来自 POM 或父 POM。"
                  "对外发布前仍需复核署名、通知与源码提供要求。", "", *sources])
    return notice_files(lines, texts)
