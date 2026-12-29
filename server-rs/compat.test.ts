import {expect,test} from "bun:test";
import {join} from "node:path";
import {isolatedRegistry} from "./harness";

test("Bun claims a Rust code; Rust lists and revokes Bun devices without touching receipts",()=>{
    const {dir,reg,dispose}=isolatedRegistry();
    const cli=(...args:string[])=>{
        const out=Bun.spawnSync([join(import.meta.dir,"target/debug/tapmyagent"),"--isolated",dir,...args]);
        expect(out.exitCode).toBe(0);
        return out.stdout.toString().trim();
    };
    try{
        reg.db.exec("CREATE TABLE agy_delivery(client TEXT,status TEXT); INSERT INTO agy_delivery VALUES('pending','sending')");
        const before=reg.issue("operator");
        const code=cli("pair","--read-only");
        expect(reg.valid(before)).toBe(false);
        expect(reg.valid(code)).toBe(true);
        const viewer=reg.claim(code);
        expect(viewer.role).toBe("viewer");
        const admin=reg.claim(reg.issue("operator"));
        const snapshot=cli("devices");
        expect(JSON.parse(snapshot)).toEqual(reg.devices());
        expect(snapshot).not.toContain(viewer.token);
        const pending=reg.issue("operator");
        cli("revoke",viewer.id);
        expect(reg.valid(pending)).toBe(false);
        expect(reg.find(viewer.token)).toBeNull();
        expect(reg.find(admin.token)?.role).toBe("operator");
        expect(reg.db.query("SELECT * FROM agy_delivery").all()).toEqual([{client:"pending",status:"sending"}]);
    }finally{dispose()}
});

import {createServer} from "node:net";
import {once} from "node:events";
import {chmodSync,writeFileSync} from "node:fs";
import {hookEvent} from "../server/src/agy-hook";

test("Rust hook emits the same redacted frames as Bun and forwards replies",async()=>{
    const {dir,dispose}=isolatedRegistry();
    const path=join(dir,"agy-hook.sock");
    const frames:object[]=[];
    const reply={injectSteps:[{userMessage:"测试"}]};
    const server=createServer(socket=>{
        let line="";
        socket.on("data",chunk=>{
            line+=chunk;
            if(line.endsWith("\n")){
                frames.push(JSON.parse(line));
                socket.end(JSON.stringify(reply)+"\n");
            }
        });
    });
    try{
        for(const flag of ["agy-enabled","agy-hooks-enabled"])writeFileSync(join(dir,flag),"");
        server.listen(path);
        await once(server,"listening");
        chmodSync(path,0o600);
        for(const hookEventName of ["SessionStart","PreInvocation","PostInvocation","PreToolUse","PostToolUse","Stop","invalid"]){
            const input={hookEventName,invocationNum:1,conversationId:"one",rootConversationId:"one",
                transcriptPath:join(dir,"antigravity/brain/one/.system_generated/logs/transcript_full.jsonl"),
                lastUserInput:"private",toolCall:{name:"read_file",arguments:"private"},fullyIdle:true,terminationReason:"stop"};
            const child=Bun.spawn([join(import.meta.dir,"target/debug/tapmyagent"),"--isolated",dir,"agy-hook",dir],
                {stdin:new Blob([JSON.stringify(input)]),stdout:"pipe",stderr:"pipe"});
            expect(await child.exited).toBe(0);
            expect(await new Response(child.stderr).text()).toBe("");
            const expected=hookEvent(input,dir);
            expect(await new Response(child.stdout).json()).toEqual(expected?reply:{});
            if(expected)expect(frames.shift()).toEqual(JSON.parse(JSON.stringify(expected)));
            expect(frames).toHaveLength(0);
        }
    }finally{
        server.close();
        dispose();
    }
});
