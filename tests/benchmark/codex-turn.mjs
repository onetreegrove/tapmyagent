import { connect } from './rpc.mjs';
import { readFileSync } from 'node:fs';
import { setTimeout as sleep } from 'node:timers/promises';
import assert from 'node:assert/strict';
const { port, cert, cwd, token } = JSON.parse(readFileSync(0, 'utf8'));
const events = [];
const c = await connect(
  { port, ca: readFileSync(cert) },
  '/engines/codex',
  token,
  (m) => events.push(m),
);
try {
  const { thread } = await c.rpc('thread/start', {
    cwd,
    ephemeral: true,
    sandbox: 'read-only',
    approvalPolicy: 'never',
    historyMode: 'paginated',
  });
  const threadId = thread.id;
  assert(threadId);
  assert.equal(thread.cwd, cwd);
  for (const key of ['OK', 'STOP', 'NEXT']) {
    events.length = 0;
    const { turn } = await c.rpc('turn/start', {
      threadId,
      input: [
        {
          type: 'text',
          text: 'Use no tools. Reply only TMA-' + key,
          text_elements: [],
        },
      ],
    });
    const interrupted = key === 'STOP';
    if (interrupted)
      await c.rpc('turn/interrupt', { threadId, turnId: turn.id });
    const completed = () =>
      events.find(
        (e) =>
          e.method === 'turn/completed' &&
          e.params.threadId === threadId &&
          e.params.turn.id === turn.id,
      );
    for (let i = 0; i < 300 && !completed(); i++) await sleep(200);
    assert.equal(
      completed()?.params.turn.status,
      interrupted ? 'interrupted' : 'completed',
    );
    if (!interrupted)
      assert(
        events.some(
          (e) =>
            e.method === 'item/completed' &&
            e.params.turnId === turn.id &&
            e.params.item.type === 'agentMessage' &&
            e.params.item.text.includes('TMA-' + key),
        ),
      );
    console.log(key, completed().params.turn.status);
  }
} finally {
  c.close();
}
