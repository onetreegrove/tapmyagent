"""One-time local key provisioning and ephemeral restoration on the release runner."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile

REPO = "onetreegrove/tapmyagent"
ROOT = Path(__file__).resolve().parents[1]
PIN = ROOT / "android/release-signer.sha256"
SECRET = "TMA_ANDROID_SIGNING"
BACKUP = Path.home() / ".local/share/tapmyagent/release-keys"
ALIAS = "tapmyagent"


def verify(store, password):
    der = subprocess.check_output(["keytool", "-exportcert", "-alias", ALIAS,
                                   "-keystore", store, "-storepass:env", "STORE_PASSWORD"],
                                  env=dict(os.environ, STORE_PASSWORD=password))
    return hashlib.sha256(der).hexdigest()


def provision():
    existing = subprocess.check_output(["gh", "api", f"repos/{REPO}/actions/secrets",
                                        "--paginate", "--jq", ".secrets[].name"], text=True)
    if SECRET in existing.splitlines():
        raise SystemExit("Existing repository key will not be replaced")
    store = BACKUP / "release.p12"
    password_file = BACKUP / "password"
    if not BACKUP.exists():
        if PIN.exists():
            raise SystemExit("Restore the original backup first. Refusing key rotation.")
        BACKUP.mkdir(parents=True, mode=0o700)
        password = secrets.token_hex(32)
        with password_file.open("x") as f:
            f.write(password)
        subprocess.run(["keytool", "-genkeypair", "-alias", ALIAS, "-keyalg", "RSA",
                        "-keysize", "4096", "-validity", "15000", "-dname", "CN=TapMyAgent",
                        "-keystore", store, "-storetype", "PKCS12", "-storepass:env", "STORE_PASSWORD"],
                       check=True, env=dict(os.environ, STORE_PASSWORD=password))
    password = password_file.read_text().strip()
    fingerprint = verify(store, password)
    if not PIN.exists():
        with PIN.open("x") as f:
            f.write(fingerprint + "\n")
    if PIN.read_text().strip() != fingerprint:
        raise SystemExit("Backup does not match the pinned signer")
    bundle = json.dumps(dict(password=password, store=base64.b64encode(store.read_bytes()).decode()))
    subprocess.run(["gh", "secret", "set", SECRET, "-R", REPO], input=bundle, text=True, check=True)
    print("Pinned Android signing certificate:", fingerprint)


def sign():
    bundle = json.loads(os.environ.pop(SECRET))
    with tempfile.TemporaryDirectory() as temp:
        store = Path(temp) / "release.p12"
        store.write_bytes(base64.b64decode(bundle["store"], validate=True))
        password = bundle["password"]
        fingerprint = PIN.read_text().strip()
        if verify(store, password) != fingerprint:
            raise SystemExit("Unexpected signing certificate")
        env = dict(os.environ, ANDROID_KEYSTORE_FILE=str(store), ANDROID_KEY_ALIAS=ALIAS,
                   ANDROID_KEYSTORE_PASSWORD=password, ANDROID_KEY_PASSWORD=password,
                   ANDROID_SIGNER_SHA256=fingerprint)
        subprocess.run(["bash", "scripts/package-android.sh", "signed"], cwd=ROOT, env=env, check=True)


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["provision", "sign"])
    args = parser.parse_args()
    provision() if args.command == "provision" else sign()
