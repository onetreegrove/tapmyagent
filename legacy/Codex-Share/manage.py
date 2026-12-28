"""Per-user Mac trial. No writes to the app bundle, the original 8390 job or shell profiles."""
import base64
import hashlib
import os
from pathlib import Path
import plistlib
import secrets
import socket
import ssl
import subprocess as sp
import sys
import tempfile
import time
import importlib.util

HERE = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("share_gateway", HERE / "gateway.py")
gw = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(gw)
HOME = Path.home()
ROOT = HOME / "Library/CodexSharePilot"
AGENTS = HOME / "Library/LaunchAgents"
APP = Path("/Applications/ChatGPT.app")
CORE = APP / "Contents/Resources/codex-cli/CodexCLI.app/Contents/MacOS/codex"
PYTHON = "/opt/homebrew/bin/python3.13"
SOCK = ROOT / "server.sock"
DOMAIN = "gui/" + str(os.getuid())
LABELS = ("com.local.codex-share-pilot.core", "com.local.codex-share-pilot.gateway")
URL = f"wss://{gw.HOST}:{gw.PORT}"
os.umask(0o077)


def require(ok, msg):
    if not ok:
        raise RuntimeError(msg)


def write_private(dest, data):
    with tempfile.NamedTemporaryFile(dir=dest.parent, delete=False) as fh:
        fh.write(data)
    os.replace(fh.name, dest)


def label_path(label):
    return AGENTS / (label + ".plist")


def ctl(*args):
    return sp.run(["/bin/launchctl", *args], capture_output=True, text=True)


def active(label):
    return ctl("print", DOMAIN + "/" + label).returncode == 0


def config(index):
    env = dict(HOME=str(HOME), VOLTA_HOME=str(HOME / ".volta"), LANG="en_US.UTF-8",
               PATH=str(HOME / ".volta/bin") + ":/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin")
    if index == 0:
        cmd = [str(CORE), "app-server", "--listen", "unix://" + str(SOCK)]
        env.update(CODEX_HOME=str(HOME / ".codex"))
    else:
        cmd = [PYTHON, "-I", str(ROOT / "gateway.py")]
    return dict(Label=LABELS[index], ProgramArguments=cmd, WorkingDirectory=str(ROOT),
                EnvironmentVariables=env, KeepAlive=True, RunAtLoad=True, Umask=0o077,
                ThrottleInterval=12, StandardOutPath="/dev/null", StandardErrorPath="/dev/null")


def prepare():
    require(CORE.is_file() and os.access(CORE, os.X_OK), "未找到 ChatGPT 内置 Codex")
    require(len(os.fsencode(SOCK)) < 104 and " " not in str(SOCK), "Mac 用户目录不适合此套接字路径")
    ROOT.mkdir(mode=0o700, parents=True, exist_ok=True)
    require(not ROOT.is_symlink() and ROOT.stat().st_uid == os.getuid()
            and not ROOT.stat().st_mode & 0o077, "试验目录权限不安全")
    origin = HERE.parent.parent / "work/pilot/private"
    key = ROOT / "tls.key"
    if not key.exists():
        write_private(key, gw.private_file(origin / "tls.key").read_bytes())
    gw.private_file(key)
    public = (HERE / "mac-public.pem").read_bytes()
    if (ROOT / "tls.pem").exists():
        require((ROOT / "tls.pem").read_bytes() == public, "已有试验版使用另一张证书，未覆盖")
    else:
        write_private(ROOT / "tls.pem", public)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(ROOT / "tls.pem", key)
    token = ROOT / "access-token"
    if not token.exists():
        write_private(token, (secrets.token_hex(32) + "\n").encode())
    gw.Gateway(ROOT)
    write_private(ROOT / "gateway.py", (HERE / "gateway.py").read_bytes())


