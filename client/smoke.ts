// A real loopback gateway with disposable TLS, device registry and AGY data.
import { Database } from "bun:sqlite";
import { join } from "node:path";
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import { createInterface } from "node:readline";
import { Readable } from "node:stream";

process.umask(0o077);
function run(args: string[]) {
  const result = Bun.spawnSync(args, { stderr: "pipe" });
  if (result.exitCode !== 0) throw Error(result.stderr.toString());
  return result.stdout.toString().trim();
}
function fixture(file: (name: string) => string, reply: string) {
  mkdirSync(file("config/projects"), { recursive: true });
  mkdirSync(file("antigravity/conversations"), { recursive: true });
  writeFileSync(
    file("config/projects/one.json"),
    JSON.stringify({
      id: "one",
      name: "Demo",
      projectResources: { resources: [{ folderUri: "file:///tmp" }] },
    }),
  );
  const db = new Database(file("antigravity/conversation_summaries.db"));
  db.exec(`
 CREATE TABLE conversation_summaries(conversation_id,project_id,title,last_modified_time,not_fully_idle,status,step_count,source,app_data_dir,nesting_depth);
 CREATE TABLE conversations_fts(conversation_id,chunk_index,user_body,agent_body,user_step_byte_offsets,agent_step_byte_offsets,archived,chunk_first_step,chunk_last_step);
 INSERT INTO conversation_summaries VALUES('one','one','demo','2026-12-26',0,'CASCADE_RUN_STATUS_IDLE',2,'','antigravity',0);
 `);
  db.run(
    `INSERT INTO conversations_fts VALUES('one',0,'question',?,cast('[[0,0]]' as blob),cast('[[1,0]]' as blob),0,0,1);`,
    [reply],
  );
  db.close();
  const steps = new Database(file("antigravity/conversations/one.db"));
  steps.exec(
    "CREATE TABLE steps(idx,step_type,status); INSERT INTO steps VALUES(0,14,3),(1,15,3)",
  );
  steps.close();
  writeFileSync(
    file("cert.cnf"),
    `[req]
distinguished_name=dn
prompt=no
x509_extensions=ext
[dn]
CN=localhost
[ext]
subjectAltName=IP:127.0.0.1
basicConstraints=critical,CA:FALSE
extendedKeyUsage=serverAuth
`,
  );
  run([
    "openssl",
    "req",
    "-config",
    file("cert.cnf"),
    "-x509",
    "-newkey",
    "rsa:2048",
    "-nodes",
    "-days",
    "1",
    "-keyout",
    file("tls.key"),
    "-out",
    file("tls.pem"),
  ]);
}

