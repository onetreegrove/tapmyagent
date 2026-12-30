import {test,expect,afterEach} from "bun:test";
import {randomUUID} from "node:crypto";
import {Registry} from "../src/registry";
import {Continuation, type Bridge} from "../src/continuation";
import {DesktopService} from "../src/desktop-service";
import {DesktopAdapter} from "../src/adapter";
import {fixture} from "./fixture";

const cleanup:Array<()=>void>=[];
afterEach(()=>{while(cleanup.length)cleanup.pop()!()});
function setup(){
    const f=fixture();
    const reg=new Registry(":memory:");
    cleanup.push(()=>{reg.db.close();f.close()});
    const device=reg.claim(reg.issue("operator"));
    const bridge:Bridge={online:()=>true,submit:f.append};
    const service=new Continuation(reg.db,f.desktop,bridge);
    const send=(p:any)=>service.rpc(device,"message/submit",p);
    const params={threadId:"one",clientId:randomUUID(),revision:f.desktop.head("one")!.revision,text:"你好\n继续"};
    return {...f,service,params,send,device,bridge,reg};
}

test("operator can resume ordinary threads only; viewers and CLI cannot submit",()=>{
    const {desktop,params,service,device,send,calls,summary,steps}=setup();
    const adapter=new DesktopAdapter(desktop);
    const resume=(w:boolean,id="one")=>adapter.rpc(new Map(),"thread/resume",{threadId:id},w) as any;
    expect(resume(false).inputRevision).toBeUndefined();
    expect(resume(true).inputRevision).toBe(params.revision);
    expect(resume(true,"special").thread.canAcceptDirectInput).toBe(false);
    expect(()=>service.rpc({...device,role:"viewer"},"message/submit",params)).toThrow();
    for(const threadId of ["special","two","missing"])expect(send({...params,threadId}).status).toBe("conflict");
    for(const field of ["source='CLI'","not_fully_idle=1","nesting_depth=1","project_id='two'","last_modified_time='new'"]){
        summary.exec("UPDATE conversation_summaries SET "+field+" WHERE conversation_id='one'");
        expect(send(params).status).toBe("conflict");
        summary.exec("UPDATE conversation_summaries SET source='',not_fully_idle=0,nesting_depth=0,project_id='one',last_modified_time='2026-12-26' WHERE conversation_id='one'");
    }
    summary.exec("UPDATE conversations_fts SET archived=1");
    expect(send(params).status).toBe("conflict");
    summary.exec("UPDATE conversations_fts SET archived=0");
    steps.get("one")!.exec("INSERT INTO steps VALUES(2,14,3)");
    expect(send(params).status).toBe("conflict");
    expect(calls).toHaveLength(0);
});

test("correlation requires exact user step and project; one dispatch per ID across restart",async()=>{
    const {desktop,send,params,calls,summary,reg,device}=setup();
    expect(send(params).status).toBe("sending");
    await Bun.sleep(1);
    const again=new Continuation(reg.db,desktop,{online:()=>true,submit:async()=>{throw Error()}});
    const check=()=>again.rpc(device,"message/receipt",params).status;
    summary.exec("UPDATE conversation_summaries SET project_id='two' WHERE conversation_id='one'");
    expect(check()).toBe("submitted");
    summary.exec("UPDATE conversation_summaries SET project_id='one' WHERE conversation_id='one'");
    summary.run("UPDATE conversations_fts SET user_body='wrong' WHERE chunk_index=1");
    expect(check()).toBe("submitted");
    summary.run("UPDATE conversations_fts SET user_body=? WHERE chunk_index=1",[params.text]);
    expect(check()).toBe("confirmed");
    expect(send(params).status).toBe("confirmed");
    expect(()=>send({...params,text:"other"})).toThrow();
    expect(calls).toHaveLength(1);
    expect(JSON.stringify(reg.db.query("SELECT * FROM agy_delivery").all())).not.toContain("你好");
});

