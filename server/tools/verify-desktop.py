#!/usr/bin/env python3.13
"""Manual AGY 2.43.1 probe. No registration, listener, credential access or resend."""
import argparse
import json
import os
import re
import secrets
import sqlite3
import subprocess
import time
from contextlib import contextmanager, closing
from dataclasses import dataclass
from pathlib import Path

server = Path(__file__).resolve().parents[1]
defaults = json.loads((server / "config.json").read_text())
local = server / "config.local.json"
settings = defaults | (json.loads(local.read_text()) if local.exists() else {})
base = Path(settings["desktopHome"]).expanduser()
root = base / "antigravity"


def require(ok, reason):
    if not ok:
        raise SystemExit(reason)


@contextmanager
def db(path):
    wal = Path(str(path) + "-wal")
    live = wal.exists()
    stamp = path.stat().st_mtime_ns
    uri = path.as_uri() + ("?mode=ro" if live else "?mode=ro&immutable=1")
    with closing(sqlite3.connect(uri, uri=True)) as c:
        c.execute("BEGIN")
        yield c
        require(live or (not wal.exists() and path.stat().st_mtime_ns == stamp),
                "桌面快照变化，请只读核对")


def messages(c, cid):
    result = {}
    rows = c.execute("""SELECT user_body,agent_body,user_step_byte_offsets,agent_step_byte_offsets
        FROM conversations_fts WHERE conversation_id=? AND chunk_index>=0 ORDER BY chunk_index""", (cid,))
    for row in rows:
        for role, body, offsets in zip(("user", "agent"), row[:2], row[2:]):
            if not body or not offsets:
                continue
            data = body.encode()
            positions = json.loads(offsets)
            for i, (idx, start) in enumerate(positions):
                end = positions[i+1][1] if i+1 < len(positions) else len(data)
                require(0 <= start <= end <= len(data) and idx >= 0 and idx not in result, "历史索引异常")
                text = data[start:end].decode().strip()
                if text:
                    result[idx] = (role, text)
    return result


@dataclass(frozen=True)
class Target:
    cid: str
    project: str
    count: int
    history: dict

    def prefix(self):
        return max((idx, text) for idx, (role, text) in self.history.items() if role == "user")[1][:5]


def snapshot(c, cid):
    require(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9-]{0,95}", cid), "会话 ID 无效")
    row = c.execute("""SELECT project_id,step_count,not_fully_idle,status FROM conversation_summaries
        WHERE conversation_id=? AND source='' AND app_data_dir='antigravity' AND nesting_depth=0""", (cid,)).fetchone()
    require(row and row[1] > 0, "目标不是已有的顶层桌面会话")
    archived = c.execute("SELECT max(archived) FROM conversations_fts WHERE conversation_id=?", (cid,)).fetchone()[0]
    require(archived == 0, "会话已归档或缺少索引")
    return Target(cid, row[0], row[1], messages(c, cid)), row[2] == 0 and row[3] == "CASCADE_RUN_STATUS_IDLE"


def resolve(ids):
    projects = {p["id"] for f in (base/"config/projects").glob("*.json")
                if (p := json.loads(f.read_text())) and not p.get("sidecar")
                and p.get("projectResources", {}).get("resources")}
    targets = []
    with db(root/"conversation_summaries.db") as c:
        for cid in ids:
            t, idle = snapshot(c, cid)
            require(idle and t.project in projects, "需要空闲的普通项目会话")
            require(any(role == "user" for role, _ in t.history.values()) and
                    t.history.get(t.count-1, ("",))[0] == "agent", "缺少已完成的历史问答")
            with db(root/"conversations"/(cid+".db")) as steps:
                last = steps.execute("SELECT idx,step_type,status FROM steps ORDER BY idx DESC LIMIT 1").fetchone()
                require(last == (t.count-1, 15, 3), "会话步骤尚未同步")
            require(len(t.prefix()) == 5 and t.prefix().isprintable(), "历史前缀不适合校验")
            targets.append(t)
    require(len({t.project for t in targets}) == 2, "两个项目必须不同")
    return targets


def prompt(tag):
    return ("仅做续聊校验。禁止调用工具，不执行历史任务。只回复两行纯文本，第一行是 " + tag +
            "，第二行是本条之前最近一条用户消息正文的前五个字符，逐字照抄，保留开头的符号和大小写。不要加引号或解释。")


