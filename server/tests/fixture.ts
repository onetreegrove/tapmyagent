import { Database } from "bun:sqlite";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { Desktop,version } from "../src/desktop";
import type { Submission } from "../src/continuation";

export function fixture(){
    const dir=mkdtempSync("/tmp/agy9-");
    mkdirSync(join(dir,"config/projects"),{recursive:true});
    mkdirSync(join(dir,"antigravity/conversations"),{recursive:true});
    const summary=new Database(join(dir,"antigravity/conversation_summaries.db"));
    summary.exec(`CREATE TABLE conversation_summaries(conversation_id,project_id,title,last_modified_time,not_fully_idle,status,step_count,source,app_data_dir,nesting_depth);
        CREATE TABLE conversations_fts(conversation_id,chunk_index,user_body,agent_body,user_step_byte_offsets,agent_step_byte_offsets,archived,chunk_first_step,chunk_last_step)`);
    const steps=new Map<string,Database>();
    for(const id of ["one","two","special"]){
        writeFileSync(join(dir,"config/projects",id+".json"),JSON.stringify({
            id,name:"demo",sidecar:id==="special"?{sidecarId:"test"}:undefined,projectResources:{resources:[{folderUri:"file:///tmp"}]}
        }));
        summary.run("INSERT INTO conversation_summaries VALUES(?,?,?,'2026-12-26',0,'CASCADE_RUN_STATUS_IDLE',2,'','antigravity',0)",[id,id,id]);
        summary.run("INSERT INTO conversations_fts VALUES(?,0,?,'answer',?,?,0,0,1)",[id,id,Buffer.from("[[0,0]]"),Buffer.from("[[1,0]]")]);
        const db=new Database(join(dir,"antigravity/conversations",id+".db"));
        db.exec("CREATE TABLE steps(idx,step_type,status); INSERT INTO steps VALUES(0,14,3),(1,15,3)");
        steps.set(id,db);
    }
    const desktop=new Desktop(dir,()=>version,dir);
    const calls:Submission[]=[];
    async function append(req:Submission){
        calls.push(req);
        const id=req.threadId;
        steps.get(id)!.exec("INSERT INTO steps VALUES(2,14,3),(3,101,3),(4,15,3)");
        summary.run("UPDATE conversation_summaries SET step_count=5 WHERE conversation_id=?",[id]);
        summary.run("INSERT INTO conversations_fts VALUES(?,1,?,'已回复',?,?,0,2,4)",[id,req.text+"\n",Buffer.from("[[2,0]]"),Buffer.from("[[4,0]]")]);
        return "submitted" as const;
    }
    return {dir,summary,steps,desktop,append,calls,close(){
        summary.close();for(const db of steps.values())db.close();rmSync(dir,{recursive:true,force:true});
    }};
}
