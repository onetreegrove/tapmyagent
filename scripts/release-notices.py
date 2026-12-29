"""Build offline dependency evidence from resolved release artifacts and local metadata."""
from pathlib import Path
from io import BytesIO
from zipfile import ZipFile, ZIP_DEFLATED
import argparse
import hashlib
import json
import os
import re
import subprocess
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[1]
cache = Path(os.getenv("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
apache = (root / "android/LICENSE").read_bytes()


def maven_license(coord, depth=0):
    if depth > 8:
        raise ValueError(coord)
    directory = cache.joinpath(*coord.split(":"))
    pom, = directory.glob("*/*.pom")
    tree = ET.parse(pom)
    names = sorted({el.text.strip() for el in tree.findall("./{*}licenses/{*}license/{*}name")})
    if names:
        return names
    parent = tree.find("./{*}parent")
    if parent is None:
        raise ValueError(f"No license for {coord}")
    return maven_license(":".join(parent.findtext("{*}" + key) for key in
                                  ("groupId", "artifactId", "version")), depth + 1)


def notices(archive, nested=False):
    with ZipFile(archive) as z:
        for name in z.namelist():
            if name == "classes.jar" and not nested:
                yield from notices(BytesIO(z.read(name)), True)
            elif re.fullmatch(r"(licen[sc]e|notice|copying)([.-].*)?", Path(name).name, re.I):
                yield z.read(name)


def android():
    for coord in (root / "android/app/build/release-runtime.txt").read_text().splitlines():
        names = maven_license(coord)
        files = []
        if any("Apache" in name for name in names):
            files.append(apache)
        if coord == "org.java-websocket:Java-WebSocket:1.6.0":
            files.append((root / "docs/licenses/Java-WebSocket-1.6.0.txt").read_bytes())
        for path in cache.joinpath(*coord.split(":")).glob("*/*"):
            if path.suffix in (".aar", ".jar") and not path.name.endswith(("-sources.jar", "-javadoc.jar")):
                files.extend(notices(path))
        yield coord, names, files


def mac():
    host = re.search(r"^host: (.+)$", subprocess.check_output(["rustc", "-vV"], text=True), re.M)[1]
    graph = json.loads(subprocess.check_output([
        "cargo", "metadata", "--format-version", "1", "--locked", "--offline", "--features",
        "distribution", "--filter-platform", host], cwd=root / "server-rs"))
    for package in graph["packages"]:
        if package["id"] == graph["resolve"]["root"]:
            continue
        directory = Path(package["manifest_path"]).parent
        files = [path.read_bytes() for path in directory.rglob("*") if path.is_file()
                 and re.fullmatch(r"(licen[sc]e|notice|copying)([.-].*)?", path.name, re.I)]
        yield package["name"] + ":" + package["version"], [package["license"]], files


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("platform", choices=["Android", "Mac"])
    platform = parser.parse_args().platform
    inventory = {}
    texts = {}
    for coord, names, files in (android if platform == "Android" else mac)():
        hashes = set()
        for data in files:
            if data.strip():
                key = hashlib.sha256(data).hexdigest()
                hashes.add(key)
                texts[key] = data
        if not hashes or not all(names):
            raise ValueError(f"Missing license evidence for {coord}")
        inventory[coord] = dict(licenses=names, texts=sorted(hashes))
    if not inventory:
        raise ValueError("Empty dependency inventory")
    output = root / "artifacts/distribution/internal"
    output.mkdir(parents=True, exist_ok=True)
    path = output / f"TapMyAgent-{platform}-notices.zip"
    with ZipFile(path, "w", ZIP_DEFLATED) as z:
        z.writestr("dependencies.json", json.dumps(inventory, indent=2, sort_keys=True))
        for key, data in sorted(texts.items()):
            z.writestr(f"texts/{key}.txt", data)
        if platform == "Android":
            z.writestr("codex-android-LICENSE.txt", apache)
    path.with_suffix(".zip.sha256").write_text(f"{hashlib.sha256(path.read_bytes()).hexdigest()}  {path.name}\n")
    print(platform, len(inventory), "dependencies,", len(texts), "unique notices")


if __name__ == "__main__":
    main()
