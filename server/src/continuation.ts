import { createHash } from "node:crypto";
import type { Database } from "bun:sqlite";
import type { Desktop } from "./desktop";
import type { Device } from "./registry";

export type Submission = {threadId:string, revision:string, text:string, model?:string};
export type Outcome = "submitted" | "unknown" | "conflict";
export interface Bridge {
    models?:boolean;
    online():boolean;
    submit(request:Submission):Promise<Outcome>;
}
type Receipt = {
    device:string, client:string, thread:string, project:string, revision:string,
    step:number, digest:string, status:Outcome|"confirmed"|"sending"|"cancelled"
};
const hash=(s:string)=>createHash("sha256").update(s).digest("hex");
const validId=(id:unknown)=>typeof id==="string" && /^[a-zA-Z0-9][a-zA-Z0-9-]{0,95}$/.test(id);
export const validModel=(value:unknown)=>typeof value==="string" && /^[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,127}$/.test(value);
export function validMessage(text:unknown):text is string {
    return typeof text==="string" && !!text && text===text.trim() && !text.includes("\0") &&
        Buffer.byteLength(text)<=8192 && Buffer.from(text).toString()===text;
}

// Only a newly indexed user step at the expected position is evidence of delivery.
export class Continuation {
    constructor(private db:Database,private desktop:Desktop,private bridge:Bridge){
        db.exec(`CREATE TABLE IF NOT EXISTS agy_delivery(
            device TEXT,client TEXT,thread TEXT,project TEXT,revision TEXT,step INTEGER,
            digest TEXT,status TEXT,PRIMARY KEY(device,client));
            CREATE TABLE IF NOT EXISTS agy_request(
            device TEXT, client TEXT, model TEXT, created INTEGER NOT NULL, failure TEXT,
            PRIMARY KEY(device,client));
            CREATE TRIGGER IF NOT EXISTS agy_cancel_time AFTER INSERT ON agy_delivery
            WHEN NEW.status='cancelled' BEGIN
                INSERT INTO agy_request(device,client,created) VALUES(NEW.device,NEW.client,unixepoch());
            END;
            CREATE UNIQUE INDEX IF NOT EXISTS agy_inflight ON agy_delivery(thread)
                WHERE status IN ('sending','submitted','unknown');`);
        // An interrupted dispatch may already have reached the desktop. Never replay it.
        db.run("UPDATE agy_delivery SET status='unknown' WHERE status='sending'");
    }
    online(){return this.bridge.online()}
    get models(){return !!this.bridge.models}
    reconcilePending(){
        const rows=this.db.query<Receipt,[]>("SELECT * FROM agy_delivery WHERE status IN ('sending','submitted','unknown')").all();
        for(const row of rows)this.reconcile(row);
    }
    private find(device:string,client:string){
        return this.db.query<Receipt,[string,string]>("SELECT * FROM agy_delivery WHERE device=? AND client=?").get(device,client);
    }
    private failure(r:Receipt,stage:string){
        try {
            const result=this.db.run("UPDATE agy_request SET failure=? WHERE device=? AND client=? AND failure IS NOT ?",
                [stage,r.device,r.client,stage]);
            if(!result.changes)return;
        } catch { /* A locked DB cannot persist diagnostics. */ }
        console.error("AGY 回执异常",stage,"请用 agy-pending 核对，禁止重发");
    }
    private update(r:Receipt,status:Receipt["status"]){
        try { this.db.run("UPDATE agy_delivery SET status=? WHERE device=? AND client=? AND status IN ('sending','submitted','unknown')",
            [status,r.device,r.client]); } catch(error){this.failure(r,"receipt_write");throw error}
    }
    private reconcile(r:Receipt){
        if(["sending","submitted","unknown"].includes(r.status)){
            let body;
            try { body=this.desktop.appended(r.thread,r.project,r.step) }
            catch { this.failure(r,"desktop_read"); }

            if(body!=null && hash(r.client+"\0"+body)===r.digest){
                this.update(r,"confirmed");
                return {status:"confirmed"};
            }
        }
        return {status:r.status};
    }
    rpc(device:Device,method:string,p:any){
        if(device.role!=="operator")throw Error("只读设备不可续聊");
        const {clientId,threadId,revision,text,model}=p;
        if(typeof clientId!=="string" || !/^[a-f0-9-]{36}$/.test(clientId) || !validId(threadId))throw Error("消息标识无效");
        const prior=this.find(device.id,clientId);
        if(prior && prior.thread!==threadId)throw Error("消息标识冲突");
        if(method==="message/receipt"){
            if(prior)return this.reconcile(prior);
            // A status lookup racing a delayed first request fences it off permanently.
            this.db.run("INSERT INTO agy_delivery(device,client,thread,status) VALUES(?,?,?,'cancelled')",
                [device.id,clientId,threadId]);
            return {status:"cancelled"};
        }
        if(method!=="message/submit" || !validMessage(text) || typeof revision!=="string" ||
            !/^[a-f0-9]{64}$/.test(revision))throw Error("仅支持 8192 字节以内的文本");
        if(model!==undefined && !validModel(model))throw Error("模型格式无效");
        const digest=hash(clientId+"\0"+text);
        if(prior){
            if(prior.status==="cancelled")return {status:prior.status};
            if(prior.digest!==digest || prior.revision!==revision)throw Error("消息标识冲突");
            const saved=this.db.query<{model:string|null},[string,string]>(
                "SELECT model FROM agy_request WHERE device=? AND client=?").get(device.id,clientId);
            if(!saved || saved.model!==(model??null))throw Error("模型不一致或旧记录缺少模型，请使用 message/receipt 核对");
            return this.reconcile(prior);
        }
        if(model!==undefined && !this.models)return {status:"conflict"};
        const pending=this.db.query<Receipt,[string]>("SELECT * FROM agy_delivery WHERE thread=? AND status IN ('sending','submitted','unknown')").get(threadId);
        if(pending && this.reconcile(pending).status!=="confirmed")return {status:"busy"};
        if(!this.online())return {status:"offline"};
        let head;
        try{head=this.desktop.head(threadId)}catch{return {status:"conflict"}}
        if(!head || head.revision!==revision)return {status:"conflict"};
        const r:Receipt={device:device.id,client:clientId,thread:threadId,project:head.project,
            revision,step:head.step,digest,status:"sending"};
        this.db.transaction(()=>{
            this.db.run("INSERT INTO agy_delivery VALUES(?,?,?,?,?,?,?,?)",
                [r.device,r.client,r.thread,r.project,r.revision,r.step,r.digest,r.status]);
            this.db.run("INSERT INTO agy_request(device,client,model,created) VALUES(?,?,?,unixepoch())",
                [r.device,r.client,model??null]);
        })();
        // Commit before dispatch. Status polling is read-only with respect to AGY.
        void this.dispatch(r,{threadId,revision,text,...(model?{model}:{})}).catch(()=>{ /* receipt remains reserved */ });
        return {status:"sending"};
    }
    private async dispatch(r:Receipt,request:Submission){
        let status:Outcome;
        try{ status=await this.bridge.submit(request) }catch{ status="unknown" }
        if(status==="unknown")this.failure(r,"dispatch_unknown");
        this.update(r,status);
    }
}
