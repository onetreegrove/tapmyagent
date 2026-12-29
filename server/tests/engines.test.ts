import { mkdirSync, writeFileSync, symlinkSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

import { test, expect } from "bun:test";
import { Engines, type EngineAdapter } from "../src/engines";
import { DesktopService, desktopAvailability } from "../src/desktop-service";
import { DesktopAdapter } from "../src/adapter";
import { desktopEngine, codexEngine } from "../src/builtins";
import { Registry, type Device } from "../src/registry";
import { fixture } from "./fixture";

const operator:Device={id:"a",role:"operator",created:0};
const viewer:Device={...operator,role:"viewer"};
function sample(id:string):EngineAdapter {
    return {
        id,name:"Sample",
        allowed:device=>device.role==="operator",
        describe:()=>({status:"online",capabilities:["thread.list"]}),
        rpc:()=>({})
    };
}

test("routing and discovery use the same authorization for every adapter",async()=>{
    const third=sample("example");
    const engines=new Engines([codexEngine(),third]);
    expect(await engines.list(viewer)).toEqual([]);
    expect(engines.get("codex",viewer)).toBeUndefined();
    expect(engines.get("example",viewer)).toBeUndefined();
    expect(engines.get("example",operator)).toBe(third);
    expect(engines.get("unknown",operator)).toBeUndefined();
    expect((await engines.list(operator)).map(e=>e.id)).toEqual(["codex","example"]);
    expect(await new Engines([]).list(operator)).toEqual([]);
});

test("offline adapters do not suppress other engines or leave capabilities enabled",async()=>{
    const broken=sample("unavailable");
    broken.describe=()=>{throw Error("broken")};
    const engines=new Engines([broken,sample("works")]);
    const result=await engines.list(operator);
    expect(result.map(e=>e.status)).toEqual(["offline","online"]);
    expect(result[0].capabilities).toEqual([]);
    expect(()=>new Engines([sample("abc"),sample("abc")])).toThrow();
    for(const id of ["","../pair","demo/abc","user.agent","A","a".repeat(65)]){
        expect(()=>new Engines([sample(id)])).toThrow();
    }
});

test("desktop history is available offline, viewer writes fail at the server",async()=>{
    const f=fixture(), reg=new Registry(":memory:");
    try {
        const grant=reg.claim(reg.issue("viewer"));
        const adapter=desktopEngine(new DesktopService(reg,new DesktopAdapter(f.desktop,()=>false)));
        const entry=(await new Engines([adapter]).list(viewer))[0];
        expect(entry.status).toBe("history");
        const offline=desktopAvailability(new DesktopAdapter(f.desktop,()=>false),true,true);
        expect(offline.capabilities).toContain("message.receipt");
        expect(offline.capabilities).not.toContain("message.submit");
        expect(entry.capabilities).not.toContain("message.submit");
        const call={peer:0,token:grant.token,method:"message/submit",params:{},hasId:true};
        expect(()=>adapter.rpc!(call)).toThrow();
        reg.revoke(grant.id);
        expect(()=>adapter.rpc!({...call,method:"thread/list"})).toThrow();
    }finally{f.close();reg.db.close()}
});

test("AGY completion uses only the writable conversation's project and skill names",()=>{
    const f=fixture();
    try {
        const root=join(f.dir,"workspace");
        mkdirSync(join(root,"src"),{recursive:true});
        writeFileSync(join(root,"src/demo.kt"),"private file text");
        symlinkSync(f.dir,join(root,"outside"));
        writeFileSync(join(f.dir,"config/projects/one.json"),JSON.stringify({
            id:"one",projectResources:{resources:[{folderUri:pathToFileURL(root).href}]}
        }));
        for(const name of ["deploy","hidden"]){
            const skill=join(root,".agents/skills",name);
            mkdirSync(skill,{recursive:true});
            writeFileSync(join(skill,"SKILL.md"),"---\nname: "+name+"\ndisable-slash-command: "+(name==="hidden")+"\n---\nprivate instructions");
        }
        const adapter=new DesktopAdapter(f.desktop,()=>true);
        const call=(method:string,query:string,writable=true,threadId="one")=>
            adapter.rpc(new Map(),method,{threadId,query,root:f.dir},writable);
        expect(desktopAvailability(adapter,true,true).capabilities).toContain("input.paths");
        expect(desktopAvailability(adapter,false,false).capabilities).not.toContain("input.slashSkills");
        expect(call("input/paths","demo")).toEqual({data:[{name:"src/demo.kt"}]});
        expect(call("input/paths","outside")).toEqual({data:[]});
        expect(call("input/slashSkills","")).toEqual({data:[{name:"run-workflow"},{name:"automation"},{name:"deploy"}]});
        expect(()=>call("input/paths","demo",false)).toThrow();
        expect(()=>call("input/slashSkills","",true,"special")).toThrow();
        expect(()=>call("input/paths","demo",true,"unknown")).toThrow();
    }finally{f.close()}
});

test("desktop details, archives and files are scoped to the selected project",()=>{
    const f=fixture(),reg=new Registry(":memory:");
    try{
        const root=join(f.dir,"work");
        mkdirSync(root);
        const file=join(root,"demo.kt");
        writeFileSync(file,"hello");
        writeFileSync(join(root,".env"),"secret");
        symlinkSync(file,join(root,"link"));
        writeFileSync(join(f.dir,"config/projects/one.json"),JSON.stringify({
            id:"one",projectResources:{resources:[{folderUri:pathToFileURL(root).href}]}
        }));
        f.summary.exec("ALTER TABLE conversation_summaries ADD COLUMN parent_conversation_id; ALTER TABLE conversation_summaries ADD COLUMN preview");
        f.summary.exec("UPDATE conversation_summaries SET nesting_depth=1,project_id='one',parent_conversation_id='one' WHERE conversation_id='two'");
        f.summary.exec("UPDATE conversation_summaries SET preview='摘要' WHERE conversation_id='one'");
        f.summary.exec("UPDATE conversations_fts SET archived=1 WHERE conversation_id='special'");
        const a=new DesktopAdapter(f.desktop,()=>true);
        const rpc=(method:string,params:object={})=>a.rpc(new Map(),method,{threadId:"one",...params},true) as any;
        expect(rpc("thread/list").data.map((x:any)=>x.preview)).toEqual(["摘要"]);
        expect(rpc("thread/list",{archived:true}).data.map((x:any)=>x.id)).toEqual(["special"]);
        expect(rpc("desktop/inspect",{section:"agents"}).data[0].thread).toBe("two");
        expect(rpc("thread/resume",{threadId:"two"}).desktopQueue).toBe(false);
        expect(rpc("fs/getMetadata",{path:file}).sizeBytes).toBe(5);
        expect(rpc("fs/readFile",{path:"/__agy_project__/demo.kt"}).dataBase64).toBe("aGVsbG8=");
        for(const path of [join(root,"link"),join(root,".env"),join(f.dir,"config/projects/one.json"),"/etc/passwd"])
            expect(()=>rpc("fs/readFile",{path})).toThrow();
        const viewer=reg.claim(reg.issue("viewer"));
        const service=new DesktopService(reg,a);
        for(const method of ["desktop/inspect","fs/readFile","fs/getMetadata"])
            expect(()=>service.dispatch({type:"rpc",token:viewer.token,hasId:true,method,params:{threadId:"one",path:file},peer:0})).toThrow();
    }finally{reg.db.close();f.close()}
});