type Gateway = {
  port: string;
  file: (name: string) => string;
  cli: (...args: string[]) => string;
};
export async function withGateway(
  reply: string,
  test: (server: Gateway) => Promise<void>,
) {
  const root = mkdtempSync("/tmp/tapmyagent-");
  const file = (name: string) => join(root, name);
  const gateway = [
    join(import.meta.dir, "../gateway/target/debug/tapmyagent"),
    "--isolated",
    root,
  ];

  const cli = (...args: string[]) => run([...gateway, ...args]);
  try {
    fixture(file, reply);
    cli("init");
    const child = Bun.spawn(
      [
        ...gateway,
        "serve",
        root,
        root,
        root,
        file("app.plist"),
        "2.43.1",
        "synthetic",
      ],
      { stdin: "pipe", stdout: "pipe", stderr: "inherit" },
    );
    try {
      const lines = createInterface({ input: Readable.fromWeb(child.stdout) });
      const port = (await lines[Symbol.asyncIterator]().next()).value;
      if (!port || !/^\d+$/.test(port)) throw Error("隔离网关启动失败");

      await test({ port, file, cli });
    } finally {
      child.stdin.end();
      if (await child.exited) throw Error("隔离网关异常退出");
    }
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
}

async function smoke({ file, port, cli }: Gateway, other: Gateway) {
  // A disconnected initialization is safe to retry. A lost claim response
  // is ambiguous, so the client must stop after exactly one device/pair.
  let opens = 0,
    claims = 0;
  // Exercise the live Codex socket without connecting to a desktop engine.
  let interrupts = 0;
  const control = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    tls: { key: Bun.file(file("tls.key")), cert: Bun.file(file("tls.pem")) },
    fetch(req, server) {
      if (server.upgrade(req, { data: new URL(req.url).pathname })) return;
      return new Response(null, { status: 400 });
    },
    websocket: {
      message(socket, raw) {
        const { method, id, params } = JSON.parse(String(raw));
        const reply = (result: unknown) =>
          socket.send(JSON.stringify({ id, result }));
        const turn = { id: "t", status: "interrupted", items: [] };
        switch (method) {
          case "initialized":
            return;
          case "initialize":
            reply(
              socket.data === "/gateway"
                ? { protocol: "gateway-v1", channel: "gateway" }
                : { protocol: "agent-v1", engineId: "codex" },
            );
            return;
          case "engines/list":
            reply({
              engines: [
                {
                  id: "codex",
                  status: "online",
                  protocol: "agent-v1",
                  capabilities: ["runtime.full"],
                },
              ],
            });
            return;
          case "thread/resume":
            reply({
              thread: { id: "a" },
              initialTurnsPage: { data: [{ ...turn, status: "inProgress" }] },
            });
            return;
          case "turn/interrupt":
            if (
              params.threadId !== "a" ||
              params.turnId !== "t" ||
              ++interrupts !== 1
            )
              return socket.terminate();
            reply({});
            socket.send(
              JSON.stringify({
                method: "turn/completed",
                params: { threadId: "a", turn },
              }),
            );
            return;
          case "thread/turns/list":
            if (!interrupts) return socket.terminate();
            reply({ data: [turn] });
            return;
          default:
            socket.terminate();
        }
      },
    },
  });
  const faulty = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    tls: { key: Bun.file(file("tls.key")), cert: Bun.file(file("tls.pem")) },
    fetch(req, server) {
      if (server.upgrade(req)) return;
      return new Response(null, { status: 400 });
    },
    websocket: {
      open() {
        opens++;
      },
      message(socket, raw) {
        const { method, id } = JSON.parse(String(raw));
        if (method === "initialize") {
          if (opens === 1) return socket.terminate();
          socket.send(
            JSON.stringify({
              id,
              result: { protocol: "gateway-v1", channel: "pair" },
            }),
          );
        } else if (method === "device/pair") {
          claims++;
          socket.terminate();
        }
      },
    },
  });
  try {
    const test = Bun.spawn(
      [
        "cargo",
        "test",
        "--locked",
        "--lib",
        "isolated_gateway",
        "--",
        "--ignored",
      ],
      {
        cwd: join(import.meta.dir, "src-tauri"),
        stdout: "inherit",
        stderr: "inherit",
        env: {
          ...process.env,
          TEST_PORT: port,
          TEST_CONTROL_PORT: String(control.port),
          TEST_FAULT_PORT: String(faulty.port),
          TEST_PEM: file("tls.pem"),
          TEST_PAIR: cli("pair", "--read-only"),
          TEST_OTHER_PORT: other.port,
          TEST_OTHER_PEM: other.file("tls.pem"),
          TEST_OTHER_PAIR: other.cli("pair"),
        },
      },
    );
    if (await test.exited) throw Error("配对与读取测试失败");
    if (interrupts !== 1) throw Error("Codex 中断次数异常");
    if (opens !== 2 || claims !== 1) throw Error("配对重试次数异常");
  } finally {
    control.stop(true);
    faulty.stop(true);
  }
}

if (import.meta.main) {
  await withGateway("answer", (first) =>
    withGateway("second reply", (second) => smoke(first, second)),
  );
}
