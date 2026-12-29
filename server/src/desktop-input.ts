import { readdirSync, readFileSync, lstatSync, closeSync, fstatSync, openSync, opendirSync, readSync, constants } from "node:fs";
import { homedir } from "node:os";
import { join, isAbsolute, resolve } from "node:path";

// Only expose names and short descriptions, never the skill body or server secrets.
function skillInfo(file:string, fallback:string){
    const fd=openSync(file,constants.O_RDONLY|constants.O_NONBLOCK|constants.O_NOFOLLOW);
    try {
        if(!fstatSync(fd).isFile())return;
        const buf=Buffer.alloc(16384);
        const text=buf.subarray(0,readSync(fd,buf)).toString();
        const header=/^---\r?\n([\s\S]*?)\r?\n---(?:\r?\n|$)/.exec(text);
        if(!header)return;
        const meta=Bun.YAML.parse(header[1]) as Record<string,unknown>;
        if(meta["disable-slash-command"]===true || meta["user-invocable"]===false)return;
        const name=meta.name??fallback;
        if(typeof name==="string" && /^[\p{L}\p{N}_.-]{1,100}$/u.test(name))return {name,description:typeof meta.description==="string"?meta.description.slice(0,400):""};
    } finally {closeSync(fd)}
}

export function desktopSuggestions(base:string,folders:string[],skills:boolean,query:string){
    if(typeof query!=="string" || query.length>128)throw Error("搜索词过长");
    const needle=query.toLowerCase();
    const roots=folders.filter(isAbsolute).slice(0,8);
    if(!skills && !needle)return {data:[]};
    if(skills){
        const names=new Set(["run-workflow","automation"].filter(name=>name.includes(needle)));
        for(const skill of skillCatalog(base,roots,needle))names.add(skill.title);
        return {data:[...names].slice(0,24).map(name=>({name}))};
    }
    const queue=roots.map(root=>({root,path:""}));
    const found=new Set<string>();
    const deadline=performance.now()+100;
    let budget=12000;
    // Bound work in the desktop worker so large trees don't starve receipt polling.
    while(queue.length && budget>0 && found.size<24 && performance.now()<deadline){
        const {root,path}=queue.shift()!;
        let dir;
        try {
            dir=opendirSync(join(root,path));
            while(budget-->0 && found.size<24 && performance.now()<deadline){
                const entry=dir.readSync();
                if(!entry)break;
                const name=entry.name;
                if(name.startsWith(".") || /[\x00-\x1f]/.test(name) || (!entry.isFile() && !entry.isDirectory()))continue;
                if(entry.isDirectory() && ["node_modules","build","dist","target","vendor"].includes(name))continue;
                const relative=path+name+(entry.isDirectory()?"/":"");
                if(entry.isDirectory() && queue.length<1000)queue.push({root,path:relative});
                if(relative.toLowerCase().includes(needle))found.add(roots.length>1?join(root,relative):relative);
            }
        }catch{ /* optional or unavailable folder */ }
        finally{dir?.closeSync()}
    }
    return {data:[...found].sort().map(name=>({name}))};
}

function names(path:string){
    try{return readdirSync(path,{withFileTypes:true}).slice(0,500)}catch{return []}
}
function config(path:string){
    try{
        const stat=lstatSync(path);
        if(stat.isFile() && stat.size<1048576)return JSON.parse(readFileSync(path,"utf8"));
    }catch{/* optional */}
    return {};
}
export function skillCatalog(base:string,roots:string[],needle=""){
    const result=new Map<string,{title:string,detail:string}>();
    const folders=roots.flatMap(r=>[join(r,".agents/skills"),join(r,".agent/skills")]);
    folders.push(join(base,"config/skills"),join(base,"skills"));
    for(const dir of [...roots.map(r=>join(r,".agents")),join(base,"config")]){
        const global=dir===join(base,"config");
        const entries=config(join(dir,"skills.json")).entries;
        if(!Array.isArray(entries))continue;
        for(const e of entries.slice(0,32)){
            if(typeof e?.path!=="string" || e.enabled===false)continue;
            const path=resolve(global?dir:join(dir,".."),e.path.replace(/^~\//,homedir()+"/"));
            if(global || roots.some(r=>path.startsWith(resolve(r)+"/")))folders.push(path);
        }
    }
    for(const plugin of names(join(base,"config/plugins")))if(plugin.isDirectory())
        folders.push(join(base,"config/plugins",plugin.name,"skills"));
    const until=performance.now()+120;
    for(const root of new Set(folders)){
        if(performance.now()>until)break;
        for(const e of names(root)){
            if(performance.now()>until || result.size>=350)break;
            if(!e.isDirectory() && !(root.startsWith(base+"/") && e.isSymbolicLink()))continue;
            try{
                const skill=skillInfo(join(root,e.name,"SKILL.md"),e.name);
                if(skill && skill.name.toLowerCase().includes(needle) && !result.has(skill.name))
                    result.set(skill.name,{title:skill.name,detail:(roots.some(r=>root.startsWith(r+"/"))?"项目":"全局")+"技能 · "+skill.description});
            }catch{/* optional */}
        }
    }
    return [...result.values()];
}
export function configNames(base:string){
    const servers=config(join(base,"config/mcp_config.json")).mcpServers;
    return [
        ...Object.keys(servers||{}).slice(0,80).map(title=>({title,detail:"MCP · "+(servers[title]?.disabled?"已禁用":"已配置")})),
        ...names(join(base,"config/plugins")).filter(e=>e.isDirectory()).map(e=>({title:e.name,detail:"插件目录"}))
    ];
}

// Scheduled Sidecars own their projects. Expose only display metadata and
// links to conversations already visible through the desktop catalog.
export function automations(base:string,threads:ReturnType<import("./desktop").Desktop["catalog"]>["threads"]){
    const rows:{title:string,detail:string,thread?:string}[]=[];
    const root=join(base,"config/sidecars");
    const settings=config(join(base,"config/config.json"))?.sidecars;
    const byProject=new Map<string,typeof threads>();
    for(const t of threads){
        if(t.depth)continue;
        const list=byProject.get(t.projectId)??[];
        if(list.length<5)list.push(t);
        byProject.set(t.projectId,list);
    }
    for(const entry of names(root)){
        if(!entry.isDirectory() || rows.length>=480)continue;
        const spec=config(join(root,entry.name,"sidecar.json"));
        if(spec?.builtin!=="schedule")continue;
        const item=settings?.[entry.name];
        const schedule=Array.isArray(spec.args)?spec.args[0]:undefined;
        const cron=typeof schedule==="string" && /^(?:CRON_TZ=[A-Za-z_+0-9/-]+ )?[0-9*,/ -]{9,100}$/.test(schedule)?schedule:"";
        const title=typeof spec.display_name==="string"?spec.display_name:entry.name;
        rows.push({title:title.slice(0,160),detail:[item?.enabled===true?"已启用":"未启用",cron].filter(Boolean).join(" · ")});
        for(const t of byProject.get(item?.projectId)??[]){
            rows.push({title:"↳ "+t.name,thread:t.id,detail:[t.archived?"已归档":t.stopped?"已终止":
                t.status.type==="active"?"运行中":"空闲",t.updatedAt?new Date(t.updatedAt*1000).toISOString():""].filter(Boolean).join(" · ")});
        }
    }
    return rows;
}
