// Opt-in, uses model quota. Keep device credentials off argv and disk outside the isolated registry.
import { isolatedRegistry, rustGateway } from '../../server-rs/harness';
import { join } from 'node:path';
import { mkdtempSync, rmSync } from 'node:fs';
import { tlsDirectory } from '../../server/src/config';
if (process.argv[2] !== '--use-model') throw Error('Requires --use-model');
const cwd = mkdtempSync('/private/tmp/tma-live-');
const isolated = isolatedRegistry();
try {
  const service = await rustGateway(isolated.dir);
  try {
    const { token } = isolated.reg.claim(isolated.reg.issue('operator'));
    const proc = Bun.spawn(['node', join(import.meta.dir, 'codex-turn.mjs')], {
      stdin: 'pipe',
      stdout: 'inherit',
      stderr: 'inherit',
    });
    proc.stdin.write(
      JSON.stringify({
        cwd,
        port: service.port,
        token,
        cert: join(tlsDirectory, 'tls.pem'),
      }),
    );
    proc.stdin.end();
    if ((await proc.exited) !== 0) throw Error('Codex live test failed');
  } finally {
    await service.stop();
  }
} finally {
  isolated.dispose();
  rmSync(cwd, { recursive: true, force: true });
}
