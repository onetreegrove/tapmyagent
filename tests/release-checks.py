"""Use synthetic APK entries only. No keys or developer config required."""
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile

root = Path(__file__).resolve().parents[1]
with tempfile.TemporaryDirectory() as tmp:
    work = Path(tmp)
    script = work / 'scripts/check-release-apk.py'
    script.parent.mkdir()
    shutil.copyfile(root / 'scripts/check-release-apk.py', script)
    (work / 'server').mkdir()
    (work / 'server/config.json').write_text('{"host":"qa.invalid"}')
    apk = work / 'android/app/build/outputs/apk/release/example.apk'
    apk.parent.mkdir(parents=True)
    for name, data, reason in [
        ('classes.dex', b'-----BEGIN PRIVATE KEY-----', None),
        ('classes.dex', b'-----BEGIN PRIVATE KEY-----\n' + b'X' * 40, 'Unexpected private key'),
        ('classes.dex', b'Lcom/tapmyagent/android/DeviceChecks;', 'Unexpected private key'),
        ('classes.dex', b'wss://qa.invalid:8393', 'Local gateway'),
        ('resources.arsc', 'wss://qa.invalid:8393'.encode('utf-16-le'), 'Local gateway'),
        ('res/raw/qa_gateway.pem', b'certificate', 'Unexpected local'),
        ('assets/store.jks', b'test', 'Unexpected local'),
    ]:
        with zipfile.ZipFile(apk, 'w') as archive:
            archive.writestr('AndroidManifest.xml', b'')
            if name != 'classes.dex':
                archive.writestr('classes.dex', b'')
            archive.writestr(name, data)
        result = subprocess.run([sys.executable, script], text=True, capture_output=True)
        if reason is None:
            result.check_returncode()
        elif not result.returncode or reason not in result.stderr:
            raise SystemExit('Unexpected scan result for ' + name)
print('Seven APK scanner checks OK')

with tempfile.TemporaryDirectory() as tmp:
    work = Path(tmp)
    script = work / "scripts/check-android-rc.py"
    script.parent.mkdir()
    shutil.copyfile(root / "scripts/check-android-rc.py", script)
    build = work / "android/app/build"
    lint = build / "reports/lint-results-release.xml"
    suite = build / "test-results/testDebugUnitTest/TEST-fixture.xml"
    lint.parent.mkdir(parents=True)
    suite.parent.mkdir(parents=True)
    for tests, skipped, severity, issue, allowed in [
        (1, 0, "Warning", "GradleDependency", True),
        (1, 0, "Error", "GradleDependency", False),
        (1, 0, "Warning", "CleartextTraffic", False),
        (0, 0, "Warning", "GradleDependency", False),
        (1, 1, "Warning", "GradleDependency", False),
    ]:
        lint.write_text(f'<issues><issue severity="{severity}" id="{issue}"/></issues>')
        suite.write_text(f'<testsuite tests="{tests}" skipped="{skipped}" failures="0" errors="0"/>')
        result = subprocess.run([sys.executable, script], capture_output=True)
        if (result.returncode == 0) != allowed:
            raise SystemExit(f"Unexpected gate result for {tests}, {skipped}, {severity}, {issue}")
print("Five Android RC gate checks OK")
