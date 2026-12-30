import { createHash } from "node:crypto";
import { Database, constants } from "bun:sqlite";
import { pathToFileURL } from "node:url";
import { existsSync, renameSync, writeFileSync } from "node:fs";
import { randomUUID } from "node:crypto";
import { join } from "node:path";
import { desktopVersion, desktopPlist, desktopHome, stateDirectory } from "./config";
import { lstatSync, readFileSync, readdirSync } from "node:fs";
import { execFileSync } from "node:child_process";

export const version = desktopVersion;
export const home = desktopHome;
export function installedVersion() {
    return execFileSync("/usr/bin/plutil",["-extract","CFBundleShortVersionString","raw",
        desktopPlist],{encoding:"utf8",timeout:2000}).trim();
}
export function running() {
    // macOS pgrep hides ancestors by default. Antigravity launches the sidecar.
    try { execFileSync("/usr/bin/pgrep",["-a","-u",String(process.getuid!()),"-x","Antigravity"],{stdio:"ignore",timeout:1000});return true }
    catch { return false }
}
const decode=(bytes:Uint8Array)=>new TextDecoder("utf-8",{fatal:true}).decode(bytes);
export function read<T>(path:string, fn:(db:Database)=>T):T {
    const stat=lstatSync(path);
    if(!stat.isFile()||stat.uid!==process.getuid!())throw Error("数据库文件异常");
    const wal=existsSync(path+"-wal");
    const db=wal?new Database(path,{readonly:true}):
        new Database(pathToFileURL(path).href+"?immutable=1",constants.SQLITE_OPEN_READONLY|constants.SQLITE_OPEN_URI);
    try {
        db.exec("PRAGMA query_only=ON; PRAGMA busy_timeout=120");
        const result=fn(db);
        if(!wal && (existsSync(path+"-wal")||lstatSync(path).mtimeMs!==stat.mtimeMs))throw Error("桌面正在更新，请重试");
        return result;
    } finally { db.close() }
}

