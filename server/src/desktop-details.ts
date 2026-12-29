import { constants, closeSync, fstatSync, lstatSync, openSync, readSync, readdirSync, realpathSync } from "node:fs";
import { homedir } from "node:os";
import { join, resolve, relative, isAbsolute } from "node:path";
import { read, type Desktop } from "./desktop";
import { automations, skillCatalog, configNames, desktopSuggestions } from "./desktop-input";

type Entry={title:string,detail?:string,path?:string,thread?:string};
type Thread=ReturnType<Desktop["catalog"]>["threads"][number];

// Decode only the specific metadata fields observed on the pinned desktop version.
// No tool stdout, command arguments, binary blobs or private reasoning leave the worker.
export function wire(data:Uint8Array|undefined){
    const fields=new Map<number,Uint8Array|number>();
    if(!data)return fields;
    let pos=0;
    function integer(){
        let v=0;
        for(let n=0;n<10 && pos<data!.length;n++){
            const b=data![pos++];
            v+=(b&127)*2**(7*n);
            if(!(b&128))return v;
        }
        throw Error("不完整的步骤元数据");
    }
    while(pos<data.length){
        const tag=integer(), key=Math.floor(tag/8);
        if(!key)throw Error("无效字段");
        switch(tag%8){
            case 0:fields.set(key,integer());break;
            case 1:pos+=8;break;
            case 5:pos+=4;break;
            case 2:{
                const size=integer(),start=pos;pos+=size;
                fields.set(key,data.subarray(start,pos));break;
            }
            default:throw Error("未知字段类型");
        }
        if(pos>data.length)throw Error("不完整的步骤");
    }
    return fields;
}
type Fields=ReturnType<typeof wire>;
function bytes(f:Fields,k:number){const v=f.get(k);return typeof v==="number"?undefined:v}
function str(f:Fields,k:number){return new TextDecoder().decode(bytes(f,k))}
function count(f:Fields,k:number){
    const n=f.get(k);
    return typeof n==="number" && Number.isSafeInteger(n) && n>=0 && n<1e8?n:0;
}
function tokenCounts(usage:Fields){
    const input=count(usage,2),output=count(usage,3),cached=count(usage,5);
    if(input+cached>0 && output>0 && count(usage,9)+count(usage,10)===output)return {input,output,cached};
}
export function stepUsage(metadata:Uint8Array){
    try{
        const fields=wire(metadata),at=wire(bytes(fields,1)).get(1),usage=tokenCounts(wire(bytes(fields,9)));
        if(typeof at==="number" && Number.isSafeInteger(at) && usage)
            return {at,tokens:usage.input+usage.cached+usage.output};
    }catch{/* Unknown step schema: omit the estimate. */}
}
function modelId(meta:Fields){
    const id=str(meta,19);
    return /^[a-zA-Z0-9_.:-]{1,128}$/.test(id)?id:undefined;
}
export function recentModel(source:Desktop,thread:Thread){
    try{
        return read(join(source.base,"antigravity/conversations",thread.id+".db"),db=>{
            const row=db.query<{data:Uint8Array},[]>("SELECT data FROM gen_metadata WHERE length(data)<=262144 ORDER BY idx DESC LIMIT 1").get();
            if(row)return modelId(wire(bytes(wire(row.data),1)));
        });
    }catch{/* An unknown model must not prevent opening the conversation. */}
}
export function generations(rows:{data:Uint8Array}[]){
    let model="",input=0,output=0,cached=0,used=0,window=0,samples=0;
    for(const {data} of rows)try{
        const meta=wire(bytes(wire(data),1));
        model=modelId(meta)??model;
        const usage=wire(bytes(meta,4)),ctx=wire(bytes(wire(bytes(meta,9)),10));
        if(count(ctx,4)>0 && count(ctx,1)<=count(ctx,4)){used=count(ctx,1);window=count(ctx,4)}
        const counts=tokenCounts(usage);
        if(counts){
            input+=counts.input;output+=counts.output;cached+=counts.cached;samples++;
        }
    }catch{/* omit unrecognized generations */}
    const items:Entry[]=[];
    if(model)items.push({title:"最近生成模型",detail:model});
    if(samples)items.push({title:"Token 估算 · "+samples+" 次生成",detail:"输入 "+input+" · 缓存 "+cached+" · 输出 "+output});
    if(window && used)items.push({title:"上下文剩余估算",detail:(window-used)+" / "+window});
    return items;
}
const allowed=(path:string)=>!path.split("/").some(n=>n.startsWith(".")||/[\x00-\x1f]/.test(n)) &&
    !/\.(pem|key|p12|pfx|jks|keystore|sqlite|db)$/i.test(path);
