import type { DesktopAdapter } from "./adapter";
import type { Continuation } from "./continuation";
import type { Registry } from "./registry";
import type { Availability, Call, Change } from "./engines";
import {DesktopQuota,quotaCli} from "./desktop-quota";

type Rpc = Call & {type:"rpc"};
export type Command = Rpc | {type:"describe",operator:boolean} | {type:"poll"} | {type:"forget",peer:number};
type Subscription = {operator:boolean,watch:Map<string,string>};

export function desktopAvailability(adapter:DesktopAdapter,receipts:boolean,writable:boolean):Availability {
    adapter.catalog();
    const online=adapter.isRunning();
    const capabilities=["thread.list","thread.watch","thread.archives"];
    if(receipts)capabilities.push("message.receipt","desktop.inspect","desktop.files","desktop.automations");
    if(receipts && quotaCli())capabilities.push("desktop.quota");
    if(online && writable && adapter.live?.enabled())capabilities.push("desktop.control");
    if(online && writable)capabilities.push("message.submit","input.paths","input.slashSkills");
    return {status:online?"online":"history",capabilities};
}

export class DesktopService {
    private sessions=new Map<number,Subscription>();
    constructor(private reg:Registry, private adapter:DesktopAdapter, private writer?:Continuation,
                private quota=new DesktopQuota(adapter)){}

    dispatch(q:Command):unknown {
        if(q.type==="describe"){
            const result=desktopAvailability(this.adapter,q.operator && !!this.writer,q.operator && !!this.writer?.online());
            if(q.operator && this.writer?.models && result.capabilities.includes("message.submit"))result.capabilities.push("desktop.models");
            return result;
        }
        if(q.type==="forget"){
            this.adapter.live?.forget(q.peer);
            return this.sessions.delete(q.peer);
        }
        if(q.type==="poll")return this.poll();
        // Recheck the device after any wait in the worker mailbox, before dispatching a write.
        const device=this.reg.find(q.token);
        if(!device)throw Error("设备已撤销");
        const operator=device.role==="operator";
        if(q.method==="desktop/quota"){
            if(!operator || !this.writer || !q.hasId)throw Error("查看额度需要操作设备权限");
            return this.quota.get(q.params?.force===true).then(result=>{
                if(this.reg.find(q.token)?.role!=="operator")throw Error("设备已撤销");
                return result;
            });
        }
        if(q.method==="desktop/control"){
            if(!operator || !q.hasId || !this.adapter.live || !this.sessions.get(q.peer)?.watch.has(q.params.threadId))
                throw Error("需要操作权限和已订阅的桌面会话");
            return this.adapter.live.control(q,()=>this.reg.find(q.token)?.role==="operator" && !!this.writer?.online());
        }
        if(this.writer && (q.method==="message/submit" || q.method==="message/receipt")){
            if(!q.hasId || !operator)throw Error("只读设备不可续聊");
            return this.writer.rpc(device,q.method,q.params);
        }
        if((q.method==="desktop/inspect" || q.method.startsWith("fs/")) && (!operator || !q.hasId || !this.writer))
            throw Error("该操作需要操作设备权限");
        if(q.method==="thread/unsubscribe")this.adapter.live?.forget(q.peer,q.params.threadId);
        const session=this.sessions.get(q.peer) ?? {operator,watch:new Map<string,string>()};
        this.sessions.set(q.peer,session);
        return this.adapter.rpc(session.watch,q.method,q.params,operator && !!this.writer?.online());
    }

    private poll(){
        this.writer?.reconcilePending();
        if(this.adapter.live && !this.adapter.live.enabled())this.adapter.live.close();
        const changes:Change[]=[];
        const revisions=new Map<string,string>();
        for(const [peer,session] of this.sessions){
            const writable=session.operator && !!this.writer?.online();
            for(const [threadId,old] of session.watch){
                const key=String(writable)+":"+threadId;
                let next=revisions.get(key);
                if(!next){
                    try{next=this.adapter.revision(threadId,writable) ?? "missing"}
                    catch{next="unavailable"}
                    revisions.set(key,next);
                }
                if(next===old)continue;
                // Keep transient failures subscribed. A later healthy snapshot must trigger a refresh.
                if(next==="missing")session.watch.delete(threadId);
                else session.watch.set(threadId,next);
                const state=next==="missing" || next==="unavailable" ? next : "changed";
                changes.push({peer,threadId,state});
            }
        }
        return changes;
    }
}
