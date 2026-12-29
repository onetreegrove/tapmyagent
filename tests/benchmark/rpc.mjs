import { createRequire } from 'node:module';
import { once } from 'node:events';
const WebSocket = createRequire(
  new URL('../../server/package.json', import.meta.url),
)('ws');

export async function connect(
  { host = '127.0.0.1', port, ca },
  route,
  token,
  onEvent = () => {},
) {
  const socket = new WebSocket('wss://' + host + ':' + port + route, {
    headers: { Authorization: 'Bearer ' + token },
    ca,
    perMessageDeflate: false,
    handshakeTimeout: 5000,
  });
  let seq = 0;
  const pending = new Map();
  function finish(id, value, error) {
    const job = pending.get(id);
    if (!job) return;
    clearTimeout(job.timer);
    pending.delete(id);
    if (error) job.reject(new Error(job.method + ' ' + error));
    else job.resolve(value);
  }
  socket.on('message', (data) => {
    const msg = JSON.parse(data);
    if (msg.method) onEvent(msg, socket);
    else finish(msg.id, msg.result, msg.error?.code);
  });
  socket.on('close', () => {
    for (const id of pending.keys()) finish(id, null, 'closed');
  });
  socket.on('error', () => socket.terminate());
  function rpc(method, params = {}) {
    const id = ++seq;
    return new Promise((resolve, reject) => {
      pending.set(id, {
        method,
        resolve,
        reject,
        timer: setTimeout(() => finish(id, null, 'timeout'), 30000),
      });
      socket.send(JSON.stringify({ id, method, params }));
    });
  }
  try {
    await once(socket, 'open');
    const hello = await rpc('initialize', {
      clientInfo: { name: 'tapmyagent_test', version: '1.0.0' },
      capabilities: { experimentalApi: true },
    });
    socket.send(JSON.stringify({ method: 'initialized' }));
    return { rpc, hello, close: () => socket.terminate() };
  } catch (e) {
    socket.terminate();
    throw e;
  }
}
