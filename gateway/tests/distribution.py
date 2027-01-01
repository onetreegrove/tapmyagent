"""Exercise a packaged Mac CLI without installing a launch agent or touching user state."""
import hashlib
import json
import secrets
import sqlite3
import os
from pathlib import Path
import subprocess
import socket
import ssl
import sys
import time
import tempfile

binary = Path(sys.argv[1]).resolve()
repo = Path(__file__).resolve().parents[2]
payload = binary.read_bytes()
for marker in (str(Path.home()), str(repo), '10.130.0.141',
               '-----BEGIN PRIVATE KEY-----', '-----BEGIN CERTIFICATE-----'):
    if marker.encode() in payload:
        raise SystemExit("Distribution contains local paths, credentials or preview defaults")

with tempfile.TemporaryDirectory(prefix='tma-setup-') as tmp:
    home = Path(tmp).resolve()
    tls = home / 'tls'
    tls.mkdir(mode=0o700)
    conf = home / 'config.json'
    with socket.socket() as reserve:
        reserve.bind(('127.0.0.1', 0))
        port = reserve.getsockname()[1]
    conf.write_text(json.dumps(dict(host='127.0.0.1', port=port, tlsDirectory=str(tls), engines=[])))
    (tls / 'test.cnf').write_text(
        '[req]\ndistinguished_name=dn\nprompt=no\nx509_extensions=ext\n[dn]\nCN=localhost\n'
        '[ext]\nsubjectAltName=IP:127.0.0.1\nbasicConstraints=critical,CA:FALSE\nextendedKeyUsage=serverAuth\n')
    subprocess.run(['/usr/bin/openssl', 'req', '-config', 'test.cnf', '-x509', '-newkey', 'rsa:2048',
                    '-nodes', '-days', '1', '-keyout', 'tls.key', '-out', 'tls.pem'],
                   cwd=tls, check=True, stderr=subprocess.PIPE)
    key, cert = tls / 'tls.key', tls / 'tls.pem'
    key.chmod(0o600)
    cert.chmod(0o600)
    link = home / '.local/bin/tapmyagent'
    target = home / 'Library/Application Support/TapMyAgent/server'

    def setup(ok, *args):
        result = subprocess.run([binary, 'setup', *args], env=dict(os.environ, HOME=str(home)),
                                capture_output=True, timeout=15)
        if (result.returncode == 0) != ok or result.returncode < 0:
            raise SystemExit(f'Unexpected setup result: {result.returncode} {result.stderr[:200]}')

    setup(False)
    isolated = subprocess.run([binary, '--isolated', home, 'init'], env=dict(os.environ, HOME=str(home)),
                              capture_output=True, timeout=10)
    if isolated.returncode == 0 or (home / 'devices.sqlite').exists():
        raise SystemExit('Debug-only commands are enabled')
    # A second fresh HOME exercises automatic enrollment, independent of the supplied certificate.
    fresh = home / 'fresh'
    fresh.mkdir()
    generated = fresh / 'certs'
    config = fresh / 'config.json'
    config.write_text(json.dumps(dict(host='127.0.0.1', port=port, tlsDirectory=str(generated), engines=[])))
    subprocess.run([binary, 'setup', config], env=dict(os.environ, HOME=str(fresh)), check=True, timeout=30)
    pem = generated / 'tls.pem'
    if pem.read_bytes() != (fresh / 'Library/Application Support/TapMyAgent/server/mac-public.pem').read_bytes():
        raise SystemExit("Generated certificate was not pinned")
    if (generated / 'tls.key').stat().st_mode & 0o077:
        raise SystemExit("Generated private key is not private")
    subprocess.run(['/usr/bin/openssl', 'x509', '-in', pem, '-noout', '-fingerprint', '-sha256'], check=True)
    key.chmod(0o644)
    setup(False, conf)
    key.chmod(0o600)
    original = cert.read_bytes()
    cert.write_bytes(original + key.read_bytes())
    setup(False, conf)
    cert.write_bytes(original)
    if target.exists() or link.is_symlink():
        raise SystemExit('Rejected setup left a partial installation')
    setup(True, conf)
    setup(False, conf)
    if not link.is_symlink() or link.read_bytes() != payload or (target / 'mac-public.pem').read_bytes() != original:
        raise SystemExit('Installation integrity check failed')
    if (home / 'Library/LaunchAgents').exists():
        raise SystemExit('Unexpected login agent')
    subprocess.run([link, '--version'], check=True, env=dict(os.environ, HOME=str(home)))
    # Run only the temporary copy, with no engines and no launchd registration.
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.load_verify_locations(cafile=str(cert))

    def handshake(token=None):
        raw = socket.create_connection(('127.0.0.1', port), timeout=5)
        with context.wrap_socket(raw, server_hostname="127.0.0.1") as conn:
            auth = f"Authorization: Bearer {token}\r\n".encode() if token else b""
            conn.sendall(b"GET /gateway HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: Upgrade\r\n"
                         b"Upgrade: websocket\r\nSec-WebSocket-Version: 13\r\n" +
                         auth + b"Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
            return conn.makefile('rb').readline(256).split()[1]

    token = secrets.token_hex(32)
    db = target.parent / 'devices.sqlite'
    for attempt in range(2):
        server = subprocess.Popen([link, 'serve'], env=dict(os.environ, HOME=str(home)))
        try:
            for _ in range(100):
                if server.poll() is not None:
                    raise SystemExit("Packaged server exited early")
                try:
                    if handshake() != b'401':
                        raise SystemExit("Anonymous WebSocket was not rejected")
                    break
                except ConnectionRefusedError:
                    time.sleep(0.05)
            else:
                raise SystemExit("Packaged server did not listen")
            with sqlite3.connect(db) as conn:
                if attempt == 0:
                    conn.execute('INSERT INTO device(id,hash,role,created) VALUES(?,?,?,?)',
                                 (secrets.token_hex(8), hashlib.sha256(token.encode()).hexdigest(),
                                  'viewer', int(time.time() * 1000)))
                if conn.execute('PRAGMA integrity_check').fetchone() != ('ok',):
                    raise SystemExit("Invalid registry after restart")
            conn.close()
            if handshake(token) != b'101' or handshake(secrets.token_hex(32)) != b'401':
                raise SystemExit("Device authorization changed")
            if attempt == 0:
                server.kill()
                if server.wait(timeout=10) != -9:
                    raise SystemExit("Unexpected child exit")
        finally:
            if server.poll() is None:
                server.terminate()
                server.wait(timeout=10)
print('Distribution setup, TLS, abrupt child exit, restart and authorization checks OK')
