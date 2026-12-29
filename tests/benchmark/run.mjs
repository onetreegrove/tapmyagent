// node >=22.13, Bun, server/node_modules. No production credentials or model calls.
import {
  mkdtempSync,
  mkdirSync,
  cpSync,
  writeFileSync,
  readFileSync,
  rmSync,
  chmodSync,
  symlinkSync,
  realpathSync,
} from 'node:fs';
import { spawn, execFileSync } from 'node:child_process';
import { DatabaseSync } from 'node:sqlite';
import { createServer } from 'node:net';
import { once } from 'node:events';
import { setTimeout as sleep } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';
import { connect } from './rpc.mjs';
process.umask(0o077);
const root = fileURLToPath(new URL('../../', import.meta.url));
const rust =
  process.env.TMA_BINARY || root + 'server-rs/target/release/tapmyagent';
const host = '127.0.0.1';
const calendar = {
  zoneId: 'UTC',
  dayStarts: [1800000000, 1799913600, 1799481600, 1797494400],
  limit: 50,
};
const ms = () => performance.now();
const round = (n) => Math.round(n * 100) / 100;
async function measure(n, fn) {
  const samples = [];
  for (let i = 0; i < n; i++) {
    const t = ms();
    await fn(i);
    samples.push(ms() - t);
  }
  samples.sort((a, b) => a - b);
  return [
    round(samples[Math.floor(n / 2)]),
    round(samples[Math.ceil(0.95 * n) - 1]),
  ];
}
function fixture(dir, count) {
  const base = dir + '/antigravity';
  mkdirSync(base, { recursive: true });
  mkdirSync(dir + '/config/projects', { recursive: true });
  for (let i = 0; i < 10; i++)
    writeFileSync(
      dir + '/config/projects/p' + i + '.json',
      JSON.stringify({
        id: 'p' + i,
        name: 'Project ' + i,
        projectResources: {
          resources: [{ folderUri: 'file:///tmp/fixture' + i }],
        },
      }),
    );
  const db = new DatabaseSync(base + '/conversation_summaries.db');
  db.exec(`CREATE TABLE conversation_summaries(conversation_id TEXT PRIMARY KEY,project_id,title,last_modified_time,not_fully_idle,status,step_count,source,app_data_dir,nesting_depth);
    CREATE TABLE conversations_fts(conversation_id,chunk_index,user_body,agent_body,user_step_byte_offsets,agent_step_byte_offsets,archived,chunk_first_step,chunk_last_step);
    CREATE INDEX lookup ON conversations_fts(conversation_id);
    BEGIN`);
  const summary = db.prepare(
    "INSERT INTO conversation_summaries VALUES(?,?,?,?,0,'CASCADE_RUN_STATUS_IDLE',?,'','antigravity',0)",
  );
  const text = db.prepare(
    'INSERT INTO conversations_fts VALUES(?,0,?,?,?,?,0,0,?)',
  );
  for (let i = 0; i < count; i++) {
    const n = i === 0 ? 1000 : 2;
    summary.run(
      't' + i,
      'p' + (i % 10),
      '测试 thread ' + i,
      new Date(1800000000000 - i * 1000).toISOString(),
      BigInt(n * 2),
    );
    const offsets = (bit, len) =>
      Buffer.from(
        JSON.stringify(
          Array.from({ length: n }, (_, j) => [j * 2 + bit, len * j]),
        ),
      );
    text.run(
      't' + i,
      'input\n'.repeat(n),
      ('needle ' + 'a'.repeat(120) + '\n').repeat(n),
      offsets(0, 6),
      offsets(1, 128),
      BigInt(n * 2 - 1),
    );
  }
  db.exec('COMMIT');
  db.close();
}
function usage(pid) {
  const [time, rss] = execFileSync(
    'ps',
    ['-p', String(pid), '-o', 'time=,rss='],
    { encoding: 'utf8' },
  )
    .trim()
    .split(/\s+/);
  return {
    cpu: time.split(':').reduce((a, b) => a * 60 + Number(b), 0),
    rss: round(+rss / 1024),
  };
}
async function sample(pid) {
  const start = usage(pid),
    t = ms();
  await sleep(5000);
  const end = usage(pid);
  return {
    cpuPct: round(((end.cpu - start.cpu) * 100000) / (ms() - t)),
    rssMiB: end.rss,
  };
}
async function run(kind, count) {
  const home = realpathSync(mkdtempSync('/tmp/tmab-'));
  const state = home + '/Library/Application Support/TapMyAgent',
    app = state + '/server';
  let child;
  try {
    mkdirSync(app, { recursive: true });
    fixture(home, count);
    writeFileSync(
      home + '/cert.cnf',
      '[req]\ndistinguished_name=dn\nprompt=no\nx509_extensions=ext\n[dn]\nCN=localhost\n[ext]\nsubjectAltName=IP:127.0.0.1\nbasicConstraints=critical,CA:FALSE\nextendedKeyUsage=serverAuth\n',
    );
    execFileSync(
      '/usr/bin/openssl',
      [
        'req',
        '-config',
        'cert.cnf',
        '-x509',
        '-newkey',
        'rsa:2048',
        '-nodes',
        '-days',
        '1',
        '-keyout',
        'tls.key',
        '-out',
        'tls.pem',
      ],
      { cwd: home, stdio: 'ignore' },
    );
    const ca = readFileSync(home + '/tls.pem');
    writeFileSync(app + '/mac-public.pem', ca);
    const sock = createServer();
    sock.listen(0, host);
    await once(sock, 'listening');
    const port = sock.address().port;
    sock.close();
    await once(sock, 'close');
    writeFileSync(
      app + '/config.local.json',
      JSON.stringify({
        host,
        port,
        engines: ['agy'],
        desktopHome: home,
        tlsDirectory: home,
      }),
    );
    let cmd, args;
    if (kind === 'reference') {
      cpSync(root + 'server/src', app + '/src', { recursive: true });
      cpSync(root + 'server/config.json', app + '/config.json');
      symlinkSync(root + 'server/node_modules', app + '/node_modules');
      cmd = 'bun';
      args = ['--no-env-file', app + '/src/gateway.ts'];
    } else {
      cmd = app + '/tapmyagent';
      args = ['serve'];
      cpSync(rust, cmd);
      chmodSync(cmd, 0o700);
      writeFileSync(app + '/.rust-install', '1\n');
    }
    const env = { host, port, ca };
    const db = new DatabaseSync(state + '/devices.sqlite');
    const token = crypto.randomUUID().replaceAll('-', '').repeat(2);
    const digest = Buffer.from(
      await crypto.subtle.digest('SHA-256', Buffer.from(token)),
    ).toString('hex');
    db.exec(
      'CREATE TABLE IF NOT EXISTS device(id TEXT PRIMARY KEY,hash TEXT UNIQUE,role TEXT,created INTEGER)',
    );
    db.prepare('INSERT INTO device VALUES(?,?,?,?)').run(
      '0123456789abcdef',
      digest,
      'operator',
      Date.now(),
    );
    db.close();
    const start = ms();
    child = spawn(cmd, args, {
      env: { ...process.env, HOME: home },
      stdio: ['ignore', 'ignore', 'inherit'],
    });
    await once(child, 'spawn');

    const events = [];
    const open = () =>
      connect(env, '/engines/agy', token, (m) => events.push(m));
    let c;
    while (!c && ms() - start < 10000) {
      assert.equal(child.exitCode, null);
      assert.equal(child.signalCode, null);
      try {
        c = await open();
      } catch (e) {
        if (e.code !== 'ECONNREFUSED') throw e;
        await sleep(5);
      }
    }
    assert(c);
    const result = { kind, count, startupMs: round(ms() - start) };
    c.close();
    result.idle = await sample(child.pid);
    result.connect = await measure(12, async () => {
      const client = await open();
      client.close();
    });
    c = await open();
    const { rpc } = c;
    result.refresh = await measure(8, async () => {
      const r = await rpc('activity/list', { ...calendar, refresh: true });
      assert.equal(
        r.projects.reduce((s, p) => s + p.count, 0),
        count,
      );
      assert.equal(r.data.length, 50);
    });
    result.page = await measure(25, async () =>
      assert.equal((await rpc('activity/list', calendar)).data.length, 50),
    );
    result.search = await measure(15, async () =>
      assert.equal(
        (await rpc('activity/search', { query: 'needle', text: true })).data
          .length,
        8,
      ),
    );
    result.history = await measure(12, async () =>
      assert.equal(
        (await rpc('thread/turns/list', { threadId: 't0', limit: 50 })).data
          .length,
        50,
      ),
    );
    for (let i = 0; i < 8; i++)
      await rpc('thread/resume', { threadId: 't' + i });
    result.watch8 = await sample(child.pid);
    if (kind === 'rust') {
      const writer = new DatabaseSync(
        home + '/antigravity/conversation_summaries.db',
      );
      try {
        writer.exec('PRAGMA journal_mode=WAL; PRAGMA wal_autocheckpoint=0');
        for (const value of ['verify', 'second']) {
          events.length = 0;
          writer
            .prepare(
              "UPDATE conversations_fts SET agent_body=replace(agent_body,?,?) WHERE conversation_id='t1'",
            )
            .run(value === 'verify' ? 'needle' : 'verify', value);
          for (
            let i = 0;
            i < 40 &&
            !events.some(
              (m) =>
                m.method === 'thread/changed' &&
                m.params.threadId === 't1' &&
                m.params.state === 'changed',
            );
            i++
          )
            await sleep(100);
          assert(
            events.some(
              (m) =>
                m.method === 'thread/changed' &&
                m.params.threadId === 't1' &&
                m.params.state === 'changed',
            ),
          );
          assert(
            JSON.stringify(
              await rpc('thread/turns/list', { threadId: 't1' }),
            ).includes(value),
          );
        }
      } finally {
        writer.close();
      }
    }
    c.close();
    if (process.env.TMA_RECONNECT === '1') {
      const durations = [];
      for (let i = 0; i < 24; i++) {
        await sleep(850);
        const begin = ms();
        const client = await open();
        durations.push(ms() - begin);
        client.close();
      }
      durations.sort((a, b) => a - b);
      result.spacedConnect = [round(durations[12]), round(durations[22])];
      const client = await open();
      try {
        const file = home + '/config/projects/p1.json';
        const project = JSON.parse(readFileSync(file, 'utf8'));
        writeFileSync(file, JSON.stringify({ ...project, name: 'Renamed' }));
        await sleep(900);
        const page = await client.rpc('project/list', {});
        assert.equal(page.data.find((p) => p.id === 'p1').name, 'Renamed');
      } finally {
        client.close();
      }
    }
    console.log(JSON.stringify(result));
  } finally {
    if (child?.pid && child.exitCode === null && child.signalCode === null) {
      const exit = once(child, 'exit');
      child.kill();
      await exit;
    }
    rmSync(home, { recursive: true, force: true });
  }
}
const order =
  process.argv.length > 2 ? process.argv.slice(2) : ['reference', 'rust'];
assert(order.every((k) => ['reference', 'rust'].includes(k)));
for (const count of [500, 5000])
  for (const kind of order) await run(kind, count);