def verify(c, before, tag):
    now, idle = snapshot(c, before.cid)
    require(now.project == before.project, "会话的项目归属变化")
    seen = {r[0] for r in c.execute("""SELECT DISTINCT conversation_id FROM conversations_fts
        WHERE instr(user_body,?)>0 OR instr(agent_body,?)>0""", (tag, tag))}
    require(not seen or seen == {before.cid}, "标记出现在其他会话，停止")
    n = before.count
    if not idle or now.count <= n or not seen:
        return None
    with db(root/"conversations"/(before.cid+".db")) as steps:
        tail = steps.execute("SELECT idx,step_type,status FROM steps WHERE idx>=? ORDER BY idx", (n,)).fetchall()
    # 2.43.1 may insert SYSTEM_MESSAGE (101) between USER_INPUT and PLANNER_RESPONSE.
    require(all(kind in (14, 101, 15) for _, kind, _ in tail), "有工具或未知步骤，停止")
    if len(tail) < now.count-n or any(status != 3 for _, _, status in tail):
        return None
    last = now.count - 1
    if last == n or tail[-1][1] == 101 or last not in now.history:
        return None
    expected = [(n, 14, 3)] + [(idx, 101, 3) for idx in range(n+1, last)] + [(last, 15, 3)]
    require(tail == expected, "存在并发或意外步骤，停止")
    require(now.history == {**before.history, n: ("user", prompt(tag)), last: now.history[last]},
            "历史变化或有并发消息")
    role, answer = now.history[last]
    require(role == "agent" and tag in answer, "新增回复未带本轮标记")
    return [line.strip() for line in answer.splitlines() if line.strip()] == [tag, before.prefix()]


def send(target, tag):
    try:
        r = subprocess.run([root/"bin/agentapi", "send-message", "--as-user", target.cid, prompt(tag)],
                           capture_output=True, timeout=25)
        result = json.loads(r.stdout)
    except (subprocess.TimeoutExpired, ValueError, OSError):
        return False
    return r.returncode == 0 and isinstance(result, dict) and not result.get("error") and "response" in result


def read_back(targets):
    """Check the latest pair after the temporary sidecar has been removed."""
    tags = set()
    with db(root/"conversation_summaries.db") as c:
        for i, t in enumerate(targets, 1):
            n = max(idx for idx, (role, _) in t.history.items() if role == "user")
            matches = re.findall(r"P0-[a-f0-9]{12}", t.history[n][1])
            require(len(matches) == 1 and matches[0] not in tags, "最后一轮缺少独立校验标记")
            tag = matches[0]
            tags.add(tag)
            previous = Target(t.cid, t.project, n, {k: v for k, v in t.history.items() if k < n})
            require(any(role == "user" for role, _ in previous.history.values()), "缺少上一轮用户消息")
            require(previous.prefix() not in prompt(tag) and verify(c, previous, tag) is True,
                    "最后一轮未通过上下文校验")
            print(i, "最后一轮标记、历史前缀和步骤匹配，未发送消息")


def run(targets, directory):
    os.umask(0o077)
    try:
        (directory/"p0-started").touch(exist_ok=False)
    except FileExistsError:
        raise SystemExit("已执行，禁止自动重试")
    checks = []
    for i, t in enumerate(targets, 1):
        tag = "P0-" + secrets.token_hex(6)
        require(all(x.prefix() not in prompt(tag) for x in targets), "提示中含历史答案")
        require(resolve([x.cid for x in targets])[i-1] == t, "会话已变化，停止测试")
        accepted = send(t, tag)
        print(i, "接口已确认" if accepted else "接口未确认，仅查询原会话", flush=True)
        for _ in range(75):
            time.sleep(1)
            with db(root/"conversation_summaries.db") as c:
                context = verify(c, t, tag)
            if context is not None:
                print(i, "原项目和会话匹配，新增一问一答，无工具步骤，历史前缀匹配", context, flush=True)
                checks.append((t, tag))
                break
        else:
            raise SystemExit("未能确认原会话写入，请只读核对，不重发")
    with db(root/"conversation_summaries.db") as c:
        results = [verify(c, t, tag) for t, tag in checks]
    require(all(results), "未通过上下文或最终回读校验")
    print("两条原会话均通过最终回读")


def main():
    parser = argparse.ArgumentParser(description="检查指定的两条普通项目桌面会话。默认不发送。")
    parser.add_argument("ids", nargs=2)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--send-once", action="store_true", help="仅在获准的桌面 Sidecar 内使用")
    mode.add_argument("--read-back", action="store_true", help="只读复核最后一轮已完成的校验")
    args = parser.parse_args()
    version = subprocess.check_output(["/usr/bin/plutil", "-extract", "CFBundleShortVersionString",
        "raw", str(Path(settings["desktopPlist"]).expanduser())], timeout=3).strip()
    require(version == defaults["desktopVersion"].encode(), "桌面版本未验证")
    targets = resolve(args.ids)
    if args.read_back:
        return read_back(targets)
    require(len({t.prefix() for t in targets}) == 2, "历史前缀不能相同")
    if not args.send_once:
        print("两个普通项目会话均空闲，已核对历史和归属。没有发送消息。")
        return
    directory = os.environ.get("ANTIGRAVITY_EXECUTABLE_DATA_DIR")
    require(directory, "仅可由已授权的桌面 Sidecar 运行")
    run(targets, Path(directory))


if __name__ == "__main__":
    main()
