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
  let interrupts = 0,
    created = 0,
    lost = 0,
    firstTurns = 0;
  let permissionTurns = 0,
    permissionCreates = 0;
  const readonlySettings = {
    sandbox: { type: "readOnly", networkAccess: false },
    approvalPolicy: "never",
    approvalsReviewer: "user",
  };
  const edits: string[] = [];
  const forks: string[] = [];
  const queueWrites: string[] = [];
  const waiting = [
    {
      id: "first",
      clientUserMessageId: "desktop",
      input: [{ type: "text", text: "first" }],
    },
  ];
  const parent = { id: "source", cwd: "/work", status: { type: "idle" } };
  const round = (id: string, status = "completed") => ({
    id,
    status,
    items: [],
  });
  const managed = {
    id: "manage",
    name: "old",
    archived: false,
    status: { type: "idle" },
  };
  let freshSocket: unknown;
  const resumed: Array<() => void> = [];
  const muxPeers = new Set<unknown>();
  const offsets: number[] = [];
  const concurrent: Array<() => void> = [];
  const focusCalls: string[] = [];
  let focusTurn = { id: "initial", status: "completed", items: [] };
  const unsubscribed: string[] = [];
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
        const thread = params?.threadId;
        if (thread?.startsWith("focus-")) {
          const notify = (method: string, data: object) =>
            socket.send(JSON.stringify({ method, params: { threadId: thread, ...data } }));
          switch (method) {
            case "thread/resume":
              reply({
                thread: { id: thread, status: { type: "idle" }, canAcceptDirectInput: true },
                initialTurnsPage: { data: [focusTurn] },
              });
              return;
            case "turn/start":
              focusCalls.push(params.input[0].text);
              focusTurn = { ...focusTurn, id: "tx-" + params.input[0].text };
              // Even completion before the RPC response must reach follow().
              notify("turn/completed", { turn: focusTurn });
              reply({ turn: focusTurn });
              return;
            case "thread/turns/list":
              reply({ data: [focusTurn] });
              return;
            case "thread/unsubscribe":
              unsubscribed.push(thread);
              reply({});
              return;
            case "test/change":
              notify("thread/status/changed", { status: { type: "active" } });
              reply({});
              return;
            case "test/offline":
              notify("engines/changed", { engines: [] });
              reply({});
              return;
          }
        }
        if (thread?.startsWith("mux-")) {
          if (method === "thread/unsubscribe") {
            unsubscribed.push(thread);
            reply({});
            return;
          }
          if (method === "thread/resume") {
            muxPeers.add(socket);
            // A server request with a colliding id comes before the RPC result.
            socket.send(JSON.stringify({
              id, method: "item/commandExecution/requestApproval", params: { threadId: thread },
            }));
            resumed.push(() => reply({ thread: { id: thread } }));
            if (resumed.length === 2) resumed.reverse().forEach(send => send());
            return;
          }
          if (thread === "mux-revoke") return socket.close(4001, "revoked");
          if (thread === "mux-late") {
            setTimeout(() => reply({ stale: true }), 100);
            return;
          }
          if (thread === "mux-chat") {
            muxPeers.add(socket);
            concurrent.push(() => reply({ data: ["chat"] }));
            if (concurrent.length === 2) concurrent.forEach(send => send());
            return;
          }
          if (thread === "mux-file") {
            const {offset, revision} = params.download;
            const chunk = 1024 * 1024;
            offsets.push(offset);
            const send = () => reply({
              offset, revision: "a".repeat(64), sizeBytes: chunk + 2,
              dataBase64: (offset ? Buffer.from([0, 255]) : Buffer.alloc(chunk, 123)).toString("base64"),
            });
            if (!offset) {
              muxPeers.add(socket);
              concurrent.push(send);
              if (concurrent.length === 2) concurrent.forEach(send => send());
            } else if (offsets.length === 2) {
              socket.terminate();
            } else if (revision === "a".repeat(64)) send();
            return;
          }
        }
        switch (method) {
          case "initialized":
            return;
          case "thread/unsubscribe":
            reply({ status: "unsubscribed" });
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
                  capabilities: [
                    "runtime.full",
                    "thread.create",
                    "project.list",
                    "activity.file",
                    "input.files",
                    "file.download",
                  ],
                },
              ],
            });
            return;
          case "thread/queue/list":
            reply(
              params.cursor === "next"
                ? { data: waiting.slice(1) }
                : {
                    data: waiting.slice(0, 1),
                    nextCursor: waiting.length > 1 ? "next" : null,
                  },
            );
            return;
          case "thread/queue/add": {
            const { clientUserMessageId, input } = params;
            queueWrites.push(input[0].text);
            const queuedSubmission = {
              id: "row-" + waiting.length,
              clientUserMessageId,
              input,
            };
            waiting.push(queuedSubmission);
            if (input[0].text === "lost") return socket.terminate();
            reply({ queuedSubmission });
            return;
          }
          case "thread/queue/delete": {
            const ix = waiting.findIndex(
              (row) => row.id === params.queuedSubmissionId,
            );
            queueWrites.push("delete-" + ix);
            if (ix >= 0) waiting.splice(ix, 1);
            reply({ deleted: ix >= 0 });
            return;
          }
          case "activity/file": {
            const { offset, revision } = params.download;
            const chunk = 1024 * 1024;
            if (params.threadId !== "files" || params.path !== "file.bin" ||
                (offset !== 0 && (offset !== chunk || revision !== "a".repeat(64))))
              throw Error("文件分块请求不匹配");
            reply({
              offset,
              revision: "a".repeat(64),
              sizeBytes: chunk + 2,
              dataBase64: (offset ? Buffer.from([0, 255]) : Buffer.alloc(chunk, 123)).toString("base64"),
            });
            return;
          }
          case "fs/readDirectory":
            reply({ entries: params.path === "/work" ? [{fileName:"client",isDirectory:true}] : [] });
            return;
          case "fuzzyFileSearch":
            reply({ files: params.roots[0] === "/work" && params.query === "client"
              ? [{path:"/work/client/src"}, {path:"/work-other/bad"}] : [] });
            return;
          case "thread/list":
            if (params.includedThreadIds?.[0] === "mentions" && params.archived === false) {
              reply({data:[{id:"mentions",cwd:"/work"}]});
              return;
            }
            if (
              params.includedThreadIds?.[0] === "queue-source" &&
              params.archived === false
            ) {
              reply({
                data: [{ id: "queue-source", status: { type: "active" } }],
              });
              return;
            }
            if (
              params.includedThreadIds?.[0] === parent.id &&
              params.archived === false
            ) {
              reply({ data: [parent] });
              return;
            }
            reply({
              data: params.archived === managed.archived ? [managed] : [],
            });
            return;
          case "thread/name/set":
          case "thread/archive":
          case "thread/unarchive":
            edits.push(method);
            if (params.threadId !== managed.id) return socket.terminate();
            if (method === "thread/name/set") {
              if (params.name !== "unknown") managed.name = params.name;
              return socket.terminate();
            }
            managed.archived = method === "thread/archive";
            if (managed.archived) return socket.terminate();
            reply({ thread: managed });
            return;
          case "project/list":
            reply(
              params.cursor === "more"
                ? {
                    data: [
                      { id: "p", name: "Work", roots: [{ path: "/work" }] },
                    ],
                  }
                : {
                    data: [{ id: "other", roots: [{ path: "/other" }] }],
                    nextCursor: "more",
                  },
            );
            return;
          case "fs/getMetadata":
            reply({ isDirectory: params.path !== "/missing" });
            return;
          case "thread/read":
            if (
              params.includeTurns !== false ||
              params.threadId !== "branch-early"
            )
              return socket.terminate();
            reply({ thread: { id: params.threadId, forkedFromId: "source" } });
            return;
          case "thread/fork": {
            const point = params.lastTurnId ?? "all";
            forks.push(point);
            if (
              params.threadId !== parent.id ||
              !params.excludeTurns ||
              !params.deferGoalContinuation ||
              point === "lost"
            )
              return socket.terminate();
            reply({
              thread: {
                ...parent,
                id: "branch-" + point,
                forkedFromId: parent.id,
              },
            });
            return;
          }
          case "configRequirements/read":
            reply({
              requirements: {
                allowedSandboxModes: ["read-only", "workspace-write"],
                allowedApprovalsReviewers: ["user"],
              },
            });
            return;
          case "thread/start":
            if (params.cwd === "/permission") {
              if (
                ++permissionCreates !== 1 ||
                params.sandbox !== "read-only" ||
                params.sandboxPolicy ||
                params.approvalPolicy !== "never" ||
                params.approvalsReviewer !== "user"
              )
                return socket.terminate();
              reply({
                ...readonlySettings,
                thread: {
                  ...parent,
                  id: "permission-new",
                  cwd: "/permission",
                  canAcceptDirectInput: true,
                  historyMode: "paginated",
                },
              });
              return;
            }
            if (params.cwd === "/lost") {
              lost++;
              return socket.terminate();
            }
            if (
              ++created !== 1 ||
              params.cwd !== "/work" ||
              params.projectId !== "p" ||
              params.historyMode !== "paginated"
            )
              return socket.terminate();
            freshSocket = socket;
            reply({
              thread: {
                id: "new",
                cwd: "/work",
                projectId: "p",
                historyMode: "paginated",
                canAcceptDirectInput: true,
                status: { type: "idle" },
              },
            });
            return;
          case "turn/start": {
            if (params.threadId === parent.id) {
              if (
                ++permissionTurns !== 1 ||
                params.sandbox ||
                params.sandboxPolicy?.type !== "readOnly" ||
                params.sandboxPolicy.networkAccess !== false ||
                params.approvalPolicy !== "never" ||
                params.approvalsReviewer !== "user"
              )
                return socket.terminate();
              const update = (threadId: string, kind: string) =>
                socket.send(
                  JSON.stringify({
                    method: "thread/settings/updated",
                    params: {
                      threadId,
                      threadSettings: {
                        approvalPolicy: "never",
                        approvalsReviewer: "user",
                        sandboxPolicy: { type: kind, networkAccess: false },
                      },
                    },
                  }),
                );
              update(parent.id, "readOnly");
              update("other", "dangerFullAccess");
              reply({ turn: round("permission-turn") });
              socket.send(
                JSON.stringify({
                  method: "turn/completed",
                  params: {
                    threadId: parent.id,
                    turn: round("permission-turn"),
                  },
                }),
              );
              return;
            }
            if (
              ++firstTurns !== 1 ||
              socket !== freshSocket ||
              params.threadId !== "new" ||
              !params.clientUserMessageId ||
              params.input[0].text !== "first"
            )
              return socket.terminate();
            reply({ turn: { id: "first-turn" } });
            socket.send(
              JSON.stringify({
                method: "turn/completed",
                params: { threadId: "new", turn: { id: "first-turn" } },
              }),
            );
            return;
          }
          case "thread/resume":
            if (params.threadId === parent.id) {
              if (params.sandbox || params.permissions || params.approvalPolicy)
                return socket.terminate();
              reply({
                thread: { ...parent, canAcceptDirectInput: true },
                sandbox: {
                  type: "workspaceWrite",
                  writableRoots: [],
                  networkAccess: false,
                  excludeTmpdirEnvVar: false,
                  excludeSlashTmp: false,
                },
                approvalPolicy: "on-request",
                approvalsReviewer: "user",
              });
              return;
            }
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
            if (params.threadId === "queue-source") {
              reply({ data: [round("live", "inProgress")] });
              return;
            }
            if (
              params.threadId === parent.id &&
              params.itemsView === "notLoaded"
            ) {
              reply(
                params.cursor === "more-turns"
                  ? {
                      data: [round("early"), round("bad-range"), round("lost")],
                    }
                  : {
                      data: [round("last"), round("busy", "inProgress")],
                      nextCursor: "more-turns",
                    },
              );
              return;
            }
            if (params.threadId === parent.id) {
              reply({ data: [round("permission-turn")] });
              return;
            }
            if (params.threadId.startsWith("branch-")) {
              reply({
                data:
                  params.threadId === "branch-early"
                    ? [round("early")]
                    : [round("last"), round("early")],
              });
              return;
            }
            if (
              params.threadId === "new" &&
              socket === freshSocket &&
              firstTurns === 1
            ) {
              reply({
                data: [{ id: "first-turn", status: "completed", items: [] }],
              });
              return;
            }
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
    if (focusCalls.join(",") !== "one,two" || !unsubscribed.includes("focus-a"))
      throw Error("连续发送次数或空闲会话释放异常");
    if (muxPeers.size !== 1 || offsets.join(",") !== "0,1048576,1048576")
      throw Error("聊天与分块下载未共用连接，或断线后错误重放了分块");
    if (!unsubscribed.includes("mux-b")) throw Error("会话订阅未释放");
    if (created !== 1 || lost !== 1 || firstTurns !== 1)
      throw Error("Codex 创建或首条发送次数异常");
    if (
      edits.join(",") !==
      "thread/name/set,thread/name/set,thread/archive,thread/unarchive"
    )
      throw Error("会话管理写入次数异常");
    if (queueWrites.join(",") !== "second,delete-1,lost")
      throw Error("队列写入次数或顺序异常");
    if (forks.join(",") !== "all,early,bad-range,lost")
      throw Error("分支范围或创建次数异常");
    if (permissionTurns !== 1 || permissionCreates !== 1)
      throw Error("权限预设发送次数异常");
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
