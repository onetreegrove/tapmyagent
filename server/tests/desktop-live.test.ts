import {afterEach,expect,test} from "bun:test";
import {join} from "node:path";
import {chmodSync,mkdirSync,writeFileSync} from "node:fs";
import {once} from "node:events";
import {DesktopLive} from "../src/desktop-live";
import {DesktopService} from "../src/desktop-service";
import {Continuation} from "../src/continuation";
import {DesktopAdapter} from "../src/adapter";
import {Registry} from "../src/registry";
import {exchange,hookEvent,serveHooks} from "../src/agy-hook";
import {fixture} from "./fixture";

const cleanup:Array<()=>void>=[];
afterEach(()=>{while(cleanup.length)cleanup.pop()!()});
const event=(event:string,num=0,id="one",root=id)=>({id,root,event,num});
function setup(timeout=3000){
    const f=fixture();
    const reg=new Registry(":memory:");
    const device=reg.claim(reg.issue("operator"));
    const viewer=reg.claim(reg.issue("viewer"));
    f.summary.exec("UPDATE conversation_summaries SET status='CASCADE_RUN_STATUS_RUNNING'");
    const live=new DesktopLive(id=>f.desktop.activeTurn(id),()=>{},Date.now,timeout);
    cleanup.push(()=>{live.close();reg.db.close();f.close()});
    const adapter=new DesktopAdapter(f.desktop,()=>true,live);
    const service=new DesktopService(reg,adapter,new Continuation(reg.db,f.desktop,{online:()=>true,submit:f.append}));
    const rpc=(method:string,params:any,token=device.token,peer=1)=>service.dispatch({
        type:"rpc",peer,token,method,params,hasId:true
    }) as any;
    const resume=(threadId="one",token=device.token,peer=1)=>rpc("thread/resume",{threadId},token,peer);
    live.accept(event("PreInvocation"));
    const {key}=resume().desktopLive;
    const steer={threadId:"one",key,action:"steer",text:"请补充测试"};
    const stop={threadId:"one",key,action:"stop"};
    return {...f,service,live,steer,stop,reg,rpc,resume,device,viewer};
}

test("App 2.43.1 full transcript path stays scoped to the exact desktop conversation",()=>{
    const input={conversationId:"one",rootConversationId:"one",hookEventName:"PreInvocation",invocationNum:0};
    const parse=(path:string)=>hookEvent({...input,transcriptPath:"/base/"+path},"/base");
    const dir="antigravity/brain/one/.system_generated/logs/";
    expect(parse(dir+"transcript_full.jsonl")?.num).toBe(0);
    expect(parse(dir+"transcript.jsonl")?.id).toBe("one");
    for(const path of [dir+"transcript_other.jsonl",dir+"../logs/transcript_full.jsonl",
        dir.replace("/one/","/two/")+"transcript_full.jsonl",
        dir.replace("antigravity/","antigravity-cli/")+"transcript_full.jsonl"])
        expect(parse(path)).toBeUndefined();
});

test("private socket uses native schema, strips data, only next top-level invocation injects once",async()=>{
    const {live,dir,rpc,steer,service,resume}=setup();
    const input={conversationId:"one",rootConversationId:"one",hookEventName:"PreInvocation",
        invocationNum:1,transcriptPath:join(dir,"antigravity/brain/one/.system_generated/logs/transcript.jsonl"),
        lastUserInput:"private",toolCall:{name:"read_file",args:{Path:"private"}}};
    expect(hookEvent({...input,transcriptPath:"/other"},dir)).toBeUndefined();
    const frame=hookEvent(input,dir);
    expect(JSON.stringify(frame)).not.toContain("private");
    chmodSync(dir,0o700);
    const server=serveHooks(live,()=>true,dir);
    cleanup.push(()=>server.close());
    await once(server,"listening");
    const result=rpc("desktop/control",steer);
    expect(()=>rpc("desktop/control",steer)).toThrow();
    expect(await exchange(event("PreInvocation",1,"child","one"),dir)).toEqual({});
    expect(await exchange(event("PostInvocation"),dir)).toEqual({});
    expect(service.dispatch({type:"poll"})).toEqual([{peer:1,threadId:"one",state:"changed"}]);
    expect(resume().desktopLive.waiting).toBe(true);
    expect(await exchange(frame,dir)).toEqual({injectSteps:[{userMessage:steer.text}]});
    expect(await result).toEqual({status:"offered"});
    expect(await exchange(frame,dir)).toEqual({});
    expect(()=>rpc("desktop/control",steer)).toThrow();
});

