import {expect, test} from "bun:test";
import {ActivityIndex, activityStream} from "../src/activity";
import type {Channel} from "../src/engines";

const calendar={zoneId:"Asia/Shanghai",dayStarts:[100,75,50,25]};
const thread = (n:number, cwd:string, projectId?:string) => ({
    id:String(n), name:"demo "+n, preview:"", updatedAt:n, cwd, projectId, turns:["omitted"]
});
const project = (id:string, ...paths:string[]) => ({id,name:"demo",roots:paths.map(path=>({path}))});
function source(threads:any[], projects?:any[]) {
    const index=new ActivityIndex(async (method,p:any)=>{
        const start=Number(p.cursor??0);
        const src=method==="project/list" ? projects! : threads.filter(t=>!!t.archived===p.archived);
        const end=start+Math.min(p.limit,7);
        return {data:src.slice(start,end),nextCursor:end<src.length ? String(end):null};
    },projects!==undefined);
    return {list:(p:object)=>index.list({...calendar,...p})};
}

test("catalog includes empty and old projects even if one directory owns the entire first page",async()=>{
    const rows=Array.from({length:129},(_,i)=>thread(i+1,"/active"));
    const index=source([...rows,thread(0,"/other/old")],[project("a","/active"),project("z","/empty")]);
    const first=await index.list({focusId:"0"});
    expect(first.projects!.map(g=>[g.key,g.count])).toEqual([["p:a",129],["d:/other/old",1],["p:z",0]]);
    expect(first.data.length).toBe(50);
    expect(first.data[0]).not.toHaveProperty("turns");
    expect(first.focus!.id).toBe("0");
    const one=await index.list({groupKey:"p:a",limit:20});
    const two=await index.list({groupKey:"p:a",limit:20,cursor:one.nextCursor});
    expect(two.data[0].id).toBe("109");
    expect((await index.list({cursor:first.nextCursor})).data[0].id).toBe("79");
    await expect(index.list({groupKey:"d:/other/old",cursor:one.nextCursor})).rejects.toThrow();
    expect((await index.list({searchTerm:"other"})).data.map(t=>t.id)).toEqual(["0"]);
});

test("canonical ID takes priority and ambiguous directories never merge same-named projects",async()=>{
    const idx=source([thread(3,"/same","one"),thread(2,"/same"),thread(1,"/different")],
        [project("one","/same"),project("two","/same","/different")]);
    expect((await idx.list(calendar)).data.map(t=>t.projectKey)).toEqual(["p:one","d:/same","p:two"]);
});

test("thread-only engine supports stable pagination, archives, focus, refresh and tied timestamps",async()=>{
    const rows=[thread(1,"/a/z"),thread(2,"/b/z"),{...thread(3,"/a/z"),recencyAt:1},{...thread(7,"/z"),archived:true}];
    const idx=source(rows);
    const page=await idx.list({limit:2});
    expect(page.projects!.map(g=>g.key)).toEqual(["d:/b/z","d:/a/z"]);
    expect(page.data.map(t=>t.id)).toEqual(["2","1"]);
    rows.push(thread(4,"/new"));
    expect((await idx.list({refresh:true})).projects!.length).toBe(3);
    expect(await idx.list({cursor:page.nextCursor})).toMatchObject({reset:true,data:[]});
    expect((await idx.list({archived:true})).data.map(t=>t.id)).toEqual(["7"]);
    expect((await idx.list({searchTerm:"DEMO 1"})).projects![0].count).toBe(1);
});

test("rejects loops and coalesces concurrent reads without caching failures",async()=>{
    let fail=true,calls=0;
    const idx=new ActivityIndex(async()=>{calls++;return {data:[],nextCursor:fail?"repeat":null}},false);
    await expect(idx.list(calendar)).rejects.toThrow();
    fail=false;
    await Promise.all([idx.list(calendar),idx.list(calendar)]);
    expect(calls).toBe(3);
});