test("ambiguous receipt blocks one thread, independent project still works",async()=>{
    const {send,params,bridge,desktop,calls,append}=setup();
    bridge.submit=async req=>{if(req.threadId==="two")return append(req);throw Error()};
    expect(send(params).status).toBe("sending");
    expect(send({...params,clientId:randomUUID()}).status).toBe("busy");
    await Bun.sleep(1);
    expect(send(params).status).toBe("unknown");
    const second={...params,clientId:randomUUID(),threadId:"two",revision:desktop.head("two")!.revision};
    expect(send(second).status).toBe("sending");
    expect(send(second).status).toBe("confirmed");
    expect(calls).toHaveLength(1);
});

test("unknown receipt fences a late request; offline and invalid messages do not dispatch",()=>{
    const {send,service,device,params,bridge,calls}=setup();
    for(const text of ["","  ","\0","中".repeat(3000)])expect(()=>send({...params,text})).toThrow();
    expect(service.rpc(device,"message/receipt",params).status).toBe("cancelled");
    expect(send(params).status).toBe("cancelled");
    bridge.online=()=>false;
    expect(send({...params,clientId:randomUUID()}).status).toBe("offline");
    expect(calls).toHaveLength(0);
});

test("idle indexing changes the subscription and invalidates stale sends",()=>{
    const {desktop,params,send,summary,calls}=setup();
    const adapter=new DesktopAdapter(desktop);
    const revision=adapter.revision("one",true);
    summary.run("UPDATE conversations_fts SET agent_body='' WHERE conversation_id='one'");
    expect(adapter.revision("one",true)).not.toBe(revision);
    expect(desktop.head("one")).toBeNull();
    expect(send(params).status).toBe("conflict");
    summary.run("UPDATE conversations_fts SET agent_body='revised' WHERE conversation_id='one'");
    expect(desktop.head("one")?.revision).not.toBe(params.revision);
    expect(calls.length).toBe(0);
});

test("failed watch does not interrupt other threads and reports recovery",()=>{
    const {desktop,device,reg,summary,service}=setup();
    const subscriptions=new DesktopService(reg,new DesktopAdapter(desktop),service);
    for(const threadId of ["one","two"])subscriptions.dispatch({
        type:"rpc",token:device.token,peer:1,method:"thread/resume",hasId:true,params:{threadId}
    });
    summary.run("UPDATE conversations_fts SET agent_step_byte_offsets=? WHERE conversation_id='one'",[Buffer.from("bad")]);
    summary.run("UPDATE conversations_fts SET agent_body='updated' WHERE conversation_id='two'");
    expect(subscriptions.dispatch({type:"poll"})).toEqual([
        {peer:1,threadId:"one",state:"unavailable"},{peer:1,threadId:"two",state:"changed"}
    ]);
    summary.run("UPDATE conversations_fts SET agent_step_byte_offsets=? WHERE conversation_id='one'",[Buffer.from("[[1,0]]")]);
    expect(subscriptions.dispatch({type:"poll"})).toEqual([{peer:1,threadId:"one",state:"changed"}]);
});

test("model selection is negotiated and pending work reconciles without manual checks", async()=>{
    const {bridge,send,params,service,calls,reg}=setup();
    expect(send({...params,model:"pro"}).status).toBe("conflict");
    bridge.models=true;
    expect(()=>send({...params,model:"--unexpected"})).toThrow();
    expect(send({...params,model:"flash_lite"}).status).toBe("sending");
    await Bun.sleep(5);
    service.reconcilePending();
    expect(calls[0].model).toBe("flash_lite");
    expect(reg.db.query("SELECT status FROM agy_delivery").get()).toEqual({status:"confirmed"});
    expect(calls.length).toBe(1);
});

