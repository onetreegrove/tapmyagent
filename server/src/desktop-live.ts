import { randomUUID } from "node:crypto";
import { validMessage } from "./continuation";
import type { Call } from "./engines";

const events=["SessionStart","PreInvocation","PostInvocation","PreToolUse","PostToolUse","Stop"] as const;
type EventName = typeof events[number];
type Event = {id:string,root:string,event:EventName,num?:number,tool?:string,reason?:string,idle?:boolean};
const id=(v:unknown):v is string=>typeof v==="string" && /^[a-zA-Z0-9][a-zA-Z0-9-]{0,95}$/.test(v);
const label=(s:unknown)=>typeof s==="string" && /^[a-zA-Z0-9_.-]{1,96}$/.test(s)?s:undefined;

// This whitelist also applies to frames received from the private socket. Never
// transmit prompts, tool arguments, results, paths or the raw hook object.
export function sanitize(e:any):Event|undefined {
    if(!id(e?.id)||!id(e.root)||!events.includes(e.event))return;
    const invocation=e.event==="PreInvocation" || e.event==="PostInvocation";
    if(invocation && (!Number.isSafeInteger(e.num)||e.num<0))return;
    return {id:e.id,root:e.root,event:e.event,num:invocation?e.num:undefined,
        tool:e.event.endsWith("ToolUse")?label(e.tool):undefined,
        reason:e.event==="Stop"?label(e.reason):undefined,idle:e.event==="Stop" && e.idle===true};
}

type Pending = {
    peer:number,turn:string,deadline:number,text?:string,authorized:()=>boolean,
    finish:(result:"offered"|"expired")=>void
};
type Run = {at:number,seq:number,event:Event,num?:number,key?:string,pending?:Pending,terminating?:string};
const lifetime=120000;

// A request lives only on the current RPC. It cannot be replayed on reconnect,
// handed to a child, or carried across a skipped invocation or turn boundary.
export class DesktopLive {
    private runs=new Map<string,Run>();
    private seq=0;
    private recent:{at:number,event:Event}[]=[];

    history(root:string){
        const names:Record<EventName,string>={SessionStart:"会话启动",PreInvocation:"模型调用开始",
            PostInvocation:"模型调用结束",PreToolUse:"工具调用开始",PostToolUse:"工具返回",Stop:"执行结束"};
        return this.recent.filter(r=>r.event.root===root && this.now()-r.at<30*60*1000).slice(-60)
            .reverse().map(({at,event:e})=>({
                title:[e.id!==root?"子代理":null,names[e.event],e.tool,e.reason].filter(Boolean).join(" · "),
                detail:new Date(at).toLocaleTimeString("zh-CN")+(e.num===undefined?"":" · 第 "+(e.num+1)+" 次调用"),
            }));
    }

    constructor(private turn:(id:string)=>string|null, private changed:()=>void,
                private now=Date.now,private timeout=45000,readonly enabled=()=>true,
                private stopped?:(id:string,turn:string)=>void){}

    private drop(id:string){
        this.runs.get(id)?.pending?.finish("expired");
        this.runs.delete(id);
    }
    forget(peer:number,threadId?:string){
        for(const [id,run] of this.runs)if((!threadId || threadId===id) && run.pending?.peer===peer)
            run.pending.finish("expired");
    }
    close(){for(const id of this.runs.keys())this.drop(id);this.recent=[]}

    private get(id:string){
        const run=this.runs.get(id);
        if(run && this.now()-run.at>lifetime){this.drop(id);return}
        return run;
    }
    snapshot(id:string,active:boolean){
        if(!this.enabled())return;
        const run=this.get(id);
        if(!run)return;
        const e=run.event;
        if(!active && e.event!=="Stop")return;
        return {seq:run.seq,phase:e.event,tool:e.tool,reason:e.reason,fullyIdle:e.idle,
            key:active && !run.pending?run.key:undefined,waiting:!!run.pending};
    }

    control(q:Call,authorized:()=>boolean){
        const {threadId,key,action,text}=q.params;
        const run=this.get(threadId);
        if(!this.enabled() || !run || run.pending || !run.key || key!==run.key || !authorized())throw Error("本轮已变化，请刷新");
        if(action==="steer"?!validMessage(text):action!=="stop" || text!==undefined)throw Error("无效的本轮操作");
        const turn=this.turn(threadId);
        if(!turn)throw Error("桌面任务已变化");
        run.key=undefined;
        return new Promise<{status:string}>(resolve=>{
            const timer=setTimeout(()=>run.pending?.finish("expired"),this.timeout);
            run.pending={peer:q.peer,turn,deadline:this.now()+this.timeout,text,authorized,finish:status=>{
                clearTimeout(timer);
                run.pending=undefined;
                if(run.num!==undefined)run.key=randomUUID();
                resolve({status});
                this.changed();
            }};
            this.changed();
        });
    }

    accept(frame:unknown){
        const e=sanitize(frame);
        if(!e)return {};
        this.recent.push({at:this.now(),event:e});
        if(this.recent.length>512)this.recent.shift();
        this.changed();
        // Child events wake the catalog but cannot affect the parent's controls.
        const top=e.root===e.id;
        let run=this.get(e.id);
        if(top && e.event==="Stop" && e.reason==="TERMINAL_CUSTOM_HOOK" && run?.terminating){
            try{this.stopped?.(e.id,run.terminating)}catch{/* Keep read-only on incomplete desktop evidence. */}
        }
        if(e.event==="SessionStart" || e.event==="Stop" ||
            (e.event==="PreInvocation" && e.num===0)){
            this.drop(e.id);
            run=undefined;
        }
        if(!run){
            if(this.runs.size>=256)this.drop(this.runs.keys().next().value!);
            run={at:0,seq:0,event:e};
            this.runs.set(e.id,run);
        }
        run.at=this.now();run.seq=++this.seq;run.event=e;
        if(!top){run.pending?.finish("expired");run.num=undefined;run.key=undefined;return {}}
        const pre=e.event==="PreInvocation";
        if(!pre && e.event!=="PostInvocation")return {};
        run.terminating=undefined;
        const contiguous=run.num!==undefined && e.num===run.num+(pre?1:0);
        const request=run.pending;
        if(!contiguous){
            request?.finish("expired");
            run.key=randomUUID();
        }
        run.num=e.num;
        if(!request || !contiguous || (request.text && !pre))return {};
        try{
            if(this.enabled() && request.authorized() && this.turn(e.id)===request.turn && this.now()<request.deadline){
                request.finish("offered");
                if(request.text)return {injectSteps:[{userMessage:request.text}]};
                run.terminating=request.turn;
                run.key=undefined;run.num=undefined;
                return {terminationBehavior:"terminate"};
            }
        }catch{/* fail closed for phone controls, leave desktop policy unchanged */}
        request.finish("expired");
        return {};
    }
}
