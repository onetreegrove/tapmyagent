import type { DesktopLive } from "./desktop-live";
import { inspect, desktopFile, artifactRoot, recentModel } from "./desktop-details";
import { desktopSuggestions } from "./desktop-input";
import { Desktop, running } from "./desktop";
import { createHash } from "node:crypto";
const signature=(x:unknown)=>createHash("sha256").update(JSON.stringify(x)).digest("hex");
function page<T>(rows:T[], p:any){
    const offset=Number(p.cursor??0),limit=Math.min(Number(p.limit??50),100);
    if(!Number.isSafeInteger(offset)||offset<0||!Number.isSafeInteger(limit)||limit<=0)throw Error("分页参数错误");
    return {data:rows.slice(offset,offset+limit),nextCursor:offset+limit<rows.length?String(offset+limit):null};
}

export class DesktopAdapter {
    private cached?:ReturnType<Desktop["catalog"]>;
    private at=0;
    constructor(readonly source:Desktop,readonly isRunning=running,readonly live?:DesktopLive){}
    invalidate(){this.cached=undefined}
    catalog(){
        if(!this.cached||Date.now()-this.at>700){
            this.cached=this.source.catalog();this.at=Date.now();
        }
        return this.cached;
    }
    private row(id:string){
        const row=this.catalog().threads.find(s=>s.id===id);
        if(!row)throw Error("桌面会话不可用");
        return row;
    }
    private snapshot(thread:ReturnType<DesktopAdapter["row"]>,writable:boolean){
        const {turns,historyPartial}=this.source.historySnapshot(thread);
        let inputRevision:string|undefined;
        if(writable && !thread.depth && !thread.archived && thread.status.type==="idle"){
            try{
                const head=this.source.head(thread.id,false);
                const last=turns.at(-1)?.items.at(-1);
                if(head && head.step===thread.stepCount && head.cwd===thread.cwd && !thread.stopped){
                    const published=head.stopped
                        ? last?.type==="userMessage" && last.id==="step-"+head.stopped.index &&
                            last.content?.[0]?.text===head.stopped.text
                        : last?.type==="agentMessage" && last.id==="step-"+(head.step-1) &&
                            last.text===head.reply;
                    if(published)inputRevision=head.revision;
                }
            }catch{ /* publish read-only until all desktop indexes agree */ }
        }
        const desktopLive=writable && !thread.archived && !thread.depth && !thread.stopped &&
            this.catalog().projects.some(p=>p.id===thread.projectId && p.ordinary)
            ? this.live?.snapshot(thread.id,thread.status.type==="active"):undefined;
        return {turns,inputRevision,desktopLive,historyPartial,revision:signature([thread,writable,inputRevision,turns,desktopLive,historyPartial])};
    }
    revision(id:string,writable=false){
        const row=this.catalog().threads.find(t=>t.id===id);
        return row ? this.snapshot(row,writable).revision : null;
    }
    rpc(watch:Map<string,string>,method:string,p:any,writable=false){
        if(method==="initialize"){
            this.catalog();
            return {};
        }
        if(method==="initialized")return {};
        if(method==="project/list"){
            const {projects}=this.catalog();
            return page(projects.map(x=>({id:x.id,name:x.name,roots:x.folders.map(path=>({path}))})),p);
        }

        if(["desktop/inspect","fs/getMetadata","fs/readFile"].includes(method)){
            const thread=this.row(p.threadId);
            const {threads,projects}=this.catalog();
            const project=projects.find(x=>x.id===thread.projectId);
            const roots=project?.ordinary?project.folders:[];
            if(method==="desktop/inspect" && p.section==="events")
                return {data:this.live?.history(thread.id)??[]};
            if(method==="desktop/inspect")return inspect(this.source,thread,threads,roots,p.section,p.query);
            const path=typeof p.path==="string" && p.path.startsWith("/__agy_project__/") && roots.length===1?
                roots[0]+"/"+p.path.slice("/__agy_project__/".length):p.path;
            return desktopFile([...roots,artifactRoot(this.source,thread.id)],path,method==="fs/readFile");
        }
        if(method==="input/paths" || method==="input/slashSkills"){
            if(!writable || !this.isRunning())throw Error("当前不可续聊");
            const row=this.row(p.threadId);
            const project=this.catalog().projects.find(x=>x.id===row.projectId);
            if(!project?.ordinary || row.depth || row.archived)throw Error("当前项目不可用");
            return desktopSuggestions(this.source.base,project.folders,method==="input/slashSkills",p.query);
        }
        if(method==="thread/list"){
            const q=String(p.searchTerm||"").toLowerCase();
            const rows=this.catalog().threads.filter(t=>
                !!p.archived===t.archived && (p.ancestorThreadId?t.parentThreadId===p.ancestorThreadId:!t.depth) &&
                (p.projectId===undefined||t.projectId===p.projectId)&&(!p.cwd||t.cwd===p.cwd)&&(!p.includedThreadIds||p.includedThreadIds.includes(t.id))&&
                (!q||(t.name+" "+t.cwd).toLowerCase().includes(q)));
            if(p.sortDirection==="asc")rows.reverse();
            return page(rows,p);
        }
        if(method==="thread/loaded/list")return page(this.catalog().threads.filter(t=>!t.depth && !t.archived && (t.status.type==="active"||watch.has(t.id))).map(t=>t.id),p);
        if(["model/list","skills/list","thread/backgroundTerminals/list","thread/queue/list"].includes(method))return {data:[]};
        if(method==="account/read")return {account:null};
        if(method==="thread/goal/get")return {goal:null};
        if(method==="thread/unsubscribe"){watch.delete(p.threadId);return {status:"unsubscribed"}}
        if(!["thread/read","thread/resume","thread/turns/list","thread/items/list"].includes(method))throw Error("AGY 桌面仅支持查看");
        const thread=this.row(p.threadId);
        if(method==="thread/read")return {thread};
        if(method==="thread/resume"){
            const {turns,inputRevision,revision,desktopLive,historyPartial}=this.snapshot(thread,writable);
            if(!watch.has(thread.id) && watch.size>=32)throw Error("已达到会话订阅上限");
            watch.set(thread.id,revision);
            const project=this.catalog().projects.find(x=>x.id===thread.projectId);
            const desktopQueue=!!project?.ordinary && !thread.depth && !thread.archived && !thread.stopped;
            const desktopModel=writable?recentModel(this.source,thread):undefined;
            return {...(historyPartial?{historyPartial}:{}),thread:{...thread,canAcceptDirectInput:!!inputRevision},inputRevision,desktopQueue,desktopLive,desktopModel,cwd:thread.cwd,modelProvider:"agy-desktop",initialTurnsPage:page(turns.reverse(),p.initialTurnsPage||{})};
        }
        const turns=this.source.history(thread);
        if(method==="thread/turns/list")return page(turns.reverse(),p);
        const t=turns.find(t=>t.id===p.turnId);
        if(!t)throw Error("找不到此回合");
        return page(t.items.map((item:any)=>({item,turnId:t.id})),p);
    }
}
