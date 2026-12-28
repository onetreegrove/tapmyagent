import { Desktop, running } from "./desktop";
import { createHash } from "node:crypto";
const signature=(x:unknown)=>createHash("sha256").update(JSON.stringify(x)).digest("hex");
function page<T>(rows:T[], p:any){
    const offset=Number(p.cursor??0),limit=Math.min(Number(p.limit??50),100);
    if(!Number.isSafeInteger(offset)||offset<0||!Number.isSafeInteger(limit)||limit<=0)throw Error("分页参数错误");
    return {data:rows.slice(offset,offset+limit),nextCursor:offset+limit<rows.length?String(offset+limit):null};
}
export const hello={platformFamily:"unix",platformOs:"macos",codexHome:"",userAgent:"tapmyagent/1"};
export class DesktopAdapter {
    private cached?:ReturnType<Desktop["catalog"]>;
    private at=0;
    constructor(readonly source:Desktop,readonly isRunning=running){}
    catalog(){
        if(!this.cached||Date.now()-this.at>1400){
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
        const turns=this.source.history(thread);
        let agyRevision:string|undefined;
        if(writable && thread.status.type==="idle"){
            try{
                const head=this.source.head(thread.id,false);
                const last=turns.at(-1)?.items.at(-1);
                if(head && head.step===thread.stepCount && head.cwd===thread.cwd &&
                    last?.type==="agentMessage" && last.id==="step-"+(head.step-1) &&
                    last.text===head.reply)agyRevision=head.revision;
            }catch{ /* publish read-only until all desktop indexes agree */ }
        }
        return {turns,agyRevision,revision:signature([thread,writable,agyRevision,turns])};
    }
    revision(id:string,writable=false){
        const row=this.catalog().threads.find(t=>t.id===id);
        return row ? this.snapshot(row,writable).revision : null;
    }
    rpc(watch:Map<string,string>,method:string,p:any,writable=false,bridge=false){
        if(method==="initialize"){
            this.catalog();
            return bridge ? {...hello,agyBridge:4,desktopContinuation:true} : {...hello,agyBridge:3,desktopReadOnly:true};
        }
        if(method==="initialized")return {};
        if(method==="agy/projects"){
            const {projects,threads}=this.catalog();
            return {desktopOnline:this.isRunning(),continuation:writable,projects:projects.map(x=>({...x,count:threads.filter(t=>t.cwd===x.path).length})),
                threads,readOnly:!writable};
        }
        if(method==="agy/options")return {choices:[],remembered:"",defaultMode:"",readOnly:true};
        if(method==="thread/list"){
            const q=String(p.searchTerm||"").toLowerCase();
            const rows=p.archived||p.ancestorThreadId?[]:this.catalog().threads.filter(t=>
                (!p.cwd||t.cwd===p.cwd)&&(!p.includedThreadIds||p.includedThreadIds.includes(t.id))&&
                (!q||(t.name+" "+t.cwd).toLowerCase().includes(q)));
            if(p.sortDirection==="asc")rows.reverse();
            return page(rows,p);
        }
        if(method==="thread/loaded/list")return page(this.catalog().threads.filter(t=>t.status.type==="active"||watch.has(t.id)).map(t=>t.id),p);
        if(["model/list","skills/list","thread/backgroundTerminals/list","thread/queue/list"].includes(method))return {data:[]};
        if(method==="account/read")return {account:null};
        if(method==="thread/goal/get")return {goal:null};
        if(method==="thread/unsubscribe"){watch.delete(p.threadId);return {status:"unsubscribed"}}
        if(!["thread/read","thread/resume","thread/turns/list","thread/items/list"].includes(method))throw Error("AGY 桌面仅支持查看");
        const thread=this.row(p.threadId);
        if(method==="thread/read")return {thread};
        if(method==="thread/resume"){
            const {turns,agyRevision,revision}=this.snapshot(thread,writable);
            if(!watch.has(thread.id) && watch.size>=32)throw Error("已达到会话订阅上限");
            watch.set(thread.id,revision);
            return {thread:{...thread,canAcceptDirectInput:!!agyRevision},agyRevision,cwd:thread.cwd,modelProvider:"agy-desktop",initialTurnsPage:page(turns.reverse(),p.initialTurnsPage||{})};
        }
        const turns=this.source.history(thread);
        if(method==="thread/turns/list")return page(turns.reverse(),p);
        const t=turns.find(t=>t.id===p.turnId);
        if(!t)throw Error("找不到此回合");
        return page(t.items.map((item:any)=>({item,turnId:t.id})),p);
    }
}
