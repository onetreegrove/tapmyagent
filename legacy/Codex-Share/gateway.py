"""TLS-only WebSocket gateway. One authenticated Android connection per Unix socket."""
import asyncio
import base64
import binascii
import errno
import hmac
import os
from pathlib import Path
import re
import ssl
import stat
import sys

HOST = "10.130.0.141"
PORT = 8391
MAX_PEERS = 16


def private_file(path):
    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise PermissionError("Private file must be owner-only: " + path.name)
    return path


def check_socket(path):
    # macOS Codex publishes an owner-only symlink to a short path under /private/tmp.
    if path.lstat().st_uid != os.getuid():
        raise PermissionError("Unexpected owner of socket path")
    target = path.resolve(strict=True)
    parent = target.parent.stat()
    info = target.lstat()
    if (not stat.S_ISSOCK(info.st_mode) or info.st_uid != os.getuid()
            or parent.st_uid != os.getuid() or (info.st_mode | parent.st_mode) & 0o077):
        raise PermissionError("Expected a private local socket")
    return target


def validate(request, token):
    lines = request[:-4].split(b"\r\n")
    if not lines or lines[0] != b"GET / HTTP/1.1":
        return None
    headers = {}
    for line in lines[1:]:
        name, sep, value = line.partition(b":")
        name = name.lower()
        if not sep or not re.fullmatch(rb"[a-z0-9-]+", name) or name in headers:
            return None
        headers[name] = value.strip()
    if not hmac.compare_digest(headers.get(b"authorization", b""), b"Bearer " + token):
        return None
    if any(k in headers for k in (b"origin", b"transfer-encoding", b"content-length")):
        return None
    if headers.get(b"upgrade", b"").lower() != b"websocket" or headers.get(b"sec-websocket-version") != b"13":
        return None
    if b"upgrade" not in [v.strip() for v in headers.get(b"connection", b"").lower().split(b",")]:
        return None
    key = headers.get(b"sec-websocket-key", b"")
    try:
        if len(base64.b64decode(key, validate=True)) != 16:
            return None
    except (ValueError, binascii.Error):
        return None
    # Never forward credentials, extensions or arbitrary request headers.
    return (b"GET /rpc HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            b"Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + key + b"\r\n\r\n")


async def pump(reader, writer):
    while chunk := await reader.read(65536):
        writer.write(chunk)
        await writer.drain()


class Gateway:
    def __init__(self, root):
        self.sock = root / "server.sock"
        self.token = private_file(root / "access-token").read_bytes().strip()
        if not re.fullmatch(rb"[a-f0-9]{64}", self.token):
            raise ValueError("Missing or invalid gateway token")
        self.peers = 0

    async def handle(self, reader, writer):
        upstream = None
        tasks = []
        self.peers += 1
        try:
            if self.peers > MAX_PEERS:
                return
            data = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=6)
            request = validate(data, self.token)
            if not request:
                writer.write(b"HTTP/1.1 401 Unauthorized\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
                await writer.drain()
                return
            try:
                target = check_socket(self.sock)
                source, upstream = await asyncio.wait_for(asyncio.open_unix_connection(str(target)), timeout=4)
            except (OSError, asyncio.TimeoutError) as error:
                if "--local-test" in sys.argv:
                    print("Socket error:", error, file=sys.stderr)
                writer.write(b"HTTP/1.1 503 Unavailable\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
                await writer.drain()
                return
            upstream.write(request)
            await upstream.drain()
            tasks = [asyncio.create_task(pump(reader, upstream)), asyncio.create_task(pump(source, writer))]
            await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
        except (asyncio.TimeoutError, asyncio.LimitOverrunError, asyncio.IncompleteReadError, OSError):
            pass
        finally:
            self.peers -= 1
            for task in tasks:
                task.cancel()
            if tasks:
                await asyncio.gather(*tasks, return_exceptions=True)
            if upstream is not None:
                upstream.close()
            writer.close()


async def serve(root, test=False):
    meta = root.stat()
    if meta.st_uid != os.getuid() or meta.st_mode & 0o077:
        raise PermissionError("Expected a private folder")
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(root / "tls.pem", private_file(root / "tls.key"))
    gateway = Gateway(root)
    while True:
        try:
            server = await asyncio.start_server(
                gateway.handle, "127.0.0.1" if test else HOST, 0 if test else PORT,
                ssl=ctx, limit=8192, ssl_handshake_timeout=7, backlog=16,
            )
            break
        except OSError as error:
            if error.errno != errno.EADDRNOTAVAIL or test:
                raise
            await asyncio.sleep(10)
    if test:
        print(server.sockets[0].getsockname()[1], flush=True)
    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    os.umask(0o077)
    if len(sys.argv) == 3 and sys.argv[1] == "--local-test":
        asyncio.run(serve(Path(sys.argv[2]), test=True))
    elif len(sys.argv) == 1:
        asyncio.run(serve(Path(__file__).resolve().parent))
    else:
        raise SystemExit("Invalid invocation")
