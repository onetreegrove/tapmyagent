import type { Device } from "./registry";

export type Availability = {
    status: "online" | "history" | "offline";
    capabilities: string[];
};
export type EngineDescription = Availability & {id:string, name:string, protocol:"agent-v1"};
export type Call = {peer:number, token:string, method:string, params:any, hasId:boolean};
export type Change = {peer:number, threadId:string, state:"changed"|"missing"|"unavailable"};
export type Stream = {write:(line:string)=>void, close:()=>void};
export type Channel = {send:(line:string)=>void, close:()=>void};

type Adapter = {
    id:string;
    name:string;
    nativeProjects?:boolean;
    allowed:(device:Device)=>boolean;
    describe:(device:Device)=>Availability | Promise<Availability>;
    start?:(wake:()=>void)=>void;
    stop?:()=>Promise<void>;
};
// A native JSON-RPC runtime can stream its events and reverse requests unchanged.
// Other adapters implement the same history RPCs and optional project/receipt methods.
export type EngineAdapter = Adapter & (
    {open:(channel:Channel)=>Stream; rpc?:never; forget?:never; poll?:never} |
    {open?:never; rpc:(call:Call)=>unknown; forget?:(peer:number)=>void; poll?:()=>Promise<Change[]>}
);

export class Engines {
    private readonly registered=new Map<string,EngineAdapter>();
    constructor(adapters:EngineAdapter[]){
        for(const adapter of adapters){
            if(!adapter.name.trim() || adapter.name.length>128 || /[\x00-\x1f]/.test(adapter.name) ||
                !/^[a-z0-9][a-z0-9_-]{0,63}$/.test(adapter.id)||this.registered.has(adapter.id))
                throw Error("引擎名称无效或 ID 无效、重复");
            this.registered.set(adapter.id,adapter);
        }
    }
    start(wake:(a:EngineAdapter)=>void=()=>{}){
        for(const adapter of this.registered.values())adapter.start?.(()=>wake(adapter));
    }
    get(id:string,device:Device){
        const engine=this.registered.get(id);
        return engine?.allowed(device) ? engine : undefined;
    }
    async list(device:Device):Promise<EngineDescription[]>{
        return Promise.all([...this.registered.values()].filter(a=>a.allowed(device)).map(async a=>{
            let availability:Availability;
            let timer:ReturnType<typeof setTimeout> | undefined;
            try {
                availability=await Promise.race([a.describe(device),new Promise<never>((_,reject)=>{
                    timer=setTimeout(()=>reject(Error("引擎状态检查超时")),3000);
                })]);
            } catch { availability={status:"offline",capabilities:[]}; }
            finally {clearTimeout(timer)}
            const capabilities=new Set(availability.capabilities);
            if(capabilities.has("thread.list")){
                capabilities.add("activity.groups");
                capabilities.add("activity.snapshots");
                capabilities.add("activity.search");
                if(a.nativeProjects)capabilities.add("project.list");
            }
            return {id:a.id,name:a.name,protocol:"agent-v1" as const,status:availability.status,capabilities:[...capabilities]};
        }));
    }
    async stop(){await Promise.all([...this.registered.values()].map(a=>a.stop?.()))}
}
