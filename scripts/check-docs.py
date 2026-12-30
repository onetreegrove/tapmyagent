"""Check local Markdown links and documented gateway commands without executing examples."""
from pathlib import Path
import re
import subprocess
import sys
from urllib.parse import unquote, urlsplit

ROOT = Path(__file__).resolve().parents[1]
LINK = re.compile(r'\]\(<([^>]+)>\)|\]\(([^\s)]*)(?:\s+"[^"]*")?\)|^\s*\[[^]]+\]:\s+(\S+)')
COMMAND = re.compile(r'(?<![\w.-])tapmyagent[ \t]+([-\w]+)')


def commands(source):
    # HELP is a pipe-separated usage string. A pipe inside an argument is not a command.
    usage = re.search(r'const HELP: &str = "tapmyagent ([^"]+)";', source)
    if not usage:
        raise ValueError("Cannot parse Rust CLI HELP")
    return {entry.split()[0] for entry in usage[1].split(" | ")}


def anchors(path):
    seen = set()
    for line in path.read_text().splitlines():
        if match := re.match(r"^#{1,6}\s+(.+)", line):
            slug = re.sub(r"[^\w -]", "", match[1].strip().lower()).replace(" ", "-")
            name, index = slug, 0
            while name in seen:
                index += 1
                name = f"{slug}-{index}"
            seen.add(name)
    return seen


def check(root, path, allowed):
    fence = None
    for number, line in enumerate(path.read_text().splitlines(), 1):
        location = f"{path.relative_to(root)}:{number}"
        if marker := re.match(r"^\s*(```+|~~~+)", line):
            fence = None if marker[1] == fence else marker[1]
            continue
        snippets = [line] if fence else re.findall(r"`([^`]+)`", line)
        for snippet in snippets:
            for cmd in COMMAND.findall(snippet):
                if cmd not in allowed:
                    yield f"{location} unknown CLI command: {cmd}"
        if fence:
            continue
        for match in LINK.finditer(re.sub(r"`[^`]*`", "", line)):
            url = next(part for part in match.groups() if part is not None)
            parts = urlsplit(url)
            if parts.scheme or parts.netloc:
                continue
            target = (path.parent / unquote(parts.path)).resolve() if parts.path else path
            if not target.is_relative_to(root) or not target.exists():
                yield f"{location} missing or outside repository: {url}"
            elif parts.fragment and target.suffix == ".md" and unquote(parts.fragment) not in anchors(target):
                yield f"{location} missing heading: {url}"


def main():
    allowed = commands((ROOT / "server-rs/src/cli.rs").read_text())
    names = subprocess.check_output(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard",
         "--", "*.md", ":(exclude)legacy/**"], cwd=ROOT
    ).decode().split("\0")
    files = [ROOT / name for name in names if name and (ROOT / name).is_file()]
    errors = [error for path in files for error in check(ROOT, path, allowed)]
    for error in errors:
        print(error, file=sys.stderr)
    print(f"{len(files)} documents, {len(allowed)} CLI commands, {len(errors)} errors")
    return bool(errors)


if __name__ == "__main__":
    sys.exit(main())
