import { describe,expect,test } from "bun:test";
import { Database } from "bun:sqlite";
import { Registry } from "../src/registry";
import { Desktop,splitMessages,turnsOf,visibleText,version } from "../src/desktop";
import { DesktopAdapter } from "../src/adapter";
import { mkdirSync, mkdtempSync, rmSync,writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

test("pairing is single use, expiring and independently revocable",()=>{
    const r=new Registry(":memory:");
    const expired=r.issue("operator",Date.now()-300001);
    expect(()=>r.claim(expired)).toThrow();
    const code=r.issue("operator");
    const one=r.claim(code);
    expect(r.valid(code)).toBe(false);
    expect(()=>r.claim(code)).toThrow();
    const next=r.claim(r.issue("viewer"));
    expect(r.find(next.token)?.role).toBe("viewer");
    expect(r.find(one.token)?.role).toBe("operator");
    expect(r.revoke(one.id)).toBe(true);
    expect(r.find(one.token)).toBeNull();
    expect(r.find(next.token)?.id).toBe(next.id);
    expect(JSON.stringify(r.devices())).not.toContain(next.token);
    r.db.close();
});
test("offsets use UTF-8 bytes and tolerate an empty assistant step",()=>{
    const user=splitMessages("苹果\nhi\n",Buffer.from("[[0,0],[4,7]]"),"user");
    const agent=splitMessages("\n好\n",Buffer.from("[[1,0],[3,1]]"),"agent");
    const t=turnsOf([...user,...agent],true);
    expect(t[0].items.map((m:any)=>m.text??m.content[0].text)).toEqual(["苹果","好"]);
    expect(t[1].status).toBe("inProgress");
    expect(()=>splitMessages("a",Buffer.from("[[1,3]]"),"user")).toThrow();
});
test("only matching, versioned public step fields are surfaced",()=>{
    const raw=Buffer.from([162,1,6,10,1,65,66,1,65]);
    expect(visibleText(raw)).toBe("A");
    raw[8]=67;
    expect(visibleText(raw)).toBe("");
    expect(visibleText(Buffer.from([255]))).toBe("");
});
test("desktop project IDs, CLI exclusion, history isolation, offline and schema guard",()=>{
    const d=mkdtempSync(join(tmpdir(),"tapmyagent-fixture-"));
    try {
        mkdirSync(join(d,"config/projects"),{recursive:true});
        mkdirSync(join(d,"antigravity"));
        for(const id of ["a","b","c"])writeFileSync(join(d,"config/projects",id+".json"),JSON.stringify({
            id,name:"demo",projectResources:{resources:[{folderUri:"file:///a"},{gitFolder:{folderUri:"file:///b"}}]}
        }));
        const db=new Database(join(d,"antigravity/conversation_summaries.db"));
        db.exec("CREATE TABLE conversation_summaries(conversation_id,project_id,title,last_modified_time,not_fully_idle,status,step_count,source,app_data_dir,nesting_depth);"+
            "CREATE TABLE conversations_fts(conversation_id,chunk_index,user_body,agent_body,user_step_byte_offsets,agent_step_byte_offsets)");
        for(const [id,proj,source] of [["one","a",""],["two","b",""],["cli","a","CLI"]]){
            db.run("INSERT INTO conversation_summaries VALUES(?,?,?,'2026-12-26',0,'idle',2,?,'antigravity',0)",[id,proj,id,source]);
            db.run("INSERT INTO conversations_fts VALUES(?,0,?,'answer',?,?)",[id,id,Buffer.from("[[0,0]]"),Buffer.from("[[1,0]]")]);
        }
        db.close();
        const adapter=new DesktopAdapter(new Desktop(d,()=>version),()=>false);
        const watch=new Map<string,string>();
        function rpc(method:string,p:object={}):any{return adapter.rpc(watch,method,p)}
        expect(rpc("project/list").data.length).toEqual(3);
        expect(rpc("project/list").data[0].roots.map((r:any)=>r.path)).toEqual(["/a","/b"]);
        expect(rpc("project/list",{limit:1}).nextCursor).toEqual("1");
        const page=rpc("thread/list",{limit:1});
        expect(page.nextCursor).toEqual("1");
        expect(rpc("thread/list",{cwd:page.data[0].cwd}).data.length).toBe(1);
        expect(rpc("thread/list").data.length).toBe(2);
        expect(()=>rpc("thread/resume",{threadId:"cli"})).toThrow();
        expect(()=>rpc("thread/resume",{threadId:"../x"})).toThrow();
        for(const method of ["thread/start","turn/start","turn/interrupt","agy/configure","thread/shellCommand"])
            expect(()=>rpc(method,{threadId:"one"})).toThrow();
        const result=rpc("thread/resume",{threadId:"one"});
        expect(result.thread.canAcceptDirectInput).toBe(false);
        expect(result.initialTurnsPage.data[0].items[0].content[0].text).toBe("one");
        expect(watch.size).toBe(1);
        rpc("thread/unsubscribe",{threadId:"one"});
        expect(watch.size).toBe(0);
        expect(()=>new Desktop(d,()=>"next").catalog()).toThrow();
    } finally {rmSync(d,{recursive:true,force:true})}
});
