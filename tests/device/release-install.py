"""Install two internal builds or two APKs signed by the specified certificate on an empty emulator. No existing package allowed."""
import hashlib
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET

if len(sys.argv) not in (4, 5) or (len(sys.argv) == 5 and not re.fullmatch("[0-9a-f]{64}", sys.argv[4])):
    raise SystemExit("Expected SERIAL OLD NEW [certificate SHA256]")
serial, previous, candidate = sys.argv[1:4]
signer = sys.argv[4] if len(sys.argv) == 5 else None
pkg = 'com.tapmyagent.android'
tools = Path(os.environ['ANDROID_HOME']) / 'build-tools' / os.getenv('ANDROID_BUILD_TOOLS', '36.0.0')
os.umask(0o077)


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def run(*cmd, env=None):
    return subprocess.run(cmd, env=env, capture_output=True, text=True, check=True, timeout=100).stdout.strip()


def adb(*args):
    return run('adb', '-s', serial, *args)


def empty():
    users = re.findall(r'UserInfo\{(\d+):', adb('shell', 'pm', 'list', 'users'))
    require('0' in users, 'Unable to check users')
    for user in users:
        names = adb('shell', 'pm', 'list', 'packages', '-u', '--user', user, pkg)
        require(all(n.startswith('package:') for n in names.splitlines()) and
                'package:' + pkg not in names.splitlines(), 'Existing installation or unknown state')


def launch(code):
    status = adb('shell', 'am', 'start', '-W', '--user', '0', '-n', pkg + '/.MainActivity')
    require('Status: ok' in status, 'Launch failed')
    time.sleep(2)
    pid = adb('shell', 'pidof', pkg)
    info = adb('shell', 'dumpsys', 'package', pkg)
    require(f'versionCode={code} ' in info, 'Wrong installed version')
    labels = []
    for _ in range(4):
        ui = adb('exec-out', 'uiautomator', 'dump', '/dev/tty')
        if '</hierarchy>' not in ui:
            continue
        tree = ET.fromstring(ui.split('</hierarchy>')[0] + '</hierarchy>')
        labels = [node.get('text') for node in tree.iter('node')
                  if node.get('package') == pkg and node.get('text')]
        if '稍后' in labels and any(label.startswith('发现新版本') for label in labels):
            later = next(node for node in tree.iter('node')
                         if node.get('package') == pkg and node.get('text') == '稍后')
            left, top, right, bottom = map(int, re.findall(r'\d+', later.get('bounds')))
            adb('shell', 'input', 'tap', str((left + right) // 2), str((top + bottom) // 2))
            continue
        if '添加服务器' in labels:
            break
        time.sleep(1)
    else:
        raise SystemExit(f'Missing onboarding screen for {code}, visible labels={len(labels)}')
    require(pid and pid == adb('shell', 'pidof', pkg), 'Process exited')
    print('Onboarding OK', code, 'pid', pid, re.search(r'TotalTime: \d+', status)[0], flush=True)
    return pid, re.search(r'firstInstallTime=(.+)', info)[1], re.search(r'userId=(\d+)', info)[1]


def remove():
    require('Success' in adb('uninstall', pkg), 'Temporary installation cleanup failed')


require(re.fullmatch(r'127\.0\.0\.1:\d+|emulator-\d+', serial), 'Specify a local test emulator')
require(adb('shell', 'am', 'get-current-user') == '0', 'Expected emulator owner')
empty()
with tempfile.TemporaryDirectory(prefix='tma-apk-') as temp:
    if not signer:
        key = Path(temp) / 'qa.p12'
        env = dict(os.environ, QA_PASS=secrets.token_hex(24))
        run('keytool', '-genkeypair', '-alias', 'qa', '-keyalg', 'RSA', '-keysize', '2048',
            '-validity', '1', '-dname', 'CN=TapMyAgent-Install-QA', '-keystore', key,
            '-storepass:env', 'QA_PASS', env=env)
    builds = []
    for name in (previous, candidate):
        src = Path(name)
        if not signer:
            require(src.name.endswith('-internal.apk') and hashlib.sha256(src.read_bytes()).hexdigest() ==
                Path(name + '.sha256').read_text().split()[0], 'Invalid internal APK')
        meta = run(tools / 'aapt', 'dump', 'badging', src)
        match = re.match(r"package: name='([^']+)' versionCode='(\d+)'", meta)
        require(match and match[1] == pkg, 'Wrong package')
        if signer:
            apk = src
            details = run(tools / 'apksigner', 'verify', '--print-certs', apk)
            require(re.findall(r'Signer #\d+ certificate SHA-256 digest: (\w+)', details) == [signer],
                    'Unexpected signing certificate')
        else:
            apk = Path(temp) / src.name
            run(tools / 'apksigner', 'sign', '--ks', key, '--ks-pass', 'env:QA_PASS',
                '--out', apk, src, env=env)
            run(tools / 'apksigner', 'verify', apk)
        builds.append((apk, int(match[2])))
    (old, before), (new, after) = builds
    require(before < after, 'Not an upgrade')
    empty()
    installed = False
    try:
        require('Success' in adb('install', '--user', '0', old), 'Initial install failed')
        installed = True
        _, first, uid = launch(before)
        require('Success' in adb('install', '-r', '--user', '0', new), 'Upgrade failed')
        pid, stamp, owner = launch(after)
        require((stamp, owner) == (first, uid), 'Upgrade lost installation identity')
        adb('shell', 'am', 'force-stop', '--user', '0', pkg)
        require(launch(after)[0] != pid, 'Process did not restart')
        remove()
        installed = False
        empty()
        require('Success' in adb('install', '--user', '0', new), 'Reinstall failed')
        installed = True
        require(launch(after)[1] != first, 'Stale installation')
    finally:
        if installed:
            remove()
    empty()
    print('Fresh install, upgrade, restart, uninstall, reinstall and cleanup OK')
