"""Exercise signing with a disposable key. Never use the operator's signing key."""
import base64
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import sign


class Updates(unittest.TestCase):
    def test_reject_invalid_release(self):
        with tempfile.TemporaryDirectory() as d:
            for tag in ["v1.2.3", "tauri-android-v1.2.3", "tauri-android-v1.2.3-0",
                        "tauri-gateway-v1.2.3-1", "tauri-gateway-v1.2.3-rc.99",
                        "tauri-android-v1.2.3-2100000001", "tauri-android-v0.1.1-1002"]:
                with self.assertRaises(ValueError):
                    sign.manifest(tag, Path(d), "")

    def test_sign(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            out = root / "release"
            out.mkdir()
            key, public, pem = (root / n for n in ("test.key", "public.b64", "public.pem"))
            subprocess.run(["openssl", "genrsa", "-out", key, "2048"], check=True, stderr=subprocess.PIPE)
            key.chmod(0o600)
            public.write_bytes(base64.b64encode(subprocess.check_output(
                ["openssl", "rsa", "-in", key, "-RSAPublicKey_out", "-outform", "DER"])))
            subprocess.run(["openssl", "rsa", "-in", key, "-pubout", "-out", pem], check=True)
            for arch in ("arm64", "x86_64"):
                (out / f"TapMyAgent-Mac-0.2.0-rc.5-{arch}.pkg").write_bytes(arch.encode())
            mac = json.loads(sign.manifest("tauri-gateway-v0.2.0-rc.5", out, "QA"))
            self.assertEqual(mac["code"], 200005)
            self.assertNotEqual(mac["arm64"], mac["x86_64"])
            (out / "TapMyAgent-0.1.1-1002-arm64.apk").write_bytes(b"mobile")
            tag = "tauri-android-v0.1.1-1002"
            with self.assertRaisesRegex(ValueError, "不匹配"):
                sign.sign(tag, out, "QA", key)
            with patch.object(sign, "PUBLIC", public):
                sign.sign(tag, out, "QA", key)
                with self.assertRaises(FileExistsError):
                    sign.sign(tag, out, "QA", key)
            data = json.loads((out / "update.json").read_bytes())
            payload = base64.b64decode(data["payload"])
            self.assertEqual(json.loads(payload)["code"], 1002)
            sig = root / "signature"
            sig.write_bytes(base64.b64decode(data["signature"]))
            subprocess.run(["openssl", "dgst", "-sha256", "-verify", pem, "-signature", sig],
                           input=payload, check=True)


if __name__ == "__main__":
    unittest.main()