test("stream RPC isolates index replies while passing through notifications and reverse calls",async()=>{
    const out:any[]=[];
    let rpc!:Channel;
    const pipe=activityStream(c=>{
        rpc=c;
        return {write(line){
            const q=JSON.parse(line);
            if(q.method==="thread/list"){
                c.send(JSON.stringify({id:q.id,result:{data:[thread(2,"/app")]}}));
                c.send(JSON.stringify({id:q.id,result:{data:[]}}));
            }
        },close(){}};
    },{send(line){out.push(JSON.parse(line))},close(){}},false);
    pipe.write(JSON.stringify({method:"initialized"}));
    pipe.write(JSON.stringify({method:"activity/list",id:12,params:calendar}));
    rpc.send(JSON.stringify({method:"thread/started"}));
    rpc.send(JSON.stringify({method:"requestApproval",id:12}));
    await Bun.sleep(10);
    expect(out.map(q=>q.method??q.result.data[0].projectKey)).toEqual(["thread/started","requestApproval","d:/app"]);
    pipe.close();
});

test("time catalog spans all pages; cursors and draft membership are independent of visible rows",async()=>{
    const rows=Array.from({length:120},(_,i)=>thread(100+i,"/a"));
    const idx=source([...rows,...[99,75,74,50,49,25,24,0].map(n=>thread(n,"/b"))]);
    const first=await idx.list({draftIds:["0","not-in-history","100"],focusId:"50"});
    expect(first.data.every(t=>t.timeKey==="t:today")).toBe(true);
    expect(first.times!.map(t=>[t.key,t.count])).toEqual([
        ["t:today",120],["t:yesterday",2],["t:week",2],["t:month",2],["t:older",2]
    ]);
    expect(first.missingDraftIds).toEqual(["not-in-history"]);
    expect(first.focus?.timeKey).toBe("t:week");
    const today=await idx.list({groupKey:"t:today",limit:20});
    const yesterday=await idx.list({groupKey:"t:yesterday",limit:1});
    expect((await idx.list({groupKey:"t:yesterday",cursor:yesterday.nextCursor})).data[0].id).toBe("75");
    expect((await idx.list({groupKey:"t:today",cursor:today.nextCursor})).data[0].id).toBe("199");
    for(const mismatch of [{groupKey:"d:/a"},{groupKey:"t:older"},{searchTerm:"a"},{archived:true},{dayStarts:[101,75,50,25]}]){
        await expect(idx.list({groupKey:"t:today",cursor:today.nextCursor,...mismatch})).rejects.toThrow();
    }
    expect((await idx.list({searchTerm:"demo 75"})).times).toEqual([{key:"t:yesterday",count:1}]);
    expect((await idx.list({dayStarts:[110,75,50,25]})).times![0].count).toBe(110);
    await expect(idx.list({dayStarts:[1,2,3,4]})).rejects.toThrow();
    await expect(idx.list({groupKey:"t:unknown"})).rejects.toThrow();
});

test("refresh during a scan waits for a fresh snapshot and batches later invalidations", async()=>{
    let release!:()=>void;
    const gate=new Promise<void>(resolve=>{release=resolve});
    let calls=0;
    const idx=new ActivityIndex(async()=>{
        const revision=++calls;
        if (revision === 1) await gate;
        return {data:[thread(revision,"/a")]};
    },false);
    const old=idx.list({...calendar,refresh:true});
    const next=idx.list({...calendar,refresh:true});
    const other=idx.list({...calendar,refresh:true});
    release();
    const [a,b,c]=await Promise.all([old,next,other]);
    expect(calls).toBe(2);
    expect(a.data[0].id).toBe("1");
    expect(b.data[0].id).toBe("2");
    expect(b.snapshotId).toBe(c.snapshotId);
    expect((await idx.list(calendar)).snapshotId).toBe(b.snapshotId);
    expect((await idx.list({...calendar,refresh:true})).data[0].id).toBe("3");
});

