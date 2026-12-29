import {execFile} from "node:child_process";
import {accessSync, constants} from "node:fs";
import {homedir} from "node:os";
import {join} from "node:path";
import {read} from "./desktop";
import type {DesktopAdapter} from "./adapter";
import {stepUsage} from "./desktop-details";

export function quotaCli(){
    // launchd's PATH doesn't include the official per-user install directory.
    return [join(homedir(),".local/bin/agy"),"/opt/homebrew/bin/agy","/usr/local/bin/agy"].find(path=>{
        try{accessSync(path,constants.X_OK);return true}catch{return false}
    });
}

function queryCli(){
    const cli=quotaCli();
    if(!cli)throw Error("未安装 AGY CLI");
    return new Promise<unknown>((resolve,reject)=>{
        execFile(cli,["usage","--json"],{cwd:homedir(),timeout:18000,maxBuffer:512*1024,encoding:"utf8"},
            (error,stdout)=>{
                // CLI diagnostics and output may contain account identifiers.
                if(!error)try{resolve(JSON.parse(stdout));return}catch{}
                reject(Error("AGY 额度查询失败，请在 Mac 检查 agy usage --json"));
            });
    });
}

type Window={usedPercent:number,windowDurationMins:number,resetsAt?:number};
type Group={limitName:string,primary?:Window,secondary?:Window};
export function modelLimits(result:any){
    const groups=result?.command?.data?.groups;
    const limits:Record<string,Group>={};
    if(result?.command?.name==="usage" && Array.isArray(groups))for(const group of groups.slice(0,16)){
        const name=group?.name;
        if(typeof name!=="string" || !name.trim() || name.length>96 || /[\x00-\x1f]/.test(name) || !Array.isArray(group.buckets))continue;
        const limit:Group={limitName:name.trim()};
        for(const b of group.buckets){
            const fraction=b?.remaining_fraction;
            if(!Number.isFinite(fraction) || fraction<0 || fraction>1)continue;
            if(b.window!=="weekly" && b.window!=="5h")continue;
            const weekly=b.window==="weekly";
            const reset=typeof b.reset_time==="string"?Date.parse(b.reset_time):NaN;
            limit[weekly?"primary":"secondary"]={
                usedPercent:Math.round((1-fraction)*10000)/100,
                windowDurationMins:weekly?10080:300,
                resetsAt:reset>0?Math.floor(reset/1000):undefined,
            };
        }
        if(limit.primary || limit.secondary)limits["agy:"+limit.limitName]=limit;
    }
    if(!Object.keys(limits).length)throw Error("AGY CLI 未提供模型额度百分比");
    return limits;
}

function day(d:Date){
    return [d.getFullYear(),String(d.getMonth()+1).padStart(2,"0"),String(d.getDate()).padStart(2,"0")].join("-");
}

// Local activity across all model groups. Never use token counts to derive quota.
export async function localUsage(adapter:DesktopAdapter,now:number){
    const since=new Date(now);
    since.setHours(0,0,0,0);
    since.setDate(since.getDate()-29);
    const totals=new Map<string,number>();
    const threads=adapter.catalog().threads.filter(t=>t.updatedAt>=since.getTime()/1000);
    let partial=false;
    const deadline=Date.now()+3000;
    for(const thread of threads){
        if(Date.now()>deadline){partial=true;break}
        try{
            const entries=read(join(adapter.source.base,"antigravity/conversations",thread.id+".db"),db=>{
                const counts=new Map<string,number>();
                const rows=db.query<{metadata:Uint8Array},[]>("SELECT metadata FROM steps WHERE step_type=15 AND length(metadata)<=131072 ORDER BY idx DESC LIMIT 10001");
                let seen=0;
                for(const row of rows.iterate()){
                    if(++seen>10000 || (seen%100===0 && Date.now()>deadline)){partial=true;break}
                    const usage=stepUsage(row.metadata);
                    if(!usage || usage.at*1000<since.getTime() || usage.at*1000>now)continue;
                    const key=day(new Date(usage.at*1000));
                    counts.set(key,(counts.get(key)??0)+usage.tokens);
                }
                return counts;
            });
            for(const [date,n] of entries)totals.set(date,(totals.get(date)??0)+n);
        }catch{partial=true}
        // Let live controls and polling proceed between databases.
        await new Promise<void>(resolve=>setImmediate(resolve));
    }
    return {dailyUsageBuckets:[...totals].sort(([a],[b])=>a.localeCompare(b)).map(([startDate,tokens])=>({startDate,tokens})),partial};
}

export class DesktopQuota {
    private active?:Promise<Snapshot>;
    private cached?:Snapshot;
    constructor(private adapter:DesktopAdapter,private query=queryCli,private now=Date.now){}
    get(force:boolean){
        if(this.active)return this.active;
        if(this.cached && this.now()-this.cached.updatedAt*1000<(force?5000:60000))return Promise.resolve(this.cached);
        this.active=this.fetch().finally(()=>{this.active=undefined});
        return this.active;
    }
    private async fetch(){
        const rateLimitsByLimitId=modelLimits(await this.query());
        const time=this.now();
        const history=await localUsage(this.adapter,time).catch(()=>undefined);
        return this.cached={rateLimitsByLimitId,updatedAt:Math.floor(time/1000),history};
    }
}
type Snapshot={rateLimitsByLimitId:ReturnType<typeof modelLimits>,updatedAt:number,history?:Awaited<ReturnType<typeof localUsage>>};
