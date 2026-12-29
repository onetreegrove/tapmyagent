"""Sign a compact update manifest after release assembly."""
import base64
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

from release import ROOT, version


def sign(tag, dist, notes, key, public):
    name, code = version(tag)
    data = dict(version=name, code=code, notes=notes[:3500])
    for platform in ("android", "arm64", "x86_64"):
        filename = (f"TapMyAgent-Android-{name}.apk" if platform == "android"
                    else f"TapMyAgent-Mac-{name}-{platform}.pkg")
        data[platform] = hashlib.sha256((dist / filename).read_bytes()).hexdigest()
    payload = json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode()
    with tempfile.TemporaryDirectory() as tmp:
        private = Path(tmp) / "key"
        private.write_text(key)
        sig = Path(tmp) / "sig"
        subprocess.run(["openssl", "dgst", "-sha256", "-sign", private, "-out", sig],
                       input=payload, check=True)
        subprocess.run(["openssl", "dgst", "-sha256", "-verify", public, "-signature", sig],
                       input=payload, check=True)
        encode = lambda b: base64.b64encode(b).decode()
        manifest = json.dumps(dict(payload=encode(payload), signature=encode(sig.read_bytes()))).encode()
    (dist / "update.json").write_bytes(manifest)
    with (dist / "SHA256SUMS").open("a") as sums:
        sums.write(hashlib.sha256(manifest).hexdigest() + "  update.json\n")


if __name__ == "__main__":
    sign(sys.argv[1], ROOT / "dist", (ROOT / "release-notes.md").read_text(),
         os.environ["TMA_UPDATE_KEY"], ROOT / "android/app/src/main/res/raw/update_public.pem")