test("stop affects only matching turn; no auto approval, no cross-device or child control",async()=>{
    const {live,rpc,stop,resume,viewer}=setup();
    expect(resume("one",viewer.token,3).desktopLive).toBeUndefined();
    expect(()=>rpc("desktop/control",stop,viewer.token,3)).toThrow();
    expect(()=>rpc("desktop/control",stop,undefined,5)).toThrow();
    expect(()=>rpc("desktop/control",{...stop,action:"approve"})).toThrow();
    expect(()=>rpc("desktop/control",{...stop,action:"steer",text:"x".repeat(8193)})).toThrow();
    expect(resume("special").desktopLive).toBeUndefined();
    const result=rpc("desktop/control",stop);
    expect(live.accept(event("PostInvocation",0,"two"))).toEqual({});
    expect(live.accept(event("PreToolUse"))).toEqual({});
    expect(live.accept(event("PostInvocation"))).toEqual({terminationBehavior:"terminate"});
    expect(await result).toEqual({status:"offered"});
    expect(live.accept(event("PostInvocation"))).toEqual({});
});

for(const condition of ["forget","revoke","archive","new step","stop","restart","skipped","timeout","idle"]){
    test("pending request expires on "+condition,async()=>{
        const {live,rpc,steer,reg,device,summary,steps,service}=setup(condition==="timeout"?15:3000);
        const result=rpc("desktop/control",steer);
        switch(condition){
            case "forget":service.dispatch({type:"forget",peer:1});break;
            case "revoke":reg.revoke(device.id);break;
            case "archive":summary.exec("UPDATE conversations_fts SET archived=1");break;
            case "new step":steps.get("one")!.exec("INSERT INTO steps VALUES(2,14,3)");break;
            case "stop":live.accept(event("Stop"));break;
            case "restart":live.accept(event("PreInvocation"));break;
            case "skipped":live.accept(event("PreInvocation",2));break;
            case "timeout":await Bun.sleep(40);break;
            case "idle":summary.exec("UPDATE conversation_summaries SET status='CASCADE_RUN_STATUS_IDLE'");break;
        }
        expect(live.accept(event("PreInvocation",1))).toEqual({});
        expect(await result).toEqual({status:"expired"});
    });
}

test("scheduled tasks expose names and linked runs without arguments, secrets or logs",()=>{
    const {dir,rpc,viewer}=setup();
    const folder=join(dir,"config/sidecars/daily");
    mkdirSync(folder,{recursive:true});
    writeFileSync(join(folder,"sidecar.json"),JSON.stringify({
        builtin:"schedule",args:["0 9 * * 1","agentapi","new-conversation","secret"],display_name:"日报"
    }));
    writeFileSync(join(dir,"config/config.json"),JSON.stringify({
        sidecars:{daily:{enabled:true,projectId:"special",argumentValues:{key:"secret"}}}
    }));
    const params={threadId:"one",section:"automations"};
    const {data}=rpc("desktop/inspect",params);
    expect(data[0]).toEqual({title:"日报",detail:"已启用 · 0 9 * * 1"});
    expect(data[1].thread).toBe("special");
    expect(JSON.stringify(data)).not.toContain("secret");
    expect(()=>rpc("desktop/inspect",params,viewer.token,2)).toThrow();
});

