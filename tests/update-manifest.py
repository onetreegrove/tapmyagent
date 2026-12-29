"""Exercise cloud signing with disposable keys and synthetic assets."""
import base64
import hashlib
import json
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
sign = runpy.run_module("sign-update")["sign"]

with tempfile.TemporaryDirectory() as work:
    root = Path(work)
    key, public = root / "private", root / "public"
    subprocess.run(["openssl", "genrsa", "-out", key, "2048"], check=True)
    subprocess.run(["openssl", "rsa", "-in", key, "-pubout", "-out", public], check=True)
    for name in ["Android-0.2.0-rc.3.apk", "Mac-0.2.0-rc.3-arm64.pkg", "Mac-0.2.0-rc.3-x86_64.pkg"]:
        (root / ("TapMyAgent-" + name)).write_bytes(name.encode())
    sign("v0.2.0-rc.3", root, "升级测试", key.read_text(), public)
    data = (root / "update.json").read_bytes()
    assert (root / "SHA256SUMS").read_text() == hashlib.sha256(data).hexdigest() + "  update.json\n"
    envelope = json.loads(data)
    payload = base64.b64decode(envelope["payload"])
    info = json.loads(payload)
    assert info["code"] == 200003 and info["notes"] == "升级测试"
    assert info["android"] == hashlib.sha256(b"Android-0.2.0-rc.3.apk").hexdigest()
    assert info["arm64"] != info["x86_64"]
    signature = root / "signature"
    signature.write_bytes(base64.b64decode(envelope["signature"]))
    for body in (payload, payload + b" "):
        result = subprocess.run(["openssl", "dgst", "-sha256", "-verify", public,
                                 "-signature", signature], input=body, capture_output=True)
        assert (result.returncode == 0) == (body == payload)
    print("Release metadata verification and tamper rejection passed")
