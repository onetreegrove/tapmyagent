import {test,expect} from "bun:test";
import {DesktopAdapter} from "../src/adapter";
import {Continuation} from "../src/continuation";
import {DesktopQuota, modelLimits, localUsage} from "../src/desktop-quota";
import {DesktopService} from "../src/desktop-service";
import {Registry} from "../src/registry";
import {fixture} from "./fixture";

const report={response:"never forward raw data",command:{name:"usage",data:{groups:[
    {name:"Gemini Models",description:"hidden",buckets:[
        {window:"5h",remaining_fraction:0,reset_time:"bad"},
        {window:"weekly",remaining_fraction:.896823,reset_time:"2026-12-29T11:24:45Z"},
    ]},
    {name:"Claude and GPT models",buckets:[{window:"weekly",remaining_fraction:1}]},
]}}};

test("official usage is whitelisted and maps fractions and optional reset times",()=>{
    const limits=modelLimits(report);
    expect(limits["agy:Gemini Models"].primary).toEqual({windowDurationMins:10080,usedPercent:10.32,resetsAt:1798543485});
    expect(limits["agy:Gemini Models"].secondary?.usedPercent).toBe(100);
    expect(limits["agy:Gemini Models"].secondary?.resetsAt).toBeUndefined();
    expect(limits["agy:Claude and GPT models"].primary?.usedPercent).toBe(0);
    expect(JSON.stringify(limits)).not.toContain("hidden");
    expect(JSON.stringify(limits)).not.toContain("never forward");
});

test("unknown, missing and invalid quotas cannot fabricate zero or full availability",()=>{
    for(const fraction of [null,undefined,-.1,1.5,Infinity,"0.9"]){
        const groups=[{name:"Unknown",buckets:[{window:"weekly",remaining_fraction:fraction},{window:"other",remaining_fraction:.2}]}];
        expect(()=>modelLimits({command:{name:"usage",data:{groups}}})).toThrow();
    }
    expect(()=>modelLimits({command:{name:"login"}})).toThrow();
});

test("coalesces reads and preserves actual timestamps on cache hits, manual refresh and errors",async()=>{
    const f=fixture();
    try{
        let calls=0,now=Date.parse("2027-02-03");
        const reader=new DesktopQuota(new DesktopAdapter(f.desktop),async()=>{
            if(++calls===3)throw Error("unavailable");
            return report;
        },()=>now);
        const [one,two]=await Promise.all([reader.get(false),reader.get(true)]);
        expect(one).toBe(two);
        now+=10000;
        expect(await reader.get(false)).toBe(one);
        expect((await reader.get(true)).updatedAt).toBe(one.updatedAt+10);
        now+=61000;
        await expect(reader.get(false)).rejects.toThrow("unavailable");
        expect((await reader.get(false)).updatedAt).toBe(one.updatedAt+71);
        expect(calls).toBe(4);
    }finally{f.close()}
});

test("only operator RPCs may query usage, including after revocation while waiting",async()=>{
    const f=fixture(),reg=new Registry(":memory:");
    try{
        const viewer=reg.claim(reg.issue("viewer")),operator=reg.claim(reg.issue("operator"));
        const adapter=new DesktopAdapter(f.desktop,()=>false);
        let calls=0;
        const service=new DesktopService(reg,adapter,new Continuation(reg.db,f.desktop,{online:()=>false,submit:f.append}),
            new DesktopQuota(adapter,async()=>{calls++;return report}));
        const q={type:"rpc" as const,method:"desktop/quota",params:{},hasId:true,token:viewer.token,peer:1};
        expect((service.dispatch({type:"describe",operator:false}) as {capabilities:string[]}).capabilities).not.toContain("desktop.quota");
        expect(()=>service.dispatch(q)).toThrow();
        expect(()=>service.dispatch({...q,token:operator.token,hasId:false})).toThrow();
        expect(calls).toBe(0);
        const result=service.dispatch({...q,token:operator.token});
        reg.revoke(operator.id);
        await expect(result as Promise<unknown>).rejects.toThrow("撤销");
    }finally{reg.db.close();f.close()}
});

test("30-day estimate uses generation timestamps, omits tools and skips corrupt metadata",async()=>{
    const f=fixture();
    try{
        const now=Date.parse("2026-12-29T12:00:00Z");
        const db=f.steps.get("one")!;
        db.exec("ALTER TABLE steps ADD COLUMN metadata");
        const row=(day:number)=>{
            let sec=Math.floor((now-day*86400000)/1000);
            const bytes=[];
            while(sec>=128){bytes.push(128+(sec%128));sec=Math.floor(sec/128)}
            return Buffer.from([10,bytes.length+2,8,...bytes,sec,74,10,16,40,24,7,40,2,72,3,80,4]);
        };
        for(const [idx,kind,value] of [[2,15,row(4)],[3,15,row(4)],[4,15,row(31)],[5,132,row(4)],[6,15,Buffer.from([1])]] as const)
            db.run("INSERT INTO steps VALUES(?,?,3,?)",[idx,kind,value]);
        const result=await localUsage(new DesktopAdapter(f.desktop),now);
        expect(result.partial).toBe(true);
        expect(result.dailyUsageBuckets.map(v=>v.tokens)).toEqual([98]);
    }finally{f.close()}
});