function within(root:string,file:string){
    const rel=relative(root,file);
    return !!rel && !isAbsolute(rel) && allowed(rel);
}
export function desktopFile(roots:string[],file:string,content:boolean){
    if(typeof file!=="string" || !isAbsolute(file) || file.split("/").includes(".."))throw Error("无效文件路径");
    for(const root of roots){
        if(!isAbsolute(root) || resolve(root)==="/" || !within(root,file))continue;
        try{
            const base=realpathSync(root),target=resolve(base,relative(root,file));
            if(base==="/" || base===homedir() || lstatSync(root).isSymbolicLink() || !within(base,target) || realpathSync(target)!==target)continue;
            const fd=openSync(target,constants.O_RDONLY|constants.O_NONBLOCK|constants.O_NOFOLLOW);
            try{
                const s=fstatSync(fd);
                if(!s.isFile() || s.nlink!==1 || realpathSync(target)!==target)continue;
                const check=lstatSync(target);
                if(check.ino!==s.ino || check.dev!==s.dev)continue;
                if(!content)return {isFile:true,isDirectory:false,isSymlink:false,createdAtMs:Math.trunc(s.birthtimeMs),
                    modifiedAtMs:Math.trunc(s.mtimeMs),sizeBytes:s.size};
                if(s.size>30*1024*1024)throw Error();
                const buf=Buffer.alloc(s.size);
                let offset=0;
                while(offset<s.size){
                    const n=readSync(fd,buf,offset,s.size-offset,offset);
                    if(!n)throw Error();
                    offset+=n;
                }
                return {dataBase64:buf.toString("base64")};
            }finally{closeSync(fd)}
        }catch{/* never expose filesystem errors or outside paths */}
    }
    throw Error("文件不可读取，请检查项目范围、文件类型及大小");
}
export const artifactRoot=(source:Desktop,id:string)=>join(source.base,"antigravity/brain",id);
export function inspect(source:Desktop,thread:Thread,threads:Thread[],roots:string[],section:string,query=""):{data:Entry[]}{
    const brain=artifactRoot(source,thread.id);
    const data:Entry[]=[];
    if(section==="files"){
        if(!query)return {data};
        const results=desktopSuggestions(source.base,roots,false,query);
        for(const {name} of results.data){
            if(name.endsWith("/"))continue;
            const path=isAbsolute(name)?name:join(roots[0],name);
            if(roots.some(r=>within(r,path)))data.push({title:name.split("/").at(-1)!,detail:name,path});
        }
    }else if(section==="automations"){
        data.push(...automations(source.base,threads));
    }else if(section==="resources"){
        data.push(...skillCatalog(source.base,roots),...configNames(source.base));
    }else if(section==="agents"){
        for(const t of threads)if(t.projectId===thread.projectId && (t.parentThreadId===thread.id || t.id===thread.parentThreadId)){
            data.push({title:(t.id===thread.parentThreadId?"父会话":"子代理")+" · "+(t.agentNickname||t.name),
                detail:(t.status.type==="active"?"运行中":"空闲")+" · "+t.preview,thread:t.id});
        }
    }else if(section==="artifacts"){
        try{
            for(const e of readdirSync(brain,{withFileTypes:true})){
                if(e.isFile() && allowed(e.name) && /\.(md|txt|html|pdf|png|jpe?g|webp)$/i.test(e.name))
                    data.push({title:e.name,path:join(brain,e.name),detail:"桌面产物"});
            }
        }catch{/* no artifacts */}
    }else if(section==="steps" || section==="changes" || section==="stats"){
        if(section==="stats")data.push({title:thread.stopped?"已终止":thread.status.type==="active"?"运行中":"空闲",detail:thread.stepCount+" 个桌面步骤"});
        read(join(source.base,"antigravity/conversations",thread.id+".db"),db=>{
            if(section==="stats"){
                const rows=db.query<any,[]>("SELECT data FROM gen_metadata WHERE length(data)<32768 ORDER BY idx DESC LIMIT 2000").all();
                data.push(...generations(rows.reverse()));
                return;
            }
            const seen=new Set<string>();
            for(const row of db.query<any,[]>("SELECT idx,step_type,status,substr(metadata,1,131072) AS meta,substr(error_details,1,8192) AS error FROM steps WHERE step_type=132 OR error_details IS NOT NULL ORDER BY idx DESC LIMIT 500").iterate()){
                try{
                    const tool=wire(bytes(wire(row.meta),4));
                    let name=str(tool,2);
                    if(!/^[\w.-]{1,96}$/.test(name))name="工具";
                    const error=row.error?str(wire(row.error),2):"";
                    const status=row.error?"失败":row.status===3?"完成":row.status===7?"未完成":"状态待确认";
                    const reason=/timeout|timed out|deadline/i.test(error)?"超时":/permission|denied/i.test(error)?"权限不足":
                        /cancel/i.test(error)?"已取消":/not found|does not exist/i.test(error)?"未找到资源":row.error?"请在桌面查看错误详情":"";
                    let path:string|undefined,change="";
                    if(["edit_file","write_file","read_file"].includes(name)){
                        const args=JSON.parse(str(tool,3));
                        if(name==="read_file" && row.status===3 && !row.error && typeof args.Path==="string" &&
                            /\/skills\/[^/]+\/SKILL\.md$/.test(args.Path))change=" · 已读取技能说明";
                        if(typeof args.Path==="string" && roots.some(r=>within(r,args.Path)))path=args.Path;
                        if(name==="edit_file" && path && section==="changes"){
                            const changes=Array.isArray(args.Edits)?args.Edits:[args];
                            const lines=(key:string)=>changes.reduce((sum:number,e:any)=>sum+(typeof e[key]==="string"&&e[key]?e[key].split("\n").length:0),0);
                            change=" · 替换前 "+lines("Target")+" 行 → "+lines("Replacement")+" 行";
                        }
                    }
                    if(section==="changes"){
                        if(!path || name==="read_file" || row.status!==3 || row.error || seen.has(path))continue;
                        seen.add(path);
                    }
                    data.push({title:"#"+row.idx+" · "+name+" · "+status+change,detail:reason||path||"",path});
                }catch{/* skip unknown metadata */}
            }
        });
    }else throw Error("未知详情类型");
    return {data:data.slice(0,500)};
}
