// Mac-side AGY adapter. One fixed workspace and one foreground conversation.
// Only normalized UI operations cross WSS. The phone never gets generic ACP access.
import { realpathSync, statSync, lstatSync, readFileSync, mkdirSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { randomBytes, timingSafeEqual, createHash } from "node:crypto";
import { spawn } from "node:child_process";
import { createInterface } from "node:readline";

const cut = (s,n=4000) => typeof s !== "string" ? "" : s.length > n ? s.slice(0,n)+"…（已截断）" : s;
const uid = () => randomBytes(16).toString("hex");
const supported = new Set(["mode","model","thought_level"]);
const modes = new Set(["default","plan","auto","accept-edits"]);
const options = list => (list || []).flatMap(x => Array.isArray(x.options) ? options(x.options)
    : typeof x.value === "string" ? [{value:x.value,name:cut(x.name,120)||x.value}] : []);

export function config(list) {
    return (list || []).filter(x => supported.has(x.id)).map(x => ({
        id:x.id, current:x.currentValue,
        values:options(x.options).filter(v => x.id !== "mode" || modes.has(v.value))
    })).filter(x => x.values.length);
}

class Acp {
    pending = new Map();
    seq = 0;
    constructor(root, onMessage, onExit, binary) {
        this.proc = spawn(binary, ["acp","--disable-telemetry"], {cwd:root, stdio:["pipe","pipe","ignore"]});
        const stop = () => {
            if (this.dead) return;
            this.dead = true;
            for (const job of this.pending.values()) job.reject(Error("AGY 已退出，请重新启动桥接"));
            this.pending.clear();
            onExit();
        };
        this.proc.once("error",stop);
        this.proc.once("exit",stop);
        this.proc.stdin.on("error",stop);
        createInterface({input:this.proc.stdout}).on("line", line => {
            try {
                const m=JSON.parse(line);
                if (m.method) { onMessage(m); return; }
                const job=this.pending.get(m.id);
                if (!job) return;
                this.pending.delete(m.id);
                if (m.error) job.reject(Error(m.error.code === -32000 ? "请在 Mac 终端登录 agy 后重新启动桥接"
                    : "AGY 请求失败 ("+m.error.code+") "+cut(m.error.message,220)));
                else job.resolve(m.result);
            } catch { this.proc.kill(); stop(); }
        });
    }
    write(msg) {
        if (this.dead) throw Error("AGY 已退出");
        this.proc.stdin.write(JSON.stringify({jsonrpc:"2.0",...msg})+"\n");
    }
    call(method,params) {
        const id=++this.seq;
        return new Promise((resolve,reject)=>{
            if (this.dead) return reject(Error("AGY 已退出"));
            const timer=method==="session/prompt" ? null : setTimeout(()=>{
                this.pending.delete(id);
                reject(Error("AGY 响应超时，请重启桥接核对状态"));
                this.proc.kill();
            },60000);
            this.pending.set(id,{resolve:r=>{clearTimeout(timer);resolve(r)},reject:e=>{clearTimeout(timer);reject(e)}});
            this.write({id,method,params});
        });
    }
}

export class Project {
    history=new Map();
    local=new Map();
    requests=new Map();
    state={protocol:1,session:"",items:[],choices:[],sessions:[],running:false,busy:false,error:"",receipt:"",stopped:false};
    constructor(root, publish, binary=homedir()+"/.local/bin/agy") {
        this.root=root;
        this.state.cwd=root;
        this.publish=publish;
        this.acp=new Acp(root,m=>this.event(m),()=>{
            this.state.running=false;
            this.state.stopped=true;
            this.state.error="AGY 已退出，请在 Mac 重新启动桥接";
            this.requests.clear();
            this.flush();
        },binary);
    }
    async init(){
        const info=await this.acp.call("initialize",{protocolVersion:1,clientCapabilities:{},
            clientInfo:{name:"Android AGY bridge",version:"1.0"}});
        if(info.protocolVersion!==1) throw Error("需要 ACP v1");
        await this.refresh();
    }
    async refresh(){
        const list=new Map(), seen=new Set();
        let cursor;
        do {
            const page=await this.acp.call("session/list",{cwd:this.root,cursor});
            for(const s of page.sessions||[]){
                if(!s.sessionId || !s.cwd) continue;
                try {if(realpathSync(s.cwd)!==this.root) continue;} catch {continue;}
                list.set(s.sessionId,{id:s.sessionId,title:cut(s.title,100)||"未命名会话",updated:cut(s.updatedAt,19)});
                if(list.size>=100) break;
            }
            cursor=page.nextCursor;
            if(seen.has(cursor)) break;
            seen.add(cursor);
        }while(cursor && list.size<100);
        for(const [id,s] of this.local) if(!list.has(id))list.set(id,s);
        this.history=list;
        this.state.sessions=[...list.values()].sort((a,b)=>b.updated.localeCompare(a.updated)).slice(0,100);
    }
    snapshot(){
        return JSON.stringify({...this.state,permissions:[...this.requests.values()].map(r=>r.view)});
    }
    flush(){
        clearTimeout(this.timer); this.timer=null;
        this.publish(this.snapshot());
    }
    changed(){
        if(!this.loading && !this.timer) this.timer=setTimeout(()=>this.flush(),110);
    }
    append(role,text,key="",chunk=false){
        if(!text) return;
        const items=this.state.items;
        const prior=key ? items.find(x=>x.id===key) : chunk && items.at(-1)?.role===role ? items.at(-1) : null;
        if(chunk){
            if(prior && prior.text.length<32000){
                const part=text.slice(0,32000-prior.text.length);
                prior.text+=part;
                text=text.slice(part.length);
            }
            while(text){
                items.push({role,text:text.slice(0,32000),id:uid()});
                text=text.slice(32000);
            }
        }else if(prior) prior.text=cut(text,32000);
        else items.push({role,text:cut(text,32000),id:key||uid()});
        let size=0;
        for(let i=items.length-1;i>=0;i--){
            size+=items[i].text.length;
            if(size>150000 || items.length-i>200) {items.splice(0,i+1);this.state.truncated=true;break;}
        }
        this.changed();
    }
    event({id,method,params:p}){
        const s=this.state;
        if(id!=null){
            if(method!=="session/request_permission"){
                this.acp.write({id,error:{code:-32601,message:"Unsupported client request"}});return;
            }
            const call=p.toolCall||{};
            const choices=(p.options||[]).filter(o=>typeof o.optionId==="string" &&
                ["allow_once","reject_once","allow_always","reject_always"].includes(o.kind));
            if(p.sessionId!==s.session || !s.running || !choices.length){
                this.acp.write({id,result:{outcome:{outcome:"cancelled"}}});return;
            }
            const key=uid();
            this.requests.set(key,{id,view:{key,title:cut(call.title)||"工具请求",
                detail:cut(JSON.stringify(call.rawInput??call.locations??{},null,2),12000),
                options:choices.map(o=>({id:o.optionId,kind:o.kind,name:cut(o.name,150)}))}});
            this.flush();return;
        }
        if(method!=="session/update" || !(this.loading ? p.sessionId===this.loading : p.sessionId===s.session))return;
        const u=p.update||{}, t=u.sessionUpdate;
        if(t==="config_option_update") s.choices=config(u.configOptions);
        if(t==="current_mode_update"){
            const c=s.choices.find(x=>x.id==="mode");if(c)c.current=u.currentModeId;
        }
        if(t==="agent_message_chunk" || t==="user_message_chunk"){
            if(t==="user_message_chunk" && !this.loading)return;
            this.append(t==="agent_message_chunk"?"agent":"user",u.content?.text||"[非文本内容]", "",true);
        }
        if(t==="tool_call" || t==="tool_call_update"){
            const key="tool:"+u.toolCallId;
            const prior=s.items.find(x=>x.id===key)?.text;
            const old=prior?.split("\n")[0].split(" · ")[0];
            const title=cut(u.title,250)||old||"工具";
            const detail=(u.content||[]).map(c=>c.type==="diff" ? "修改 "+c.path : c.content?.text).filter(Boolean).join("\n");
            const body=detail||prior?.split("\n").slice(1).join("\n");
            this.append("tool",title+" · "+(u.status||"running")+(body?"\n"+cut(body,2000):""),key);
        }
        if(t==="plan") this.append("tool",(u.entries||[]).map(e=>e.status+" · "+e.content).join("\n"),"plan");
        this.changed();
    }
    async action(a){
        const s=this.state, sessionId=s.session;
        if(s.stopped || s.busy || a.session!==sessionId) throw Error("会话状态已变化，请刷新后重试");
        s.error="";
        if(a.op==="permission"){
            const req=this.requests.get(a.key);
            if(!req || !req.view.options.some(o=>o.id===a.value))throw Error("审批已失效");
            this.acp.write({id:req.id,result:{outcome:{outcome:"selected",optionId:a.value}}});
            this.requests.delete(a.key);this.flush();return;
        }
        if(a.op==="cancel" && s.running){
            this.acp.write({method:"session/cancel",params:{sessionId}});
            for(const req of this.requests.values()) this.acp.write({id:req.id,result:{outcome:{outcome:"cancelled"}}});
            this.requests.clear();this.flush();return;
        }
        if(s.running) throw Error("请先等待当前回合结束");
        if(a.op==="send"){
            if(!sessionId || typeof a.text!=="string" || !a.text.trim() || a.text.length>20000 ||
                typeof a.receipt!=="string" || !/^[a-f0-9-]{36}$/.test(a.receipt))throw Error("请检查会话或消息长度");
            if(s.receipt===a.receipt){this.flush();return;}
            s.running=true;s.receipt=a.receipt;
            const recent=this.local.get(sessionId);
            if(recent && recent.title==="新会话") recent.title=cut(a.text,70);
            this.append("user",a.text);this.flush();
            try{
                const r=await this.acp.call("session/prompt",{sessionId,prompt:[{type:"text",text:a.text}]});
                if(r.stopReason!=="end_turn") this.append("status","本轮结束 · "+r.stopReason);
            }finally{
                s.running=false;this.requests.clear();this.flush();
            }
            return;
        }
        s.busy=true;this.flush();
        try{
            if(a.op==="refresh") await this.refresh();
            else if(a.op==="new" || a.op==="load"){
                const load=a.op==="load";
                if(load && !this.history.has(a.id)) throw Error("只能打开当前目录下的 CLI 会话");
                if(load && a.id===sessionId)return;
                if(sessionId) await this.acp.call("session/close",{sessionId});
                Object.assign(s,{session:"",choices:[],items:[],receipt:"",truncated:false});
                this.loading=load?a.id:"";
                const r=await this.acp.call(load?"session/load":"session/new",
                    {cwd:this.root,mcpServers:[],sessionId:load?a.id:undefined});
                s.session=r.sessionId || a.id;
                if(!load){
                    const recent={id:s.session,title:"新会话",updated:new Date().toISOString().slice(0,19)};
                    this.local.set(s.session,recent);
                    this.history.set(s.session,recent);
                    s.sessions=[recent,...s.sessions].slice(0,100);
                }
                s.choices=config(r.configOptions);
            }else if(a.op==="choose" && sessionId){
                const choice=s.choices.find(x=>x.id===a.key);
                if(!choice?.values.some(v=>v.value===a.value)) throw Error("该选项不可用");
                const r=await this.acp.call("session/set_config_option",{sessionId,configId:a.key,value:a.value});
                s.choices=config(r.configOptions);
            }else throw Error("不支持该操作");
        }finally{this.loading="";s.busy=false;this.flush();}
    }
}

export function serve(project,host,port,token,tls){
    let peer;
    project.publish=msg=>{
        if(peer && peer.send(msg)===0)peer.close(1013,"reconnect");
    };
    return Bun.serve({
        hostname:host,port,tls,development:false,
        fetch(req,server){
            const key=Buffer.from(req.headers.get("authorization")||"");
            const expected=Buffer.from("Bearer "+token);
            if(req.method!=="GET" || new URL(req.url).pathname!=="/" || req.headers.has("origin") ||
                key.length!==expected.length || !timingSafeEqual(key,expected))
                return new Response("Unauthorized",{status:401});
            if(!server.upgrade(req))return new Response("Upgrade required",{status:400});
        },
        websocket:{
            maxPayloadLength:128*1024,idleTimeout:90,backpressureLimit:4*1024*1024,closeOnBackpressureLimit:true,
            open(ws){
                const previous=peer;
                peer=ws;previous?.close(4001,"new connection");
                ws.send(project.snapshot());
            },
            close(ws){if(peer===ws)peer=null;},
            message(ws,raw){
                if(ws!==peer)return;
                let a;
                try{a=JSON.parse(raw);}catch{ws.close(1003,"bad request");return;}
                project.action(a).catch(e=>{
                    project.state.error=cut(e.message,300)||"AGY 请求失败";project.flush();
                });
            }
        }
    });
}

function privatePath(file,dir=false){
    const stat=lstatSync(file);
    if(stat.uid!==process.getuid() || (stat.mode&0o077) || !(dir?stat.isDirectory():stat.isFile()))
        throw Error("请检查本机文件权限 "+file);
    return file;
}

if(import.meta.main){
    process.umask(0o077);
    const home=homedir(), dir=home+"/Library/CodexSharePilot";
    privatePath(dir,true);
    const root=realpathSync(process.argv[2]);
    if(!statSync(root).isDirectory() || [home,"/"].includes(root))throw Error("请选择具体、可信的项目目录");
    const file=dir+"/agy-"+createHash("sha256").update(root).digest("hex")+".token";
    try{writeFileSync(file,randomBytes(32).toString("hex"),{flag:"wx",mode:0o600});}
    catch(e){if(e.code!=="EEXIST")throw e;}
    const token=readFileSync(privatePath(file),"utf8");
    if(!/^[a-f0-9]{64}$/.test(token))throw Error("令牌无效");
    if(process.argv[3]==="copy"){
        const cp=spawn("/usr/bin/pbcopy",[],{stdio:["pipe","ignore","inherit"]});
        cp.stdin.end(token);
        cp.on("exit",code=>{if(!code)console.log("已复制此项目的 AGY 令牌。请通过可信方式传给手机，用完清空剪贴板。");process.exitCode=code||0});
    }else{
        const project=new Project(root,()=>{});
        const exit=()=>{project.acp.proc.kill();process.exit(0)};
        for(const sig of ["SIGINT","SIGTERM","SIGHUP"])process.once(sig,exit);
        try{
            await project.init();
            const tls={key:readFileSync(privatePath(dir+"/tls.key")),cert:readFileSync(dir+"/tls.pem")};
            const server=serve(project,"10.130.0.141",8392,token,tls);
            console.log("AGY 已就绪 · wss://10.130.0.141:8392\n项目",root,
                "\n保持窗口打开。按 Ctrl+C 停止服务，将中断未完成的任务。");
            project.acp.proc.once("exit",()=>{server.stop(true);process.exitCode=1});
            if(project.acp.dead)throw Error("AGY 已退出");
        }catch(e){project.acp.proc.kill();console.error(e.message);process.exit(1)}
    }
}
