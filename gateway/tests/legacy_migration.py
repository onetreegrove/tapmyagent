"""Exercise the original Python/Bun installation against the Rust test CLI on macOS."""
import base64
import http.client
import json
import os
from pathlib import Path
import re
import ssl
import subprocess
import sys
import tempfile

GATEWAY = Path(__file__).resolve().parents[1]
BASELINE = "9f48ad55d0cc6035528bafaf0911362f7f23ad6c"
TEST = "cli::migration::tests::migration_round_trip"


def executable(command):
    build = subprocess.check_output(
        ["cargo", *command, "--locked", "--offline", "--message-format=json"],
        cwd=GATEWAY, text=True,
    )
    return next(Path(item["executable"]) for line in build.splitlines()
                if (item := json.loads(line)).get("executable")
                and item["target"]["name"] == "tapmyagent")


def verify_grants(debug, env, state, tls, grants):
    # Isolated desktop mode registers both routes. All engine paths are disposable.
    args = [debug, "--isolated", state, "serve", tls, tls, state, state / "absent.plist", "2.43.1", "desktop"]
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.load_verify_locations(state / "server/mac-public.pem")
    with subprocess.Popen(args, cwd=state, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
        try:
            port = int(proc.stdout.readline())

            def upgrade(route, token):
                connection = http.client.HTTPSConnection("127.0.0.1", port, timeout=4, context=context)
                try:
                    connection.request("GET", route, headers={
                        "Authorization": f"Bearer {token}", "Connection": "Upgrade", "Upgrade": "websocket",
                        "Sec-WebSocket-Version": "13",
                        "Sec-WebSocket-Key": base64.b64encode(os.urandom(16)).decode(),
                    })
                    return connection.getresponse().status
                finally:
                    connection.close()

            viewer, operator = grants
            assert upgrade("/gateway", viewer) == 101
            assert upgrade("/engines/codex", viewer) == 401
            assert upgrade("/engines/codex", operator) == 101
            assert upgrade("/gateway", "0" * 64) == 401
        finally:
            proc.communicate(timeout=10)
        assert proc.returncode == 0


def exercise(home, binary, debug):
    state = home / "Library/Application Support/TapMyAgent"
    app = state / "server"
    tls = home / "Library/CodexSharePilot"
    cli = app / "tapmyagent"
    link = home / ".local/bin/tapmyagent"
    env = dict(HOME=str(home), PATH=os.environ["PATH"], TMPDIR=str(home.parent), LANG="en_US.UTF-8")
    for folder in (app / "src", tls, link.parent):
        folder.mkdir(parents=True)
    (home / ".fixture-only").touch()

    def run(*args, action=None):
        child = env if action is None else dict(env, TMA_TEST_MIGRATION=action)
        return subprocess.check_output(args, cwd=app, env=child, text=True)

    def rust(action):
        exe = binary if action in ("check", "migrate") else cli
        output = run(exe, "--exact", TEST, "--nocapture", action=action)
        assert "1 passed" in output
        return output

    for name in ("config.json", "tapmyagent", "src/gateway.ts", "src/registry.ts", "src/continuation.ts"):
        (app / name).write_bytes(subprocess.check_output(
            ["git", "show", f"{BASELINE}:server/{name}"], cwd=GATEWAY))
    cli.write_text(f"#!{sys.executable} -I\n" + cli.read_text().split("\n", 1)[1])
    cli.chmod(0o700)
    link.symlink_to(cli)
    (app / "config.local.json").write_text('{"host":"127.0.0.1"}')
    run(sys.executable, "-I", "-c", """
import runpy, plistlib
legacy = runpy.run_path("tapmyagent")
legacy["manual"].write_bytes(plistlib.dumps(legacy["config"]()))
""")
    (tls / "cert.cnf").write_text("""[req]
distinguished_name=dn
prompt=no
x509_extensions=ext
[dn]
CN=localhost
[ext]
subjectAltName=IP:127.0.0.1
basicConstraints=critical,CA:FALSE
extendedKeyUsage=serverAuth
""")
    run("/usr/bin/openssl", "req", "-config", tls / "cert.cnf", "-x509", "-newkey", "rsa:2048",
        "-nodes", "-days", "1", "-keyout", tls / "tls.key", "-out", tls / "tls.pem")
    (app / "mac-public.pem").write_bytes((tls / "tls.pem").read_bytes())
    (app / "seed.ts").write_text("""
import {Registry} from "./src/registry";
import {Continuation} from "./src/continuation";
const r = new Registry("../devices.sqlite");
const viewer = r.claim(r.issue("viewer"));
const user = r.claim(r.issue("operator"));
const revision = "0".repeat(64);
const desktop = {head: () => ({revision, project: "demo", step: 1})};
const bridge = {online: () => true, submit: async () => "submitted"};
const service = new Continuation(r.db, desktop, bridge);
service.rpc(user, "message/submit", {clientId: crypto.randomUUID(), threadId: "first", text: "fixture", revision});
service.rpc(user, "message/receipt", {clientId: crypto.randomUUID(), threadId: "second"});
await Promise.resolve();
r.db.close();
console.log(JSON.stringify([viewer.token, user.token]));
""")
    grants = json.loads(run("bun", "--no-env-file", "seed.ts"))
    devices = run(link, "devices").splitlines()
    stats = json.loads(run(link, "agy-stats"))
    pending = run(link, "agy-pending").split(" 等待 ")[0]
    assert len(devices) == 2 and "submitted" in pending
    assert [row["status"] for row in stats] == ["cancelled", "submitted"]

    def snapshot():
        return {p: (p.stat().st_ino, p.read_bytes()) for p in (
            state / "devices.sqlite", app / "config.json", app / "config.local.json",
            app / "mac-public.pem", tls / "tls.key", tls / "tls.pem")}

    plist = state / "com.tapmyagent.server.plist"
    original = (cli.read_bytes(), plist.read_bytes())
    data = snapshot()
    assert "设备 2 台，AGY 待核对回执 1 条" in rust("check")
    assert data == snapshot() and original == (cli.read_bytes(), plist.read_bytes())
    rust("migrate")
    assert data == snapshot()
    verify_grants(debug, env, state, tls, grants)
    migrated = rust("devices")
    assert all(row in migrated for row in devices)
    assert pending in rust("agy-pending")
    assert json.loads(re.search(r'^\[\{.*\}\]$', rust("agy-stats"), re.M)[0]) == stats
    rust("rust-backout")
    assert data == snapshot() and original == (cli.read_bytes(), plist.read_bytes())
    assert run(link, "devices").splitlines() == devices
    assert json.loads(run(link, "agy-stats")) == stats and pending in run(link, "agy-pending")
    print("Python/Bun → Rust → Python/Bun passed (2 devices over WSS, 2 receipts, TLS, launch plist)")


if __name__ == "__main__":
    if sys.platform != "darwin" or sys.version_info < (3, 13) or os.getuid() == 0 or not __debug__:
        sys.exit("Run on macOS as a regular user with Python 3.13+ and assertions enabled")
    os.umask(0o077)
    binary = executable(["test", "--no-run"])
    debug = executable(["build"])
    with tempfile.TemporaryDirectory() as directory:
        exercise(Path(directory).resolve(), binary, debug)
