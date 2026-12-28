import type { DesktopAdapter } from "./adapter";
import type { Continuation } from "./continuation";
import type { Registry } from "./registry";
import type { Availability, Call, Change } from "./engines";

type Rpc = Call & {type:"rpc"};
export type Command = Rpc | {type:"describe",operator:boolean} | {type:"poll"} | {type:"forget",peer:number};
type Subscription = {operator:boolean,watch:Map<string,string>};

export function desktopAvailability(adapter:DesktopAdapter,receipts:boolean,writable:boolean):Availability {
    adapter.catalog();
    const online=adapter.isRunning();
    const capabilities=["thread.list","project.list","thread.watch"];
    if(receipts)capabilities.push("message.receipt");
    if(online && writable)capabilities.push("message.submit");
    return {status:online?"online":"history",capabilities};
}

export class DesktopService {
    private sessions=new Map<number,Subscription>();
    constructor(private reg:Registry, private adapter:DesktopAdapter, private writer?:Continuation){}

    dispatch(q:Command):unknown {
        if(q.type==="describe"){
            return desktopAvailability(this.adapter,q.operator && !!this.writer,q.operator && !!this.writer?.online());
        }
        if(q.type==="forget")return this.sessions.delete(q.peer);
        if(q.type==="poll")return this.poll();
        // Recheck the device after any wait in the worker mailbox, before dispatching a write.
        const device=this.reg.find(q.token);
        if(!device)throw Error("设备已撤销");
        const operator=device.role==="operator";
        if(this.writer && (q.method==="message/submit" || q.method==="message/receipt")){
            if(!q.hasId || !operator)throw Error("只读设备不可续聊");
            return this.writer.rpc(device,q.method,q.params);
        }
        const session=this.sessions.get(q.peer) ?? {operator,watch:new Map<string,string>()};
        this.sessions.set(q.peer,session);
        return this.adapter.rpc(session.watch,q.method,q.params,operator && !!this.writer?.online());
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