test("a failed scan cannot swallow a queued refresh", async()=>{
    let requests=0;
    const idx=new ActivityIndex(async()=>{
        if (++requests === 1) throw Error("failed");
        return {data:[thread(2,"/b")]};
    },false);
    const failed=idx.list(calendar);
    const after=idx.list({...calendar,refresh:true});
    await expect(failed).rejects.toThrow();
    expect((await after).data[0].id).toBe("2");
});

test("reordering across the page boundary invalidates both group cursors and group first reads",async()=>{
    const rows=Array.from({length:21},(_,i)=>thread(120+i,"/one"));
    const idx=source(rows);
    const page=await idx.list({groupKey:"t:today",limit:20});
    const projects=await idx.list({groupKey:"d:/one",limit:20});
    rows[0].updatedAt=200;
    const fresh=await idx.list({refresh:true});
    for (const [groupKey,initial] of [["t:today",page],["d:/one",projects]] as const) {
        expect(await idx.list({groupKey,cursor:initial.nextCursor})).toMatchObject({reset:true});
        expect(await idx.list({groupKey,snapshotId:initial.snapshotId})).toMatchObject({reset:true});
        const p=await idx.list({groupKey,snapshotId:fresh.snapshotId,limit:20});
        const q=await idx.list({groupKey,cursor:p.nextCursor});
        expect(p.data[0].id).toBe("120");
        expect([...p.data,...q.data].map(t=>t.id)).toEqual(fresh.data.map(t=>t.id));
    }
    expect(await source(rows).list({groupKey:"d:/one",cursor:projects.nextCursor})).toMatchObject({reset:true});
});

test("project search derives count, time and order from matching threads",async()=>{
    const rows=[thread(10,"/a"),thread(50,"/b"),{...thread(100,"/a"),name:"unrelated"}];
    const idx=source(rows);
    expect((await idx.list({searchTerm:"demo"})).projects!.map(g=>[g.path,g.count,g.lastActiveAt]))
        .toEqual([["/b",1,50],["/a",1,10]]);
    expect((await idx.list({})).projects![0].lastActiveAt).toBe(100);
});

test("search scans only public messages, resumes once and respects project and draft scope",async()=>{
    const index=new ActivityIndex(async(method,p:any)=>{
        if(method==="thread/list") return {data:[thread(1,"/app"),thread(2,"/other"),thread(3,"/app")]};
        expect(p.threadId).toBe("1");
        const n=Number(p.cursor??0);
        return {data:[{id:"t"+n,items:[{type:"reasoning",text:"needle"},
            {type:"userMessage",id:"u",content:[{type:"text",text:n===8?"my Needle":"hi"}]}]}],
            nextCursor:String(n+1)};
    },false);
    const first=await index.search({text:true,query:"needle",ids:["1","2"],project:"d:/app"});
    expect(first).toMatchObject({data:[],checked:0,total:1});
    const last=await index.search({cursor:first.nextCursor});
    expect(last).toMatchObject({checked:1,total:1,skipped:0,nextCursor:null,data:[{itemId:"u",turnId:"t8",snippet:"my Needle"}]});
    await expect(index.search({cursor:first.nextCursor})).rejects.toThrow();
});

test("refresh reuses page cursors only for an unchanged snapshot",async()=>{
    const rows=[thread(1,"/app"),thread(2,"/app")];
    const idx=source(rows);
    const first=await idx.list({limit:1});
    const refresh={refresh:true,knownSnapshot:first.snapshotId};
    expect((await idx.list(refresh)).snapshotId).toBe(first.snapshotId);
    expect((await idx.list({cursor:first.nextCursor})).data[0].id).toBe("1");
    rows.push(thread(3,"/app"));
    expect((await idx.list(refresh)).snapshotId).not.toBe(first.snapshotId);
});
