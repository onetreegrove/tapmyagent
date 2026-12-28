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
