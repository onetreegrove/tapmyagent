"""Fail CI if a development gateway or local key material reaches the release APK."""
import json
from pathlib import Path
import zipfile

root = Path(__file__).resolve().parents[1]
out = root / "android/app/build/outputs/apk/release"
apks = list(out.glob("*.apk"))
if len(apks) != 1:
    raise SystemExit("Expected exactly one release APK")
hosts = set()
for name in ("config.json", "config.local.json"):
    config = root / "server" / name
    if config.is_file():
        host = json.loads(config.read_text()).get("host")
        if host:
            hosts.add(f"wss://{host}:".encode())
with zipfile.ZipFile(apks[0]) as apk:
    if not {"AndroidManifest.xml", "classes.dex"}.issubset(apk.namelist()):
        raise SystemExit("Invalid release APK")
    for name in apk.namelist():
        if name.lower().endswith((".key", ".keystore", ".jks", ".p12", "codex_share.pem", "config.local.json")):
            raise SystemExit("Unexpected local configuration or key file in APK")
        data = apk.read(name)
        if any(host in data or host.decode().encode("utf-16-le") in data for host in hosts):
            raise SystemExit("Local gateway endpoint in release APK")
print("Release APK configuration check OK")