def exchange(host, port, cert, token):
    ctx = ssl.create_default_context(cafile=str(cert))
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.verify_flags |= ssl.VERIFY_X509_PARTIAL_CHAIN
    with socket.create_connection((host, port), timeout=3) as raw:
        with ctx.wrap_socket(raw, server_hostname=host) as channel:
            nonce = base64.b64encode(os.urandom(16))
            request = (f"GET / HTTP/1.1\r\nHost: {host}:{port}\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n"
                       "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: ").encode() + nonce + b"\r\n"
            if token:
                request += b"Authorization: Bearer " + token + b"\r\n"
            channel.sendall(request + b"\r\n")
            data = b""
            while b"\r\n\r\n" not in data:
                block = channel.recv(4096)
                require(block and len(data) < 16384, "握手响应无效")
                data += block
            if token:
                require(data.startswith(b"HTTP/1.1 101 "), "共享后台未接受连接")
                accept = base64.b64encode(hashlib.sha1(nonce+b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").digest())
                require(accept in data, "WebSocket 应答无效")
            else:
                require(data.startswith(b"HTTP/1.1 401 "), "入口未正确拒绝匿名连接")


def check():
    require(all(active(label) for label in LABELS), "共享服务未启动，请先运行「启用共享服务」")
    gw.check_socket(SOCK)
    exchange(gw.HOST, gw.PORT, HERE / "mac-public.pem", None)
    exchange(gw.HOST, gw.PORT, HERE / "mac-public.pem", gw.private_file(ROOT / "access-token").read_bytes().strip())
    print("通过 · 后台、证书、匿名拒绝、令牌及 WebSocket 握手")
    print("手机地址", URL, " · 选择「直连」")


def install():
    if all(active(label) for label in LABELS):
        check()
        return
    require(not any(active(label) for label in LABELS), "试验版处于部分启动状态，请先检查或停用")
    with socket.socket() as test:
        test.bind((gw.HOST, gw.PORT))
    prepare()
    AGENTS.mkdir(exist_ok=True)
    paths = [label_path(label) for label in LABELS]
    for i, dest in enumerate(paths):
        require(not dest.is_symlink() and (not dest.exists() or plistlib.loads(dest.read_bytes()) == config(i)),
                "检测到同名配置，已停止以免覆盖")
    added, jobs = [], []
    try:
        for i, dest in enumerate(paths):
            if not dest.exists():
                write_private(dest, plistlib.dumps(config(i)))
                added.append(dest)
            result = ctl("bootstrap", DOMAIN, str(dest))
            require(result.returncode == 0, "登录服务启动失败 " + result.stderr[:160])
            jobs.append(LABELS[i])
        for _ in range(45):
            try:
                check()
                print("已配置当前用户登录自启，旧服务仍保留。")
                return
            except (RuntimeError, OSError):
                time.sleep(.4)
        check()
    except BaseException:
        for label in reversed(jobs):
            ctl("bootout", DOMAIN + "/" + label)
        for dest in added:
            dest.unlink(missing_ok=True)
        raise


def stop():
    for i in (1, 0):
        label = LABELS[i]
        dest = label_path(label)
        if dest.exists():
            require(not dest.is_symlink() and plistlib.loads(dest.read_bytes()) == config(i),
                    "配置已变化，未删除 " + str(dest))
        if active(label):
            require(dest.exists(), "登录项与安装状态不一致")
            require(ctl("bootout", DOMAIN + "/" + label).returncode == 0, "未能停止 " + label)
        if dest.exists():
            dest.unlink()
    for _ in range(50):
        if not any(active(label) for label in LABELS):
            break
        time.sleep(0.2)
    else:
        raise RuntimeError("停用已请求，服务仍在结束中。请稍后使用检查工具。")
    print("已停用共享入口和登录自启，保留私钥与令牌。请按原方式打开 ChatGPT。")


def desktop_running():
    listing = sp.check_output(["/bin/ps", "-axo", "comm="], text=True, errors="replace")
    return str(APP / "Contents/MacOS/ChatGPT") in {line.strip() for line in listing.splitlines()}


def desktop():
    require(not desktop_running(), "桌面应用仍在运行。等任务结束，用 ⌘Q 完全退出 ChatGPT，再双击本工具。")
    check()
    env = "CODEX_APP_SERVER_WS_URL=ws+unix://localhost" + str(SOCK) + ":/rpc"
    sp.run(["/usr/bin/open", "-n", "--env", env, str(APP)], check=True)
    print("已请求以共享模式打开桌面端。请在手机和 Mac 上打开同一条新会话验证。")


def show():
    check()
    # The token is read inside the local dialog. It is never a command-line argument or terminal output.
    script = '''set tokenPath to POSIX path of (path to library folder from user domain) & "CodexSharePilot/access-token"
set t to paragraph 1 of (read POSIX file tokenPath as «class utf8»)
set a to display dialog "共享服务使用独立令牌。只填入 Codex 测试的 8391 服务器，请勿发给他人。" buttons {"取消", "复制令牌"} default button "复制令牌" cancel button "取消" with title "Codex 共享服务"
if button returned of a is "复制令牌" then set the clipboard to t
return ""'''
    sp.run(["/usr/bin/osascript", "-e", script], stdout=sp.DEVNULL, check=True)


if __name__ == "__main__":
    try:
        {"prepare": prepare, "install": install, "status": check, "desktop": desktop, "token": show, "stop": stop}[sys.argv[1]]()
    except (OSError, RuntimeError, ValueError, sp.CalledProcessError) as err:
        print("未完成。", str(err)[:250], file=sys.stderr)
        sys.exit(1)
