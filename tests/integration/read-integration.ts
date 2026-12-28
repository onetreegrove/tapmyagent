import {Engines} from "../../server/src/engines";
import {codexEngine,desktopEngine} from "../../server/src/builtins";
import {DesktopService} from "../../server/src/desktop-service";
import {serve,tlsDirectory,secret} from "../../server/src/gateway";
import {Registry} from "../../server/src/registry";
import {DesktopAdapter} from "../../server/src/adapter";
import {Desktop} from "../../server/src/desktop";
import {join} from "node:path";
import {strict as assert} from "node:assert";
const reg=new Registry(":memory:");
const service=serve(reg,new Engines([codexEngine(),desktopEngine(new DesktopService(reg,new DesktopAdapter(new Desktop())))]),{
 host:"127.0.0.1",port:0,cert:secret(join(tlsDirectory,"tls.pem")),key:secret(join(tlsDirectory,"tls.key")),
});
try {
 const grant=reg.issue("viewer");
 const viewer=reg.claim(grant);
 const proc=Bun.spawn(["bash",import.meta.dir+"/run-android.sh",String(service.port)],{stdin:"pipe",stdout:"pipe",stderr:"inherit"});
 proc.stdin.write(reg.issue("operator")+"\n");proc.stdin.write(viewer.token+"\n");
 let buffer="";
 for await(const data of proc.stdout){
    buffer+=new TextDecoder().decode(data);
    while(buffer.includes("\n")){
        const line=buffer.slice(0,buffer.indexOf("\n"));buffer=buffer.slice(buffer.indexOf("\n")+1);
        if(line==="REVOKE-VIEWER"){
            assert(reg.revoke(viewer.id));
            proc.stdin.write("revoked\n");
            proc.stdin.end();
        }else console.log(line);
    }
 }
 const rc=await proc.exited;
 assert.equal(rc,0);
} finally {await service.stop();reg.db.close()}
