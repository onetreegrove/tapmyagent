import {Engines, type EngineAdapter} from "../../server/src/engines";
import {desktopEngine} from "../../server/src/builtins";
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
const reg=new Registry(":memory:");
writeFileSync(join(f.dir,"agy-enabled"),"");
const bridge=new SidecarBridge(f.dir);
try{
    await Bun.sleep(100);
    const peer=connectDesktop(f.dir,f.desktop,f.append);
    await once(peer,"connect");
    await Bun.sleep(100);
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
    const service=serve(reg,new Engines([
        desktopEngine(new DesktopService(reg,new DesktopAdapter(f.desktop,()=>true),writer)),extra
    ]),{
        host:"127.0.0.1",port:0,cert:secret(join(tlsDirectory,"tls.pem")),key:secret(join(tlsDirectory,"tls.key"))
    });
    try{
        const proc=Bun.spawn(["bash",join(import.meta.dir,"run-android.sh"),String(service.port),"synthetic"],
            {stdin:"pipe",stdout:"inherit",stderr:"inherit"});
        const viewer=reg.claim(reg.issue("viewer"));proc.stdin.write(reg.issue("operator")+"\n"+viewer.token+"\n");
        proc.stdin.end();
        assert.equal(await proc.exited,0);
        assert.deepEqual(f.calls.map(r=>r.threadId),["one","two"]);
        assert.equal(f.calls[0].text,"测试文本\n第二行");
        assert.equal(f.calls[1].text,"同名项目");
    }finally{await service.stop();peer.destroy()}
}finally{bridge.close();reg.db.close();f.close()}
