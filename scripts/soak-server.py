"""Sample the installed macOS gateway. Never collect request data or credentials."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import time

SERVICE = f"gui/{os.getuid()}/com.tapmyagent.server"
CLI = Path.home() / ".local/bin/tapmyagent"


def run(*args):
    return subprocess.run(args, capture_output=True, text=True, timeout=10, check=True).stdout


def sample():
    row = {"time": int(time.time()), "healthy": False}
    try:
        job = run("/bin/launchctl", "print", SERVICE)
        pid = re.search(r"^\s*pid = (\d+)", job, re.M)
        if not pid:
            return row
        pid = pid.group(1)
        cpu, rss = run("/bin/ps", "-p", pid, "-o", "%cpu=,rss=").split()
        row.update(pid=int(pid), cpu=float(cpu), rssKiB=int(rss))
        began = time.monotonic()
        status = run(CLI, "status")
        row["probeMs"] = round((time.monotonic() - began) * 1000)
        row.update(healthy="网关已运行" in status, bridge="续聊 已连接" in status)
        try:
            sockets = run("/usr/sbin/lsof", "-nP", "-a", "-p", pid,
                          "-iTCP", "-sTCP:ESTABLISHED", "-Ff")
            row["connections"] = sum(line.startswith("f") for line in sockets.splitlines())
        except subprocess.CalledProcessError as error:
            if error.returncode == 1 and not error.stderr:
                row["connections"] = 0
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        row["error"] = type(error).__name__
        if isinstance(error, subprocess.CalledProcessError):
            row["command"] = Path(error.cmd[0]).name
            row["exit"] = error.returncode
            row["timeout"] = "超时" in (error.stderr or "")
    return row


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--hours", type=int, choices=range(1, 73), default=24)
    parser.add_argument("--once", action="store_true")
    args = parser.parse_args()
    os.umask(0o077)
    end = time.time() + args.hours * 3600
    with args.output.open("x", encoding="utf8") as out:
        while True:
            row = sample()
            print(json.dumps(row), file=out, flush=True)
            if not row["healthy"] and not args.once:
                time.sleep(3)
                print(json.dumps(dict(sample(), retry=True)), file=out, flush=True)
            if args.once or time.time() >= end:
                break
            time.sleep(max(0, min(60, end - time.time())))


if __name__ == "__main__":
    main()
