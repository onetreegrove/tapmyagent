import {expect, test} from "bun:test";
import {join} from "node:path";
import {mkdirSync, writeFileSync} from "node:fs";
import {fixture} from "./fixture";
import {generations, inspect} from "../src/desktop-details";
import {configNames, skillCatalog} from "../src/desktop-input";

const raw=(...v:number[])=>Buffer.from(v);
function segment(key:number,data:string|Buffer){
    const bytes=Buffer.from(data);
    if(bytes.length>=128)throw Error("oversized fixture");
    return Buffer.concat([raw(key*8+2,bytes.length),bytes]);
}

test("estimates require matching output counters and skip malformed metadata",()=>{
    const generation=(output:number)=>segment(1,Buffer.concat([
        segment(4,raw(16,40,24,output,40,2,72,3,80,4))
    ]));
    expect(generations([{data:generation(8)},{data:raw(1,0)}])).toEqual([]);
    expect(generations([{data:generation(7)}])[0].detail).toEqual("输入 40 · 缓存 2 · 输出 7");
});

test("tool summaries omit command arguments, report failures and group file edits",()=>{
    const f=fixture();
    try {
        const db=f.steps.get("one")!;
        db.exec("ALTER TABLE steps ADD COLUMN metadata; ALTER TABLE steps ADD COLUMN error_details");
        const path=join(f.dir,"ok.ts");
        for(const idx of [2,3,4]){
            const msg=idx===4?segment(2,"run_command"):segment(2,"edit_file");
            const args=idx===4?{CommandLine:"secret"}:{Path:path,Target:"a",Replacement:"b"};
            const metadata=segment(4,Buffer.concat([msg,segment(3,JSON.stringify(args))]));
            db.run("INSERT INTO steps VALUES(?,132,?,?,?)",[idx,idx===4?7:3,metadata,idx===4?segment(2,"file does not exist"):null]);
        }
        const threads=f.desktop.catalog().threads;
        const details=(section:string)=>inspect(f.desktop,threads.find(t=>t.id==="one")!,threads,[f.dir],section).data;
        expect(details("changes").map(x=>x.path)).toEqual([path]);
        expect(JSON.stringify(details("steps"))).not.toContain("secret");
        expect(details("steps")[0].detail).toBe("未找到资源");
        const dir=join(f.dir,"antigravity/brain/one");
        mkdirSync(dir,{recursive:true});
        writeFileSync(join(dir,"walkthrough.md"),"done");
        writeFileSync(join(dir,"private.json"),"secret");
        expect(details("artifacts").map(x=>x.title)).toEqual(["walkthrough.md"]);
    }finally{f.close()}
});

test("custom skill roots and MCP metadata expose only selected fields",()=>{
    const f=fixture();
    try{
        const dir=join(f.dir,"extra/example");
        mkdirSync(dir,{recursive:true});
        writeFileSync(join(dir,"SKILL.md"),"---\nname: example\ndescription: Demo\n---\nsecret");
        writeFileSync(join(f.dir,"config/skills.json"),JSON.stringify({entries:[{path:join(f.dir,"extra")}]}));
        writeFileSync(join(f.dir,"config/mcp_config.json"),JSON.stringify({mcpServers:{demo:{env:{KEY:"secret"}}}}));
        expect(skillCatalog(f.dir,[])).toEqual([{title:"example",detail:"全局技能 · Demo"}]);
        expect(configNames(f.dir)).toEqual([{title:"demo",detail:"MCP · 已配置"}]);
    }finally{f.close()}
});
