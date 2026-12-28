import { realpathSync, statSync, lstatSync, readFileSync, writeFileSync } from "node:fs";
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
        id:x.id, current:x.currentValue||"",
        values:options(x.options).filter(v => x.id !== "mode" || modes.has(v.value))
    })).filter(x => x.values.length);
}

class Acp {
    pending = new Map();
    seq = 0;
    constructor(root, onMessage, onExit, binary) {
        this.proc = spawn(binary, ["acp","--process-per-session","--disable-telemetry"], {cwd:root, stdio:["pipe","pipe","ignore"]});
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


// AGY adapter for the message subset consumed by the existing Android repository.
// Do not expose a generic ACP, terminal, file read or configuration tunnel.
import {readdirSync,renameSync} from "node:fs";
import {join,sep,isAbsolute} from "node:path";
const now=()=>Math.floor(Date.now()/1000);
function check(ok,msg){if(!ok)throw Error(msg)}
function page(rows,p){
    const offset=Number(p.cursor||0), size=Math.min(100,Number(p.limit||50));
    check(Number.isSafeInteger(offset)&&offset>=0&&Number.isSafeInteger(size)&&size>0,"无效分页");
    return {data:rows.slice(offset,offset+size),nextCursor:offset+size<rows.length?String(offset+size):null};
}
function turnView(t){
    return {id:t.id,status:t.status,error:t.error,itemsView:"summary",items:t.items};
}
function inputParts(input){
    check(Array.isArray(input)&&input.length,"消息不能为空");
    return input.map(x=>{
        if(x.type==="text" && typeof x.text==="string")return {type:"text",text:x.text};
        const m=/^data:(image\/(?:png|jpe?g|webp|gif)|audio\/(?:mpeg|wav|mp4|ogg));base64,([a-zA-Z0-9+/]+=*)$/.exec(x.url||"");
        check(m && ["image","audio"].includes(x.type) && m[1].startsWith(x.type+"/") && m[2].length<=27962028,"AGY 只支持文字和有效的内嵌图片或音频");
        return {type:x.type,mimeType:m[1],data:m[2]};
    });
}
function patch(c){
    // ACP provides old/new text. Show a unified replacement hunk without reading host files.
    const a=(c.oldText||"").split("\n"),b=(c.newText||"").split("\n");
    if(!c.oldText)a.length=0;
    if(!c.newText)b.length=0;
    return {path:c.path,kind:{type:c.oldText==null?"add":"update"},
        diff:cut(["@@ -"+(a.length?1:0)+","+a.length+" +"+(b.length?1:0)+","+b.length+" @@",
            ...a.map(x=>"-"+x),...b.map(x=>"+"+x)].join("\n"),160000)};
}
export class Bridge {
    sessions=new Map();
    peers=new Set();
    pending=new Map();
    loading=new Map();
    closing=new Map();
    receipts=new Map();
    constructor(dir,roots,binary=homedir()+"/.local/bin/agy"){
        this.dir=dir;
        this.roots=roots.map(x=>realpathSync(x));
        check(this.roots.length && this.roots.every(x=>statSync(x).isDirectory()&&x!=="/"&&x!==homedir()),"请配置可信项目根目录");
        this.prefFile=join(dir,"preferences.json");
        try{this.prefs=JSON.parse(readFileSync(privatePath(this.prefFile),"utf8"))}
        catch(e){if(e.code!=="ENOENT")throw e;this.prefs={threads:{}}}
        this.acp=new Acp(dir,m=>this.event(m),()=>{
            for(const ws of this.peers)ws.close(1011,"AGY stopped");
        },binary);
    }
    async init(){
        const r=await this.acp.call("initialize",{protocolVersion:1,clientCapabilities:{},clientInfo:{name:"Android AGY",version:"2"}});
        check(r.protocolVersion===1&&r.agentCapabilities?.sessionCapabilities?.list,"AGY 不支持会话列表，请升级");
        this.caps=r.agentCapabilities;
        await this.index();
        this.reaper=setInterval(()=>this.releaseIdle(),60000);
        this.reaper.unref();
        this.acp.proc.once("exit",()=>clearInterval(this.reaper));
    }
    releaseIdle(time=Date.now()){
        const jobs=[];
        for(const [id,s] of this.sessions){
            if(!s.ready||s.active||s.requests.size||s.busy||this.closing.has(id)||
                [...this.peers].some(ws=>ws.data.subscribed.has(id))){
                s.idleSince=null;continue;
            }
            s.idleSince??=time;
            if(time-s.idleSince<15*60000)continue;
            const job=this.acp.call("session/close",{sessionId:id}).then(()=>{
                this.catalog.set(id,{id,cwd:s.cwd,title:s.title,at:s.at});
                this.sessions.delete(id);
            }).catch(()=>{s.idleSince=null}).finally(()=>this.closing.delete(id));
            this.closing.set(id,job);
            jobs.push(job);
        }
        return Promise.all(jobs);
    }
    cwd(path){
        check(typeof path==="string" && isAbsolute(path),"请输入 Mac 上的完整项目路径");
        const real=realpathSync(path);
        check(this.roots.some(root=>real.startsWith(root+sep))&&statSync(real).isDirectory(),"项目不在已授权目录内");
        return real;
    }
    directories(){
        const dirs=new Set();
        for(const root of this.roots)for(const entry of readdirSync(root,{withFileTypes:true})){
            if(entry.isDirectory()&&!entry.name.startsWith("."))dirs.add(this.cwd(join(root,entry.name)));
        }
        return [...dirs].sort();
    }
    async index(){
        if(this.indexJob)return this.indexJob;
        this.indexJob=(async()=>{
            const entries=new Map(),seen=new Set();
            let cursor;
            do{
                const r=await this.acp.call("session/list",{cursor});
                for(const v of r.sessions||[]){
                    if(!v.sessionId||!v.cwd)continue;
                    let cwd;
                    try{cwd=this.cwd(v.cwd)}catch{continue}
                    const at=Math.floor(Date.parse(v.updatedAt)/1000)||0;
                    entries.set(v.sessionId,{id:v.sessionId,cwd,title:cut(v.title,150),at});
                }
                cursor=r.nextCursor;
                if(cursor)check(!seen.has(cursor),"AGY 列表游标重复");
                seen.add(cursor);
            }while(cursor);
            this.catalog=entries;this.refreshed=Date.now();
        })();
        try{await this.indexJob}finally{this.indexJob=null}
    }
    summary(s){
        const flags=s.requests?.size?["waitingOnApproval"]:[];
        return {id:s.id,sessionId:s.id,preview:s.title||"",name:s.title,cwd:s.cwd,createdAt:s.created||s.at,
            updatedAt:s.at,recencyAt:s.at,historyMode:"paginated",source:"cli",modelProvider:"agy",
            status:s.active?{type:"active",activeFlags:flags}:{type:s.failed?"systemError":s.ready?"idle":"notLoaded"}};
    }
    send(ws,m){
        if(ws.readyState===1 && ws.send(JSON.stringify(m))===0)ws.close(1013,"reconnect");
    }
    emit(s,method,params){
        if(!s.ready)return;
        for(const ws of this.peers)if(ws.data.subscribed.has(s.id))
            this.send(ws,{method,params:{threadId:s.id,...params}});
    }
    status(s){this.emit(s,"thread/status/changed",{status:this.summary(s).status})}
    save(){
        const tmp=this.prefFile+"."+uid();
        writeFileSync(tmp,JSON.stringify(this.prefs),{mode:0o600,flag:"wx"});
        renameSync(tmp,this.prefFile);
    }
    opts(s){return {choices:s.choices,remembered:this.prefs.threads[s.id]||"",defaultMode:this.prefs.mode||""}}
    async choose(s,key,value){
        check(s.choices.some(x=>x.id===key&&x.values.some(v=>v.value===value)),"当前 AGY 会话不支持所选配置");
        const r=await this.acp.call("session/set_config_option",{sessionId:s.id,configId:key,value});
        s.choices=config(r.configOptions);
        check(s.choices.some(x=>x.id===key&&x.current===value),"AGY 未确认此设置，请刷新");
    }
    async open(id,cwd,fork=false){
        if(id&&this.closing.has(id))await this.closing.get(id);
        if(id&&!fork){
            if(this.loading.has(id))return this.loading.get(id);
            if(this.sessions.has(id)){
                const live=this.sessions.get(id);
                live.idleSince=null;
                return live;
            }
            if(!this.catalog.has(id)){
                await this.index();
                if(this.loading.has(id)||this.sessions.has(id))return this.open(id,cwd);
            }
        }
        const meta=id?(this.sessions.get(id)||this.catalog.get(id)):null;
        check(!id||meta,"找不到该授权项目中的 CLI 会话");
        const path=this.cwd(meta?.cwd||cwd);
        const s={id,cwd:path,at:meta?.at||now(),title:meta?.title||"",turns:[],requests:new Map(),choices:[],ready:false};
        const loading=!!id&&!fork;
        if(loading)this.sessions.set(id,s);
        const job=(async()=>{
            try{
                const r=await this.acp.call(fork?"session/fork":loading?"session/load":"session/new",
                    {sessionId:id||undefined,cwd:path,mcpServers:[]});
                if(!loading)s.id=r.sessionId;
                check(s.id&&(!loading||!r.sessionId||r.sessionId===id),"AGY 返回了其他会话");
                s.choices=config(r.configOptions);
                const mode=loading?this.prefs.threads[s.id]:this.prefs.mode;
                if(mode&&s.choices.find(x=>x.id==="mode")?.current!==mode)await this.choose(s,"mode",mode);
                if(s.replay)s.replay.status="completed";
                s.replay=null;s.ready=true;
                this.sessions.set(s.id,s);
                return s;
            }catch(e){
                if(loading)this.sessions.delete(id);
                throw e;
            }finally{if(loading)this.loading.delete(id)}
        })();
        if(loading)this.loading.set(id,job);
        return job;
    }
    add(s,t,item,active=false){
        const prev=t.items.findIndex(x=>x.id===item.id);
        if(prev<0)t.items.push(item);else t.items[prev]=item;
        this.emit(s,active?"item/started":"item/completed",{turnId:t.id,item});
    }
    finishText(s,t){
        if(t.text){this.add(s,t,t.text);t.text=null}
    }
    event({id,method,params:p}){
        const s=this.sessions.get(p?.sessionId);
        if(id!=null){
            if(method!=="session/request_permission"){
                this.acp.write({id,error:{code:-32601,message:"Unsupported client request"}});return;
            }
            const c=p.toolCall||{}, choices={};
            for(const o of p.options||[]){
                if(o.kind==="allow_once")choices.accept=o.optionId;
                if(o.kind==="reject_once")choices.decline=o.optionId;
            }
            if(!s?.active||s.cancelling||!Object.keys(choices).length){
                this.acp.write({id,result:{outcome:{outcome:"cancelled"}}});return;
            }
            const key="agy-"+uid();
            const msg={id:key,method:"item/commandExecution/requestApproval",params:{
                threadId:s.id,turnId:s.active.id,itemId:c.toolCallId||key,cwd:s.cwd,
                reason:"AGY · "+(c.title||"工具请求"),command:cut(JSON.stringify(c.rawInput??c.locations??{},null,2),20000),
                availableDecisions:[...Object.keys(choices),"cancel"]}};
            this.pending.set(key,{s,id,choices,msg});s.requests.set(key,msg);
            for(const peer of this.peers)if(peer.data.subscribed.has(s.id))this.send(peer,msg);
            this.status(s);return;
        }
        if(!s||method!=="session/update")return;
        const u=p.update||{}, k=u.sessionUpdate;
        if(k==="session_info_update"&&u.title){
            s.title=cut(u.title,150);this.emit(s,"thread/name/updated",{threadName:s.title});return;
        }
        if(k==="config_option_update"){s.choices=config(u.configOptions);return}
        if(k==="current_mode_update"){
            const c=s.choices.find(x=>x.id==="mode");if(c)c.current=u.currentModeId;return;
        }
        if(!s.ready&&(!s.replay||k==="user_message_chunk"&&s.replay.items.at(-1)?.type!=="userMessage")){
            if(s.replay)s.replay.status="completed";
            s.replay={id:uid(),status:"inProgress",items:[]};s.turns.push(s.replay);
        }
        const t=s.active||s.replay;
        if(!t)return;
        if(k==="user_message_chunk"&&!s.ready){
            const a=t.items.at(-1);
            const part=u.content?.type==="text"?{type:"text",text:u.content.text}:{type:"text",text:"[历史附件]"};
            if(a?.type==="userMessage")a.content.push(part);
            else t.items.push({id:uid(),type:"userMessage",content:[part]});
        }else if(k==="agent_message_chunk"){
            const delta=u.content?.text||"[非文本内容]";
            if(!t.text){
                t.text={type:"agentMessage",id:uid(),text:""};
                this.add(s,t,t.text,true);
            }
            t.text.text+=delta;
            this.emit(s,"item/agentMessage/delta",{turnId:t.id,itemId:t.text.id,delta});
        }else if(k==="tool_call"||k==="tool_call_update"){
            this.finishText(s,t);
            const key=u.toolCallId||uid(), old=t.items.find(x=>x.id===key);
            const status=({completed:"completed",failed:"failed"})[u.status]||"inProgress";
            const output=(u.content||[]).map(c=>c.content?.text).filter(Boolean).join("\n");
            this.add(s,t,{type:"dynamicToolCall",id:key,tool:u.title||old?.tool||"AGY",status,
                namespace:"AGY",contentItems:output?[{type:"inputText",text:cut(output,30000)}]:old?.contentItems||[]},status==="inProgress");
            const changes=(u.content||[]).filter(c=>c.type==="diff"&&c.path).map(patch);
            const prev=t.items.find(x=>x.id===key+"-diff");
            if(changes.length||prev)this.add(s,t,{type:"fileChange",id:key+"-diff",status,
                changes:changes.length?changes:prev.changes},status==="inProgress");
        }else if(k==="plan"){
            this.emit(s,"turn/plan/updated",{turnId:t.id,plan:(u.entries||[]).map(e=>({step:e.content,
                status:e.status==="in_progress"?"inProgress":e.status==="completed"?"completed":"pending"}))});
        }
    }
    resolve(key,decision){
        const r=this.pending.get(key);
        if(!r)return;
        const {s,id,choices}=r;
        const opt=choices[decision];
        this.acp.write({id,result:{outcome:typeof opt==="string"?{outcome:"selected",optionId:opt}:{outcome:"cancelled"}}});
        this.pending.delete(key);s.requests.delete(key);
        this.emit(s,"serverRequest/resolved",{requestId:key});this.status(s);
    }
    submit(s,p,steer){
        check(!s.busy && !s.cancelling,"正在切换配置或取消任务");
        const clientId=p.clientUserMessageId;
        check(typeof clientId==="string"&&clientId,"缺少消息 ID");
        const key=JSON.stringify([s.id,clientId]);
        if(this.receipts.has(key))return this.receipts.get(key);
        check(steer?s.active&&p.expectedTurnId===s.active.id:!s.active,"回合状态已变化，请重新打开会话");
        const prompt=inputParts(p.input);
        if(!steer){
            s.active={id:uid(),status:"inProgress",items:[],jobs:0};
            s.turns.push(s.active);s.failed=false;
            this.emit(s,"turn/started",{turn:turnView(s.active)});
        }
        const t=s.active;t.jobs++;s.at=now();
        if(!s.title)s.title=cut(prompt.find(x=>x.type==="text")?.text,80)||"新会话";
        this.finishText(s,t);
        this.add(s,t,{id:uid(),type:"userMessage",clientId,content:p.input});
        this.status(s);
        const result=steer?{turnId:t.id}:{turn:{id:t.id,status:t.status,items:[]}};
        this.receipts.set(key,result);
        if(this.receipts.size>4000)this.receipts.delete(this.receipts.keys().next().value);
        this.acp.call("session/prompt",{sessionId:s.id,prompt}).then(r=>{
            if(r.stopReason==="cancelled")t.cancelled=true;
            else if(r.stopReason&&r.stopReason!=="end_turn")t.error={message:"AGY · "+r.stopReason};
        }).catch(e=>{t.error={message:e.message}}).finally(()=>{
            if(--t.jobs||s.active!==t)return;
            this.finishText(s,t);
            for(const key of s.requests.keys())this.resolve(key,"cancel");
            s.active=null;s.at=now();s.cancelling=false;
            t.status=t.cancelled?"interrupted":t.error?"failed":"completed";
            s.failed=t.status==="failed";
            this.emit(s,"turn/completed",{turn:{id:t.id,status:t.status,error:t.error,items:[]}});
            this.status(s);
        });
        return result;
    }

    async rpc(ws,m,p){
        if(m==="initialize"){
            ws.data.hello=true;
            return {userAgent:"agy-bridge/2",platformFamily:"unix",platformOs:"macos",codexHome:"",agyBridge:2};
        }
        check(ws.data.hello,"需要初始化");
        if(m==="initialized")return {};
        if(m==="agy/projects")return {directories:this.directories(), defaultMode:this.prefs.mode||""};
        if(m==="thread/list"){
            if(p.archived||p.ancestorThreadId)return {data:[]};
            if(!p.cursor&&Date.now()-this.refreshed>5000)await this.index();
            const rows=[...new Map([...this.catalog,...this.sessions]).values()]
                .filter(s=>!p.includedThreadIds||p.includedThreadIds.includes(s.id))
                .filter(s=>!p.cwd||p.cwd===s.cwd)
                .filter(s=>!p.searchTerm||(s.title+" "+s.cwd).toLowerCase().includes(p.searchTerm.toLowerCase()))
                .sort((a,b)=>b.at-a.at||a.id.localeCompare(b.id));
            return page(rows.map(x=>this.summary(x)),p);
        }
        if(m==="thread/loaded/list")return page([...this.sessions.keys()],p);
        if(m==="model/list"||m==="skills/list"||m==="thread/backgroundTerminals/list"||m==="thread/queue/list")return {data:[]};
        if(m==="thread/goal/get")return {goal:null};
        if(m==="account/read")return {account:null};
        if(m==="thread/unsubscribe"){
            const s=this.sessions.get(p.threadId);
            if(!s?.active)ws.data.subscribed.delete(p.threadId);
            return {status:"unsubscribed"};
        }
        if(m==="thread/read"){
            const s=this.sessions.get(p.threadId)||this.catalog.get(p.threadId);
            check(s,"会话不可用");return {thread:this.summary(s)};
        }
        if(["thread/start","thread/resume","thread/fork"].includes(m)){
            const isNew=m==="thread/start", fork=m==="thread/fork";
            check(isNew||p.threadId,"缺少会话 ID");
            check(!fork||(!p.lastTurnId&&this.caps.sessionCapabilities.fork),"仅支持完整 AGY CLI 会话分叉");
            const source=fork?await this.open(p.threadId):null;
            check(!source?.active,"请等本轮结束后再分叉");
            const s=await this.open(isNew?null:p.threadId,p.cwd,fork);
            if(source&&!s.turns.length)s.turns=structuredClone(source.turns.filter(t=>t.status!=="inProgress"));
            ws.data.subscribed.add(s.id);
            const result={thread:this.summary(s),cwd:s.cwd,modelProvider:"agy",
                model:s.choices.find(x=>x.id==="model")?.current,reasoningEffort:s.choices.find(x=>x.id==="thought_level")?.current};
            if(m==="thread/resume"){
                result.initialTurnsPage=page([...s.turns].reverse().map(turnView),p.initialTurnsPage||{});
                for(const msg of s.requests.values())this.send(ws,msg);
            }
            return result;
        }
        if(m==="thread/turns/list"||m==="thread/items/list"){
            check(p.threadId,"缺少会话 ID");
            const s=await this.open(p.threadId);
            if(m==="thread/turns/list")return page([...s.turns].reverse().map(turnView),p);
            const t=s.turns.find(x=>x.id===p.turnId);
            check(t,"未找到回合");return page(t.items.map(item=>({turnId:t.id,item})),p);
        }
        const s=this.sessions.get(p.threadId);
        check(s?.ready && ws.data.subscribed.has(s.id),"请重新打开 AGY 会话");
        if(m==="agy/options")return this.opts(s);
        if(m==="agy/configure"){
            check(!s.active&&!s.busy,"请等待任务完成后再切换");
            s.busy=true;
            try{
                if(p.key==="mode" && p.value===""){
                    delete this.prefs.threads[s.id];
                    if(p.setDefault)delete this.prefs.mode;
                    this.save();
                }else{
                    await this.choose(s,p.key,p.value);
                    if(p.key==="mode"){
                        if(p.remember)this.prefs.threads[s.id]=p.value;
                        else delete this.prefs.threads[s.id];
                        if(p.setDefault)this.prefs.mode=p.value;
                        this.save();
                    }
                }
                return this.opts(s);
            }finally{s.busy=false}
        }
        if(m==="turn/start"||m==="turn/steer"){
            this.cwd(s.cwd);
            return this.submit(s,p,m==="turn/steer");
        }
        if(m==="turn/interrupt"){
            check(s.active&&s.active.id===p.turnId,"回合已结束");
            s.cancelling=true;
            this.acp.write({method:"session/cancel",params:{sessionId:s.id}});
            for(const key of s.requests.keys())this.resolve(key,"cancel");
            return {};
        }
        throw Error("AGY 不支持该操作");
    }
    async message(ws,raw){
        let q;
        try{
            q=JSON.parse(raw);
            check(q&&typeof q==="object","无效消息");
            if(!q.method){
                const req=this.pending.get(q.id);
                if(req&&ws.data.subscribed.has(req.s.id)&&q.result)this.resolve(q.id,q.result.decision);
                return;
            }
            const result=await this.rpc(ws,q.method,q.params||{});
            if(q.id!=null)this.send(ws,{id:q.id,result});
        }catch(e){
            if(q?.id!=null)this.send(ws,{id:q.id,error:{code:-32010,message:cut(e.message,350)}});
            else ws.close(1003,"invalid message");
        }
    }
}

export function serve(bridge,host,port,token,tls){
    return Bun.serve({hostname:host,port,tls,development:false,maxRequestBodySize:1024,
        fetch(req,server){
            const key=Buffer.from(req.headers.get("authorization")||"");
            const expected=Buffer.from("Bearer "+token);
            if(req.method!=="GET"||new URL(req.url).pathname!=="/"||req.headers.has("origin")||
                key.length!==expected.length||!timingSafeEqual(key,expected))return new Response("Unauthorized",{status:401});
            if(bridge.peers.size>=12)return new Response("Busy",{status:503});
            if(!server.upgrade(req,{data:{subscribed:new Set()}}))return new Response("Upgrade required",{status:400});
        },
        websocket:{
            maxPayloadLength:42*1024*1024,idleTimeout:90,backpressureLimit:60*1024*1024,closeOnBackpressureLimit:true,
            open(ws){bridge.peers.add(ws)},
            close(ws){bridge.peers.delete(ws)},
            message(ws,raw){bridge.message(ws,raw)}
        }
    });
}

function privatePath(file,dir=false){
    const stat=lstatSync(file);
    check(stat.uid===process.getuid()&&!(stat.mode&0o077)&&(dir?stat.isDirectory():stat.isFile()),"请检查本机文件权限 "+file);
    return file;
}
if(import.meta.main){
    process.umask(0o077);
    const dir=privatePath(import.meta.dir,true),base=privatePath(join(dir,".."),true);
    const token=readFileSync(privatePath(join(dir,"access-token")),"utf8").trim();
    check(/^[a-f0-9]{64}$/.test(token),"令牌无效");
    const roots=JSON.parse(readFileSync(privatePath(join(dir,"roots.json")),"utf8"));
    const bridge=new Bridge(dir,roots);
    const exit=()=>{bridge.acp.proc.kill();process.exit(0)};
    for(const sig of ["SIGINT","SIGTERM","SIGHUP"])process.once(sig,exit);
    try{
        await bridge.init();
        const tls={key:readFileSync(privatePath(join(base,"tls.key"))),cert:readFileSync(join(base,"tls.pem"))};
        const server=serve(bridge,"10.130.0.141",8392,token,tls);
        console.log("AGY 已就绪 · wss://10.130.0.141:8392");
        bridge.acp.proc.once("exit",()=>{server.stop(true);process.exitCode=1});
        if(bridge.acp.dead)throw Error("AGY 已退出");
    }catch(e){bridge.acp.proc.kill();console.error(e.message);process.exit(1)}
}