// Only the two matching public message fields in the tested 2.43.1 layout.
// Do not walk arbitrary submessages or forward a binary step.
function field(bytes:Uint8Array,key:number){
    let pos=0;
    function number(){
        let v=0;
        for(let n=0;n<10 && pos<bytes.length;n++){
            const b=bytes[pos++]; v+=(b&127)*2**(7*n);
            if(!(b&128))return v;
        }
        throw Error("invalid field");
    }
    while(pos<bytes.length){
        const k=number();
        switch(k%8){
            case 0:number();break;
            case 1:pos+=8;break;
            case 5:pos+=4;break;
            case 2:{
                const size=number(),start=pos;pos+=size;
                if(pos>bytes.length)throw Error("truncated");
                if(Math.floor(k/8)===key)return bytes.subarray(start,pos);
                break;
            }
            default:throw Error("unsupported wire type");
        }
    }
}
export function visibleText(payload:Uint8Array){
    try{
        const msg=field(payload,20);
        if(!msg)return "";
        const a=field(msg,1),b=field(msg,8);
        if(a&&b&&a.length<=512000&&decode(a)===decode(b))return decode(a);
    }catch{}
    return "";
}
type Project={ordinary:boolean,id:string,name:string,path:string,folders:string[]};
type Message={idx:number,role:"user"|"agent",text:string};
export function splitMessages(body:string, offsets:Uint8Array,role:Message["role"]):Message[]{
    if(!body||!offsets?.length)return [];
    const positions=JSON.parse(decode(offsets)),bytes=Buffer.from(body);
    return positions.map(([idx,start]:number[],i:number)=>{
        const end=positions[i+1]?.[1]??bytes.length;
        if(![idx,start,end].every(Number.isSafeInteger)||idx<0||start<0||end<start||end>bytes.length)throw Error("索引格式已变化");
        return {idx,role,text:decode(bytes.subarray(start,end)).replace(/\n$/,"")};
    });
}
export function turnsOf(messages:Message[],active:boolean){
    const turns:any[]=[];
    for(const m of messages.sort((x,y)=>x.idx-y.idx)){
        if(!m.text.trim())continue;
        if(!turns.length||m.role==="user")turns.push({id:"turn-"+m.idx,status:"completed",itemsView:"summary",items:[]});
        const id="step-"+m.idx;
        const text=m.text.length>512000?m.text.slice(0,512000)+"\n（超长内容已截断）":m.text;
        turns.at(-1).items.push(m.role==="user"?{id,type:"userMessage",content:[{type:"text",text,text_elements:[]}]}:
            {id,type:"agentMessage",text});
    }
    if(active&&turns.length)turns.at(-1).status="inProgress";
    return turns;
}
export class Desktop {
    constructor(readonly base=home, readonly getVersion=installedVersion, private state=stateDirectory){}
    get index(){return join(this.base,"antigravity/conversation_summaries.db")}
    private verifiedUntil=0;
    check(fresh=false){
        if(!fresh && Date.now()<this.verifiedUntil)return;
        this.verifiedUntil=0;
        if(this.getVersion()!==version)throw Error("AGY 版本尚未验证，同步已暂停");
        this.verifiedUntil=Date.now()+5000;
    }
    projects(){
        const items=new Map<string,Project>();
        const dir=join(this.base,"config/projects");
        for(const f of readdirSync(dir,{withFileTypes:true})){
            if(!f.isFile()||!f.name.endsWith(".json"))continue;
            const p=JSON.parse(readFileSync(join(dir,f.name),"utf8"));
            if(!p.id||typeof p.id!=="string")continue;
            const name=String(p.name||"未命名项目").replace(/[\/\\\r\n]/g,"／").slice(0,150);
            const folders=(p.projectResources?.resources||[]).flatMap((r:any)=>{
                try{const u=new URL(r.folderUri||r.gitFolder?.folderUri);return u.protocol==="file:"?[decodeURIComponent(u.pathname)]:[]}catch{return []}
            });
            items.set(p.id,{ordinary:!p.sidecar && folders.length>0,id:p.id,name,path:"agy://"+encodeURIComponent(p.id)+"/"+name,folders});
        }
        return items;
    }
    catalog(){
        this.check();
        const projects=this.projects();
        const rows=read(this.index,db=>{
            const has=(table:string,name:string)=>db.query<any,[]>("PRAGMA table_info("+table+")").all().some(c=>c.name===name);
            const extras=["preview","parent_conversation_id","agent_name","killed"]
                .filter(name=>has("conversation_summaries",name)).map(name=>","+name).join("");
            const archive=has("conversations_fts","archived")?
                ",conversation_id IN (SELECT conversation_id FROM conversations_fts WHERE archived=1) AS archived":"";
            return db.query<any,[]>(
                "SELECT conversation_id,project_id,title,last_modified_time,not_fully_idle,status,step_count,nesting_depth"+extras+archive+
                " FROM conversation_summaries WHERE source='' AND app_data_dir='antigravity' AND step_count>0 ORDER BY last_modified_time DESC,conversation_id"
            ).all();
        });
        const threads=rows.flatMap(r=>{
            const id=r.conversation_id,project=projects.get(r.project_id);
            if(!project||!/^[-a-z0-9]{1,96}$/i.test(id))return [];
            const at=Math.floor(Date.parse(r.last_modified_time)/1000)||0;
            const active=!!r.not_fully_idle||r.status==="CASCADE_RUN_STATUS_RUNNING";
            return [{id,sessionId:id,projectId:project.id,cwd:project.path,name:String(r.title||"桌面会话").slice(0,250),preview:String(r.preview||"").slice(0,300),
                archived:!!r.archived,depth:Number(r.nesting_depth),parentThreadId:r.parent_conversation_id||null,
                agentNickname:r.agent_name||null,stopped:!!r.killed,
                createdAt:at,updatedAt:at,recencyAt:at,historyMode:"paginated",modelProvider:"agy-desktop",
                canAcceptDirectInput:false,source:"app",status:{type:active?"active":"idle",activeFlags:[]},stepCount:r.step_count}];
        });
        return {threads,projects:[...projects.values()]};
    }
    // Fresh reads on both sides of the gateway/sidecar boundary. Never use the catalog cache to write.
    activeTurn(id:string){
        this.check(true);
        if(!/^[a-zA-Z0-9-]{1,96}$/.test(id))return null;
        const {threads,projects}=this.catalog();
        const t=threads.find(t=>t.id===id);
        if(!t || t.depth || t.stopped || t.archived || t.status.type!=="active" ||
            !projects.some(p=>p.id===t.projectId && p.ordinary))return null;
        const step=read(join(this.base,"antigravity/conversations",id+".db"),db=>
            db.query<{idx:number},[]>("SELECT idx FROM steps WHERE step_type=14 ORDER BY idx DESC LIMIT 1").get());
        return step && Number.isSafeInteger(step.idx)?JSON.stringify([t.projectId,step.idx]):null;
    }
    // A stop after a tool can leave no public assistant reply. Bind the
    // native terminal event to this exact conversation, project and step.
    private stopPath(id:string){return join(this.state,"agy-stop-"+id+".json")}
    recordStop(id:string,turn:string){
        if(!/^[a-zA-Z0-9-]{1,96}$/.test(id))return;
        const last=read(join(this.base,"antigravity/conversations",id+".db"),db=>
            db.query<any,[]>("SELECT idx,step_type,status,(SELECT max(idx) FROM steps WHERE step_type=14) AS input FROM steps ORDER BY idx DESC LIMIT 1").get());
        if(!last || last.status!==3 || ![14,132].includes(last.step_type) || !Number.isSafeInteger(last.input))return;
        const [project,input]=JSON.parse(turn);
        if(input!==last.input || typeof project!=="string")return;
        const target=this.stopPath(id),tmp=target+"."+randomUUID();
        writeFileSync(tmp,JSON.stringify({id,project,input,step:last.idx+1}),{flag:"wx",mode:0o600});
        renameSync(tmp,target);
    }
    private stoppedInput(id:string,project:string,step:number){
        const file=this.stopPath(id);
        if(!existsSync(file))return null;
        const stat=lstatSync(file);
        if(!stat.isFile() || stat.uid!==process.getuid!() || stat.mode&0o077 || stat.size>1024)return null;
        const record=JSON.parse(readFileSync(file,"utf8"));
        if(record.id!==id || record.project!==project || record.step!==step || !Number.isSafeInteger(record.input))return null;
        const t=this.catalog().threads.find(t=>t.id===id);
        if(!t || t.stopped || t.archived || t.depth || t.projectId!==project || t.status.type!=="idle" || t.stepCount!==step)return null;
        const text=this.appended(id,project,record.input);
        if(!text?.trim())return null;
        return {index:record.input,text};
    }
    head(id:string, fresh=true){
        this.check(fresh);
        if(!/^[a-zA-Z0-9][a-zA-Z0-9-]{0,95}$/.test(id))return null;
        const row=read(this.index,db=>db.query<any,[string]>(`
            SELECT project_id,step_count,last_modified_time FROM conversation_summaries s
            WHERE conversation_id=? AND source='' AND app_data_dir='antigravity' AND nesting_depth=0
            AND not_fully_idle=0 AND status='CASCADE_RUN_STATUS_IDLE' AND step_count>0
            AND (SELECT max(archived) FROM conversations_fts f WHERE f.conversation_id=s.conversation_id)=0`).get(id));
        const project=row && this.projects().get(row.project_id);
        if(!project?.ordinary)return null;
        const step=row.step_count;
        const last=read(join(this.base,"antigravity/conversations",id+".db"),db=>
            db.query<any,[]>("SELECT idx,step_type,status FROM steps ORDER BY idx DESC LIMIT 1").get());
        if(last?.idx!==step-1 || last.status!==3)return null;
        if(last.step_type===14 || last.step_type===132){
            const stopped=this.stoppedInput(id,project.id,step);
            if(!stopped)return null;
            const revision=createHash("sha256").update(JSON.stringify(["stopped",id,project.id,step,row.last_modified_time,stopped])).digest("hex");
            return {revision,step,project:project.id,cwd:project.path,stopped};
        }
        if(last.step_type!==15)return null;
        // A completed step alone does not establish that its reply has been published.
        const tail=read(this.index,db=>db.query<any,[string,number]>(`
            SELECT user_body,agent_body,user_step_byte_offsets,agent_step_byte_offsets
            FROM conversations_fts WHERE conversation_id=? AND chunk_index>=0 AND chunk_last_step>=?`
        ).all(id,step-1)).flatMap(r=>[
            ...splitMessages(r.user_body,r.user_step_byte_offsets,"user"),
            ...splitMessages(r.agent_body,r.agent_step_byte_offsets,"agent")
        ]).filter(m=>m.idx>=step-1);
        const reply=tail[0];
        if(tail.length!==1 || reply.idx!==step-1 || reply.role!=="agent" || !reply.text.trim())return null;
        const revision=createHash("sha256").update(JSON.stringify([id,project.id,step,row.last_modified_time,reply.text])).digest("hex");
        return {revision,step,project:project.id,cwd:project.path,reply:reply.text};
    }
    appended(id:string,project:string,step:number){
        this.check();
        if(!/^[a-zA-Z0-9][a-zA-Z0-9-]{0,95}$/.test(id))return null;
        return read(this.index,db=>{
            const rows=db.query<any,[string,string,number,number]>(`
                SELECT user_body,user_step_byte_offsets FROM conversations_fts f
                JOIN conversation_summaries s ON f.conversation_id=s.conversation_id
                WHERE s.conversation_id=? AND s.project_id=? AND s.source='' AND s.app_data_dir='antigravity'
                AND s.nesting_depth=0 AND f.chunk_index>=0 AND f.chunk_first_step<=? AND f.chunk_last_step>=?`).all(id,project,step,step);
            const found=rows.flatMap(r=>splitMessages(r.user_body,r.user_step_byte_offsets,"user")).filter(m=>m.idx===step);
            return found.length===1 ? found[0].text : null;
        });
    }
    history(thread:ReturnType<Desktop["catalog"]>["threads"][number]){
        return this.historySnapshot(thread).turns;
    }
    historySnapshot(thread:ReturnType<Desktop["catalog"]>["threads"][number]){
        const id=thread.id;
        if(!/^[-a-z0-9]{1,96}$/i.test(id))throw Error("会话 ID 无效");
        const messages=new Map<number,Message>();
        read(this.index,db=>{
            const rows=db.query<any,[string]>("SELECT user_body,agent_body,user_step_byte_offsets,agent_step_byte_offsets "+
              "FROM conversations_fts WHERE conversation_id=? AND chunk_index>=0 ORDER BY chunk_index").iterate(id);
            for(const r of rows){
                for(const m of [...splitMessages(r.user_body,r.user_step_byte_offsets,"user"),...splitMessages(r.agent_body,r.agent_step_byte_offsets,"agent")])
                    messages.set(m.idx,m);
            }
        });
        const active=thread.status.type==="active";
        let historyPartial=false;
        if(active){
            const additions=new Map<number,Message>();
            try{
                const pending=read(join(this.base,"antigravity/conversations",id+".db"),db=>
                    db.query<any,[number]>("SELECT idx,step_type,status,step_payload FROM steps WHERE idx>=? AND step_type IN (14,15) ORDER BY idx LIMIT 41").all(thread.stepCount));
                let seen=messages.size>0;
                for(const row of pending){
                    if(additions.size>=40)throw Error("实时记录超出单次读取上限");
                    if(row.step_type===14){
                        const raw=field(field(row.step_payload,19)??new Uint8Array(),2);
                        if(!raw?.length)throw Error("缺少用户文本");
                        seen=true;
                        additions.set(row.idx,{idx:row.idx,role:"user",text:decode(raw)});
                    }else if(seen && [3,8].includes(row.status)){
                        const text=visibleText(row.step_payload);
                        if(!text)throw Error("无法核对公开文本");
                        additions.set(row.idx,{idx:row.idx,role:"agent",text});
                    }
                }
                for(const [idx,msg] of additions)messages.set(idx,msg);
            }catch{historyPartial=true}
        }
        return {turns:turnsOf([...messages.values()],active),historyPartial};
    }
}
