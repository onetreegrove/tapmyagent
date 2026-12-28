import type { DesktopAdapter } from "./adapter";
import type { Continuation } from "./continuation";
import type { Registry } from "./registry";

type Rpc = {type:"rpc",peer:number,token:string,method:string,params:any,hasId:boolean};
export type Command = Rpc | {type:"poll"} | {type:"forget",peer:number};
export type Change = {peer:number,threadId:string,state:"changed"|"missing"|"unavailable"};
type Subscription = {operator:boolean,watch:Map<string,string>};

export class DesktopService {
    private sessions=new Map<number,Subscription>();
    constructor(private reg:Registry, private adapter:DesktopAdapter, private writer?:Continuation){}

    dispatch(q:Command):unknown {
        if(q.type==="forget")return this.sessions.delete(q.peer);
        if(q.type==="poll")return this.poll();
        // Recheck the device after any wait in the worker mailbox, before dispatching a write.
        const device=this.reg.find(q.token);
        if(!device)throw Error("设备已撤销");
        const operator=device.role==="operator";
        if(this.writer && (q.method==="agy/continue" || q.method==="agy/receipt")){
            if(!q.hasId || !operator)throw Error("只读设备不可续聊");
            return this.writer.rpc(device,q.method,q.params);
        }
        const session=this.sessions.get(q.peer) ?? {operator,watch:new Map<string,string>()};
        this.sessions.set(q.peer,session);
        return this.adapter.rpc(session.watch,q.method,q.params,operator && !!this.writer?.online(),!!this.writer);
    }

    private poll(){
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
