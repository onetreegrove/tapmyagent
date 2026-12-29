// Run from the repository root. Only the dedicated QA package may be installed or stopped.
import { fixture } from '../benchmark/fixture.mjs';
import { execFile, spawn } from 'node:child_process';
import { promisify } from 'node:util';
import { DatabaseSync } from 'node:sqlite';
import { createHash, randomBytes, randomInt } from 'node:crypto';
import { once } from 'node:events';
import { createServer, connect } from 'node:net';
import { mkdtempSync, mkdirSync, cpSync, writeFileSync, rmSync, realpathSync, chmodSync } from 'node:fs';
import { setTimeout as sleep } from 'node:timers/promises';
import assert from 'node:assert/strict';

process.umask(0o077);
const serials = process.argv.slice(2);
assert(serials.length && new Set(serials).size === serials.length, 'Specify distinct adb serials');
const pkg = 'com.tapmyagent.android.deviceqa';
const current = 'android/app/build/outputs/apk/deviceQa/app-deviceQa.apk';
const previous = process.env.TMA_PREVIOUS_QA;
if (previous) {
  const tool = process.env.ANDROID_HOME + '/build-tools/' + (process.env.ANDROID_BUILD_TOOLS || '36.0.0') + '/aapt';
  const version = async apk => {
    const { stdout } = await promisify(execFile)(tool, ['dump', 'badging', apk]);
    const info = stdout.match(/^package: name='([^']+)' versionCode='(\d+)'/);
    assert.equal(info?.[1], pkg, 'Not a dedicated QA package');
    return Number(info[2]);
  };
  assert(await version(previous) < await version(current), 'Expected an older QA build');
}
const host = '127.0.0.1';
const home = realpathSync(mkdtempSync('/tmp/tma-android-'));
const state = home + '/Library/Application Support/TapMyAgent';
const app = state + '/server';
const codes = serials.map(() => randomBytes(16).toString('hex'));
let child;

async function device(serial, index, port) {
  const adb = async (...args) => {
    try {
      return (await promisify(execFile)('adb', ['-s', serial, ...args], { timeout: 110000 })).stdout.trim();
    } catch (e) {
      throw Error('Device ' + index + ' adb ' + args[0] + ' failed: ' + e.code);
    }
  };
  const gateway = String(randomInt(20000, 29000));
  const tunnel = String(randomInt(30000, 39000));
  const peers = new Set();
  let forward, installed = false, stopping = false;
  // The test process connects to its loopback relay. Only TLS bytes travel to the isolated gateway.
  function supplyTunnel() {
    if (stopping) return;
    const socket = connect(Number(forward), host);
    peers.add(socket);
    let used = false;
    socket.on('error', () => socket.destroy()).on('close', () => {
      peers.delete(socket);
      if (!used && !stopping) setTimeout(supplyTunnel, 200);
    });
    socket.once('data', data => {
      if (data[0] !== 1) return socket.destroy();
      used = true;
      supplyTunnel();
      const upstream = connect(port, host);
      upstream.on('error', () => upstream.destroy()).on('close', () => socket.destroy());
      socket.on('close', () => upstream.destroy());
      if (data.length > 1) upstream.write(data.subarray(1));
      upstream.pipe(socket).pipe(upstream);
    });
  }

  try {
    const users = [...(await adb('shell', 'pm', 'list', 'users')).matchAll(/UserInfo\{(\d+):/g)];
    assert(users.length, 'Cannot enumerate test users');
    for (const [, user] of users) {
      assert.equal(await adb('shell', 'pm', 'list', 'packages', '-u', '--user', user, pkg), '', 'QA package already exists');
    }
    const result = await adb('install', previous || current);
    assert(result.includes('Success'), result);
    installed = true;
    forward = await adb('forward', 'tcp:0', 'tcp:' + tunnel);
    assert(/^\d+$/.test(forward));
    supplyTunnel();
    let firstPid;
    for (const phase of ['pair', 'restore']) {
      assert.equal(child.exitCode, null);
      const output = await adb('shell', 'am', 'instrument', '-w', '-r',
        '-e', 'phase', phase, '-e', 'port', gateway, '-e', 'tunnel', tunnel,
        '-e', 'lifecycle', index === 0 ? 'yes' : 'no',
        '-e', 'code', phase === 'pair' ? codes[index] : 'unused',
        pkg + '/com.tapmyagent.android.DeviceChecks');
      console.log(index, phase, output.replaceAll(codes[index], '<temporary>'));
      assert(output.includes('result=PASS') && output.includes('INSTRUMENTATION_CODE: -1'));
      const pid = output.match(/pid=(\d+)/)?.[1];
      assert(pid);
      if (phase === 'pair') {
        firstPid = pid;
        await adb('shell', 'am', 'force-stop', pkg);
        await sleep(600);
        if (previous) {
          assert((await adb('install', '-r', current)).includes('Success'), 'QA upgrade failed');
          console.log(index, 'QA upgrade OK');
        }
      } else assert.notEqual(pid, firstPid);
    }
  } finally {
    stopping = true;
    for (const peer of peers) peer.destroy();
    try {
      if (forward) await adb('forward', '--remove', 'tcp:' + forward);
    } finally {
      if (installed) assert((await adb('uninstall', pkg)).includes('Success'));
    }
  }
}

try {
  const backend = createServer();
  backend.listen(0, host);
  await once(backend, 'listening');
  const port = backend.address().port;
  await new Promise(resolve => backend.close(resolve));
  mkdirSync(app, { recursive: true });
  fixture(home, 500);
  const bin = app + '/tapmyagent';
  cpSync(process.env.TMA_BINARY || 'server-rs/target/release/tapmyagent', bin);
  chmodSync(bin, 0o700);
  for (const f of ['tls.key', 'tls.pem']) cpSync('artifacts/device/' + f, home + '/' + f);
  cpSync(home + '/tls.pem', app + '/mac-public.pem');
  writeFileSync(app + '/.rust-install', '1\n');
  writeFileSync(app + '/config.local.json', JSON.stringify({
    host, port, engines: ['agy'], desktopHome: home, tlsDirectory: home,
  }));
  const db = new DatabaseSync(state + '/devices.sqlite');
  db.exec('CREATE TABLE pairing(hash TEXT PRIMARY KEY,role TEXT,expires INTEGER)');
  for (const code of codes) {
    db.prepare('INSERT INTO pairing VALUES(?,?,?)')
      .run(createHash('sha256').update(code).digest('hex'), 'viewer', Date.now() + 300000);
  }
  db.close();
  child = spawn(bin, ['serve'], { env: { ...process.env, HOME: home }, stdio: ['ignore','ignore','inherit'] });
  await once(child, 'spawn');
  const results = await Promise.allSettled(serials.map((s, i) => device(s, i, port)));
  for (const r of results) if (r.status === 'rejected') throw r.reason;
} finally {
  if (child?.pid && child.exitCode === null && child.signalCode === null) {
    const exit = once(child, 'exit');
    child.kill();
    await exit;
  }
  rmSync(home, { recursive: true, force: true });
}
