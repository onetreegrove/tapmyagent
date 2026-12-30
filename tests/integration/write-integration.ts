import {createInterface} from "node:readline";
import {Readable} from "node:stream";
import {Engines, type EngineAdapter} from "../../server/src/engines";
import {desktopEngine} from "../../server/src/builtins";
import {DesktopLive} from "../../server/src/desktop-live";
import {exchange,serveHooks} from "../../server/src/agy-hook";
import {DesktopService} from "../../server/src/desktop-service";
// Only the desktop model call is replaced. Everything else runs over the actual local transports.
import { Registry } from "../../server/src/registry";
import { DesktopAdapter } from "../../server/src/adapter";
import { serve, tlsDirectory, secret } from "../../server/src/gateway";
import { SidecarBridge,connectDesktop } from "../../server/src/sidecar";
import { Continuation } from "../../server/src/continuation";
import { fixture } from "../../server/tests/fixture";
import { join } from "node:path";
import { writeFileSync } from "node:fs";
import { strict as assert } from "node:assert";
import { once } from "node:events";

process.umask(0o077);
const f=fixture();
const rust=process.env.TAPMYAGENT_TEST_BACKEND==="rust" ? await import("../../server-rs/harness") : undefined;
const reg=new Registry(rust?join(f.dir,"devices.sqlite"):":memory:");
writeFileSync(join(f.dir,"agy-enabled"),"");
const bridge=rust?undefined:new SidecarBridge(f.dir);
let stage=0;
const replies:object[]=[];
const live=new DesktopLive(id=>f.desktop.activeTurn(id),()=>queueMicrotask(()=>{
    if(live.snapshot("one",true)?.waiting){
        const event=stage++===0?"PreInvocation":"PostInvocation";
        void exchange({id:"one",root:"one",event,num:1},f.dir).then(reply=>replies.push(reply));
    }
}));
const hooks=bridge?serveHooks(live,()=>bridge.online(),f.dir):undefined;
let service:{port:number,stop:()=>Promise<void>}|undefined;
const adapter=new DesktopAdapter(f.desktop,()=>true,live);
try{
    if(rust){
        writeFileSync(join(f.dir,"agy-hooks-enabled"),"");
        service=await rust.rustGateway(f.dir,async()=>{
            const event=stage++===0?"PreInvocation":"PostInvocation";
            replies.push(await exchange({id:"one",root:"one",event,num:1},f.dir));
        });
    }
    await Bun.sleep(100);
    const peer=connectDesktop(f.dir,f.desktop,async request=>{
        const result=await f.append(request);
        if(request.threadId==="two"){
            f.summary.exec("UPDATE conversation_summaries SET status='CASCADE_RUN_STATUS_RUNNING' WHERE conversation_id='one'");
            await exchange({id:"one",root:"one",event:"PreInvocation",num:0},f.dir);
            adapter.invalidate();
        }
        return result;
    });
    await once(peer,"connect");
    await Bun.sleep(100);
    if(bridge){
        assert(bridge.online());
        const writer=new Continuation(reg.db,f.desktop,bridge);
        // A third engine, with no project browser and no runtime extension.
        let online=true;
        const sample=new DesktopAdapter(f.desktop,()=>true);
        const extra:EngineAdapter={
            id:"another-agent",name:"Another Agent",allowed:device=>device.role==="operator",
            describe:()=>online ? {status:"online",capabilities:["thread.list"]} : {status:"offline",capabilities:[]},
            rpc:q=>{
                if(q.method==="thread/resume")online=false;
                return sample.rpc(new Map(),q.method,q.params);
            }
        };
        const engines=new Engines([
            desktopEngine(new DesktopService(reg,adapter,writer)),extra
        ]);
        service=serve(reg,engines,{
            host:"127.0.0.1",port:0,cert:secret(join(process.env.TMA_TEST_TLS ?? tlsDirectory,"tls.pem")),key:secret(join(process.env.TMA_TEST_TLS ?? tlsDirectory,"tls.key"))
        });
    }
    assert(service);
    // An independent TLS peer exercises server-initiated RPCs without a live Codex account.
    const decisions:unknown[]=[];
    const tls=process.env.TMA_TEST_TLS ?? tlsDirectory;
    const approvals=Bun.serve({
        hostname:"127.0.0.1",port:0,
        tls:{cert:secret(join(tls,"tls.pem")),key:secret(join(tls,"tls.key"))},
        fetch(req,server){if(!server.upgrade(req))return new Response(null,{status:400})},
        websocket:{message(ws,raw){
            const q=JSON.parse(String(raw));
            if(q.method==="initialize"){
                ws.send(JSON.stringify({id:q.id,result:{protocol:"agent-v1",engineId:"codex"}}));
            }else if(q.method==="thread/resume"){
                ws.send(JSON.stringify({id:91,method:"item/commandExecution/requestApproval",
                    params:{threadId:"approval-test",turnId:"turn",itemId:"item"}}));
                ws.send(JSON.stringify({id:q.id,result:{}}));
            }else if(!q.method){
                decisions.push(q);
            }else if(q.method==="thread/list"){
                ws.send(JSON.stringify({id:q.id,result:{count:decisions.length}}));
            }
        }}
    });
    try{
        const proc=Bun.spawn(["bash",join(import.meta.dir,"run-android.sh"),String(service.port),"synthetic",String(approvals.port)],
            {stdin:"pipe",stdout:"pipe",stderr:"inherit"});
        const viewer=reg.claim(reg.issue("viewer"));proc.stdin.write(reg.issue("operator")+"\n"+viewer.token+"\n");
        let revoked=false;
        for await(const line of createInterface({input:Readable.fromWeb(proc.stdout)})){
            if(line==="REVOKE-VIEWER"){
                assert(reg.revoke(viewer.id));
                revoked=true;
                proc.stdin.write("revoked\n");
                proc.stdin.end();
            }else console.log(line);
        }
        assert(revoked);
        assert.equal(await proc.exited,0);
        assert.deepEqual(decisions,[{id:91,result:{decision:"decline"}}]);
        assert.deepEqual(f.calls.map(r=>r.threadId),["one","two"]);
        assert.equal(f.calls[0].text,"测试文本\n第二行");
        assert.equal(f.calls[1].text,"同名项目");
        assert.equal(f.calls[1].model,"pro");
        assert.deepEqual(replies,[{injectSteps:[{userMessage:"本轮补充"}]},{terminationBehavior:"terminate"}]);
    }finally{approvals.stop(true);peer.destroy()}
}finally{try{await service?.stop()}finally{hooks?.close();live.close();bridge?.close();reg.db.close();f.close()}}
