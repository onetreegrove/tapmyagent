import {Bridge,serve} from "../../AGY7/bridge.mjs";
import {randomBytes} from "node:crypto";
import {readFileSync,mkdtempSync,mkdirSync,symlinkSync} from "node:fs";
import {homedir} from "node:os";
import assert from "node:assert/strict";
const dir=mkdtempSync("/private/tmp/agy7.");
for(const sub of ["work","work/a","work/b"])mkdirSync(dir+"/"+sub);
symlinkSync("/",dir+"/work/escape");
const real=process.argv[2]==="real";
const p=new Bridge(dir,[dir+"/work"],real?undefined:import.meta.dir+"/mock.py");
try{
await p.init();
assert.deepEqual(p.directories(),[dir+"/work/a",dir+"/work/b"]);
assert.throws(()=>p.cwd(dir+"/work/escape/etc"));
assert.throws(()=>p.cwd(dir+"/work/../"));
assert(!p.catalog.has("other"));
const ws={data:{hello:true,subscribed:new Set()}};
await assert.rejects(p.rpc(ws,"thread/start",{cwd:"/"}));
await assert.rejects(p.rpc(ws,"thread/resume",{threadId:"other"}));
await assert.rejects(p.rpc(ws,"thread/shellCommand",{threadId:"other",command:"test"}));
const token=randomBytes(32).toString("hex");
const base=homedir()+"/Library/CodexSharePilot";
const server=serve(p,"127.0.0.1",0,token,{key:readFileSync(base+"/tls.key"),cert:readFileSync(base+"/tls.pem")});
const proc=Bun.spawn(["bash",import.meta.dir+"/run.sh",String(server.port),real?"real":"mock"],{stdin:"pipe",stdout:"inherit",stderr:"inherit"});
proc.stdin.write(token+"\n");proc.stdin.end();
const rc=await proc.exited;
server.stop(true);process.exitCode=rc;
if(!rc){
    await Bun.sleep(50);
    const ids=[...p.sessions.keys()];
    assert(ids.length>=2);
    assert.equal(p.peers.size,0);
    const first=p.sessions.get(ids[0]);
    first.busy=true;
    const t=Date.now();
    await p.releaseIdle(t);
    await p.releaseIdle(t+16*60000);
    assert.equal(p.sessions.size,1);
    assert.equal(p.sessions.get(ids[0]),first);
    console.log("Idle sessions released, busy session retained");
}
}finally{p.acp.proc.kill()}
