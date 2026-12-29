import { Desktop,installedVersion,running } from "./desktop";
import { desktopHome, shared } from "./config";
import { accessSync, constants, lstatSync,readlinkSync } from "node:fs";
try {
    const path=readlinkSync(shared+"/server.sock"),s=lstatSync(path);
    if(!s.isSocket()||s.uid!==process.getuid!()||s.mode&0o077)throw Error();
    console.log("Codex · 已发现本机私有套接字");
} catch {console.log("Codex · 共享实例不可用，请检查原服务")}
try {
    const {projects,threads}=new Desktop().catalog();
    console.log("AGY 桌面",installedVersion(),running()?"在线":"离线","· 桌面索引 ·",projects.length,"个项目 ·",threads.length,"条会话");
} catch {console.log("AGY · 桌面数据或版本不兼容，已暂停读取")}

const agentapi=desktopHome+"/antigravity/bin/agentapi";
try {
    accessSync(agentapi,constants.X_OK);
    console.log("AGY · 可执行",agentapi,"· --as-user 仅供桌面 Sidecar 使用");
} catch { console.log("AGY · 未找到可执行的桌面 agentapi",agentapi) }