test("native hook process stdin to stdout against private simulated home",async()=>{
    const {dir,live,rpc,steer}=setup();
    const state=join(dir,"Library/Application Support/TapMyAgent");
    mkdirSync(state,{mode:0o700,recursive:true});
    writeFileSync(join(state,"agy-enabled"),"");
    writeFileSync(join(state,"agy-hooks-enabled"),"");
    const server=serveHooks(live,()=>true,state);
    cleanup.push(()=>server.close());
    await once(server,"listening");
    const result=rpc("desktop/control",steer);
    const input={hookEventName:"PreInvocation",conversationId:"one",rootConversationId:"one",
        invocationNum:1,transcriptPath:join(dir,".gemini/antigravity/brain/one/.system_generated/logs/transcript.jsonl"),
        lastUserInput:"private"};
    const proc=Bun.spawn([process.execPath,"--no-env-file",join(import.meta.dir,"../src/agy-hook.ts")],{
        env:{HOME:dir},stdin:new Blob([JSON.stringify(input)]),stdout:"pipe",stderr:"pipe"
    });
    expect(await proc.exited).toBe(0);
    expect(JSON.parse(await new Response(proc.stdout).text())).toEqual({injectSteps:[{userMessage:steer.text}]});
    expect(await result).toEqual({status:"offered"});
    expect(await new Response(proc.stderr).text()).toBe("");
});

test("events show bounded redacted child activity only to operators",()=>{
    const {rpc,live,viewer}=setup();
    for(let i=0;i<70;i++)live.accept({...event("PostToolUse",0,"child","one"),tool:"read_file",
        toolCall:{args:"secret"},reason:"secret"});
    const params={threadId:"one",section:"events"};
    const recent=rpc("desktop/inspect",params).data;
    expect(recent.length).toBe(60);
    expect(recent[0].title).toBe("子代理 · 工具返回 · read_file");
    expect(JSON.stringify(recent)).not.toContain("secret");
    expect(rpc("desktop/inspect",{...params,threadId:"two"}).data).toEqual([]);
    expect(()=>rpc("desktop/inspect",params,viewer.token,4)).toThrow();
});

test("only confirmed native stop restores a tool-ended turn and only until the next step",async()=>{
    const {desktop,summary,steps,reg,device,append}=setup();
    const live=new DesktopLive(id=>desktop.activeTurn(id),()=>{},Date.now,1000,()=>true,
        (id,turn)=>desktop.recordStop(id,turn));
    const adapter=new DesktopAdapter(desktop,()=>true,live);
    const writer=new Continuation(reg.db,desktop,{online:()=>true,submit:append});
    const service=new DesktopService(reg,adapter,writer);
    const rpc=(method:string,params:any)=>service.dispatch({
        type:"rpc",peer:1,token:device.token,method,params:{threadId:"one",...params},hasId:true
    }) as any;
    const db=steps.get("one")!;
    db.exec("INSERT INTO steps VALUES (2,14,3),(3,15,3),(4,132,3)");
    summary.run("INSERT INTO conversations_fts VALUES('one',1,'please stop','',?,?,0,2,4)",[Buffer.from("[[2,0]]"),Buffer.from("[]")]);
    summary.exec("UPDATE conversation_summaries SET step_count=5 WHERE conversation_id='one'");
    for(const reason of ["NO_TOOL_CALL","TERMINAL_CUSTOM_HOOK"]){
        summary.exec("UPDATE conversation_summaries SET status='CASCADE_RUN_STATUS_RUNNING'");
        adapter.invalidate();
        live.accept(event("PreInvocation"));
        const key=rpc("thread/resume",{}).desktopLive.key;
        const result=rpc("desktop/control",{action:"stop",key});
        expect(live.accept(event("PostInvocation"))).toEqual({terminationBehavior:"terminate"});
        expect(await result).toEqual({status:"offered"});
        live.accept({...event("Stop"),reason,idle:true});
        expect(desktop.head("one")).toBeNull();
        summary.exec("UPDATE conversation_summaries SET status='CASCADE_RUN_STATUS_IDLE'");
        adapter.invalidate();
        const revision=rpc("thread/resume",{}).inputRevision;
        if(reason==="NO_TOOL_CALL")expect(revision).toBeUndefined();
        else {
            expect(revision).toBeString();
            expect(desktop.head("one")?.revision).toBe(revision);
        }
    }
    summary.exec("UPDATE conversations_fts SET archived=1");
    expect(desktop.head("one")).toBeNull();
    summary.exec("UPDATE conversations_fts SET archived=0; UPDATE conversation_summaries SET step_count=6");
    db.exec("INSERT INTO steps VALUES(5,132,3)");
    expect(desktop.head("one")).toBeNull();
});
