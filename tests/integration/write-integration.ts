// Only the desktop model call is replaced. Everything else runs over the actual local transports.
import { Registry } from "../../server/src/registry";
import { DesktopAdapter } from "../../server/src/adapter";
import { serve, shared, secret } from "../../server/src/gateway";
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
    const service=serve(reg,new DesktopAdapter(f.desktop,()=>true),{
        host:"127.0.0.1",port:0,cert:secret(join(shared,"tls.pem")),key:secret(join(shared,"tls.key")),continuation:writer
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
    }finally{service.stop();peer.destroy()}
}finally{bridge.close();reg.db.close();f.close()}