test("model is part of request identity across restart, including model omission",async()=>{
    const {bridge,send,params,reg,desktop,device,calls}=setup();
    bridge.models=true;
    const chosen={...params,model:"pro"};
    expect(send(chosen).status).toBe("sending");
    await Bun.sleep(5);
    const restarted=new Continuation(reg.db,desktop,bridge);
    const retry=(p:any)=>restarted.rpc(device,"message/submit",p);
    expect(retry(chosen).status).toBe("confirmed");
    expect(()=>retry(params)).toThrow();
    expect(()=>retry({...chosen,model:"flash"})).toThrow();
    reg.db.run("DELETE FROM agy_request");
    expect(()=>retry(chosen)).toThrow();
    expect(restarted.rpc(device,"message/receipt",params).status).toBe("confirmed");
    expect(calls).toHaveLength(1);
});

test("read and write failures are distinguishable and recovery never replays",async()=>{
    const {send,params,reg,desktop,device,calls,bridge,summary}=setup();
    expect(send(params).status).toBe("sending");
    await Bun.sleep(5);
    const restarted=new Continuation(reg.db,desktop,bridge);
    const check=()=>restarted.rpc(device,"message/receipt",params);
    summary.exec("ALTER TABLE conversations_fts RENAME TO unavailable");
    expect(check().status).toBe("submitted");
    expect(reg.db.query("SELECT failure FROM agy_request").get()).toEqual({failure:"desktop_read"});
    summary.exec("ALTER TABLE unavailable RENAME TO conversations_fts");
    reg.db.exec("CREATE TRIGGER blocked BEFORE UPDATE ON agy_delivery BEGIN SELECT RAISE(ABORT,'busy'); END;");
    expect(check).toThrow();
    expect(reg.db.query("SELECT failure FROM agy_request").get()).toEqual({failure:"receipt_write"});
    reg.db.exec("DROP TRIGGER blocked");
    expect(check().status).toBe("confirmed");
    expect(calls).toHaveLength(1);
});

import receiptCases from "../../tests/contracts/receipts.json";
import liveCases from "../../tests/contracts/live-steps.json";

test("shared receipt contract after one confirmed pro submission",async()=>{
    const {reg,desktop,bridge,params,device,send,calls}=setup();
    bridge.models=true;
    const original={...params,model:"pro"};
    expect(send(original).status).toBe("sending");
    await Bun.sleep(5);
    const other=reg.claim(reg.issue("operator"));
    let current=new Continuation(reg.db,desktop,bridge);
    expect(current.rpc(device,"message/receipt",original).status).toBe("confirmed");
    for(const testCase of receiptCases){
        if(testCase.restart)current=new Continuation(reg.db,desktop,bridge);
        const request:any={...original,...testCase.patch};
        if(testCase.omitModel)delete request.model;
        const run=()=>current.rpc(testCase.otherDevice?other:device,testCase.method,request);
        if(testCase.expected==="error")expect(run).toThrow();
        else expect(run().status).toBe(testCase.expected);
        expect(calls).toHaveLength(testCase.sends);
    }
    expect(reg.db.query("SELECT count(*) AS n FROM agy_request WHERE created>0").get()).toEqual({n:3});
});

test("shared live step layouts preserve published history on failure",()=>{
    const {desktop,summary,steps}=setup();
    summary.exec("UPDATE conversation_summaries SET status='CASCADE_RUN_STATUS_RUNNING' WHERE conversation_id='one'");
    const row=desktop.catalog().threads.find(t=>t.id==="one")!;
    const db=steps.get("one")!;
    expect(desktop.historySnapshot(row).historyPartial).toBe(true);
    db.exec("ALTER TABLE steps ADD COLUMN step_payload BLOB");
    const published=desktop.historySnapshot(row);
    expect(published.historyPartial).toBe(false);
    for(const sample of liveCases){
        db.run("DELETE FROM steps WHERE idx>=2");
        db.run("INSERT INTO steps VALUES(2,?,3,?)",[sample.type,Buffer.from(sample.hex,"hex")]);
        const snapshot=desktop.historySnapshot(row);
        expect(snapshot.historyPartial).toBe(sample.partial);
        if(sample.partial)expect(snapshot.turns).toEqual(published.turns);
    }
});
