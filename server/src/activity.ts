import type { Channel, Stream } from "./engines";

type Read = (method: string, params: object) => Promise<any>;
type Project = {
    key: string, projectId: string | null, name: string, path: string, folders: string[],
    count: number, lastActiveAt: number
};
type Summary = {
    id: string, cwd: string, name?: string, preview: string, projectId?: string | null,
    status?: {type:string,activeFlags?:string[]},
    recencyAt?: number, updatedAt: number, projectKey: string, projectName: string
};
const time = (row: Summary) => row.recencyAt ?? row.updatedAt;
const compare = (a: string, b: string) => a === b ? 0 : a < b ? -1 : 1;
const basename = (path: string) => path.split(/[\\/]/).filter(Boolean).at(-1) || path || "未分组";

async function all(read: Read, method: string, params: object) {
    const rows = new Map<string, any>();
    const cursors = new Set<string>();
    let cursor: string | undefined;
    do {
        const page = await read(method, {...params, cursor, limit: 100});
        if (!Array.isArray(page?.data)) throw Error("引擎列表无效");
        for (const row of page.data) {
            if (typeof row.id !== "string" || !row.id) throw Error("引擎列表缺少 ID");
            if (rows.has(row.id)) continue;
            if (method === "thread/list") {
                // Keep only list metadata. A runtime may include history in its thread objects.
                const {turns, ...summary} = row;
                rows.set(row.id, summary);
            } else rows.set(row.id, row);
        }
        cursor = page.nextCursor;
        if (cursor != null) {
            if (typeof cursor !== "string" || !cursor || cursors.has(cursor)) throw Error("引擎分页游标无效");
            cursors.add(cursor);
        }
    } while (cursor != null);
    return [...rows.values()];
}

async function index(read: Read, nativeProjects: boolean, archived: boolean) {
    const [catalog, threads] = await Promise.all([
        nativeProjects ? all(read, "project/list", {sortKey:"recencyAt", sortDirection:"desc"}) : [],
        all(read, "thread/list", {archived, sortKey:"recency_at", sortDirection:"desc"})
    ]);
    const groups = new Map<string, Project>();
    const roots = new Map<string, Project | null>();
    function add(id:string | null, path:string, folders:string[], name?:string): Project {
        const key = id ? "p:" + id : "d:" + path;
        const group = {key, projectId:id, name:name?.trim() || basename(path), path, folders, count:0, lastActiveAt:0};
        groups.set(key, group);
        return group;
    }
    for (const project of catalog) {
        const paths = [...new Set<string>(project.roots.map((r:{path:string}) => r.path).filter(Boolean))];
        const group = add(project.id, paths[0] || "", paths, project.name);
        for (const path of paths) roots.set(path, roots.has(path) ? null : group);
    }
    for (const t of threads) {
        if (typeof t.cwd !== "string" || !Number.isFinite(time(t))) throw Error("会话摘要无效");
        // Explicit membership wins. Never guess between two projects sharing a root.
        const group = t.projectId ? groups.get("p:" + t.projectId) ?? add(t.projectId,t.cwd,[t.cwd]) :
            roots.get(t.cwd) ?? groups.get("d:" + t.cwd) ?? add(null,t.cwd,t.cwd ? [t.cwd] : []);
        t.projectKey = group.key;
        t.projectName = group.name;
        group.count++;
        group.lastActiveAt = Math.max(group.lastActiveAt, time(t));
    }
    return {
        snapshotId: crypto.randomUUID(),
        threads: (threads as Summary[]).sort((a,b) => time(b)-time(a) || compare(a.id,b.id)),
        projects: [...groups.values()].sort((a,b) => b.lastActiveAt-a.lastActiveAt || compare(a.key,b.key))
    };
}

// The phone supplies local midnight boundaries (today, yesterday, six and
// twenty-nine dates ago). Their actual distances change with daylight saving.
const timeKeys = ["t:today","t:yesterday","t:week","t:month","t:older"];
function calendar(p:any) {
    const {zoneId, dayStarts} = p;
    if (typeof zoneId !== "string" || !zoneId || zoneId.length > 128 ||
        !Array.isArray(dayStarts) || dayStarts.length !== 4 ||
        !dayStarts.every((v:unknown,i:number) => Number.isSafeInteger(v) && (!i || dayStarts[i-1] >= Number(v)))) {
        throw Error("本地日期范围无效");
    }
    return (at:number) => {
        const position = at > 0 ? dayStarts.findIndex((start:number) => at >= start) : -1;
        return timeKeys[position < 0 ? 4 : position];
    };
}

// A peer owns its snapshots. Permissions, queries and cursors never cross engine connections.
export class ActivityIndex {
    private snapshots = new Map<boolean, Awaited<ReturnType<typeof index>>>();
    private loading = new Map<boolean, {
        read: ReturnType<typeof index>, next?: ReturnType<typeof index>
    }>();
    constructor(private read: Read, private nativeProjects: boolean) {}

    private start(archived:boolean, known?:string) {
        const read = index(this.read, this.nativeProjects, archived).then(snapshot => {
            const old = this.snapshots.get(archived);
            if (old && known===old.snapshotId &&
                JSON.stringify(old.threads)===JSON.stringify(snapshot.threads) &&
                JSON.stringify(old.projects)===JSON.stringify(snapshot.projects)) return old;
            this.snapshots.set(archived, snapshot);
            return snapshot;
        });
        const slot = {read};
        this.loading.set(archived, slot);
        const done = () => {
            if (this.loading.get(archived) === slot) this.loading.delete(archived);
        };
        read.then(done, done);
        return read;
    }

    private snapshot(archived:boolean, refresh:boolean, known?:string) {
        const pending = this.loading.get(archived);
        if (pending) {
            // A refresh arriving after a scan started may describe a newer mutation.
            // Combine those invalidations into one subsequent scan, even on failure.
            if (refresh && !pending.next) {
                const rescan = () => this.start(archived,known);
                pending.next = pending.read.then(rescan, rescan);
            }
            return pending.next ?? pending.read;
        }
        const old = this.snapshots.get(archived);
        if (old && !refresh) return Promise.resolve(old);
        return this.start(archived,known);
    }

    // One bounded search per socket. Continuation tokens refer to a frozen list of
    // authorized summaries, never to arbitrary paths or client-supplied turn IDs.
    private scan?: {
        token:string, query:string, rows:Summary[], text:boolean, offset:number, skipped:number,
        cursor?:string, seen:Set<string>, busy:boolean, expires:number
    };

    async search(p:any) {
        let scan=this.scan;
        if(p.cursor!=null) {
            if(!scan || scan.busy || scan.token!==p.cursor || scan.expires<Date.now()) throw Error("搜索已过期，请重试");
        } else {
            const query=typeof p.query==="string" ? p.query.trim().toLowerCase() : "";
            if(query.length>256 || (p.text && !query) ||
                (p.ids!=null && (!Array.isArray(p.ids) || p.ids.some((id:unknown)=>typeof id!=="string"))))
                throw Error("搜索条件无效");
            const {threads,projects}=await this.snapshot(p.archived===true,false);
            const ids=p.ids==null ? null : new Set<string>(p.ids);
            const projectMatches=new Set(projects.filter(x=>[x.name,...x.folders].some(s=>s.toLowerCase().includes(query))).map(x=>x.key));
            const rows=threads.filter(t=>(!ids || ids.has(t.id)) && (!p.project || p.project===t.projectKey)
                && (!p.running || t.status?.type==="active")
                && (p.text || !query || projectMatches.has(t.projectKey) ||
                    [t.name,t.preview].some(field=>field?.toLowerCase().includes(query))));
            scan={token:"",query,rows,text:p.text===true,offset:0,skipped:0,seen:new Set(),busy:false,expires:0};
            this.scan=scan;
        }
        scan.busy=true;
        const data=[];
        try {
            // Yield between small batches. Cancelling on Android stops further reads.
            const until=Date.now()+30000;
            for(let budget=scan.text?8:40;budget>0 && scan.offset<scan.rows.length;budget--){
                if (this.scan!==scan || Date.now()>=until) break;
                const t=scan.rows[scan.offset];
                const hit={id:t.id,title:t.name || t.preview?.slice(0,120) || "未命名会话",project:t.projectName};
                if(!scan.text) data.push(hit);
                else try {
                    // Match exactly what the conversation renders. Do not request
                    // full tool outputs, reasoning or hidden work logs for search.
                    const page=await this.read("thread/turns/list",{
                        threadId:t.id,itemsView:"summary",sortDirection:"desc",limit:20,cursor:scan.cursor
                    });
                    if(!Array.isArray(page?.data)) throw Error();
                    let found=false;
                    for(const turn of page.data) {
                        for(const item of turn.items ?? []) {
                            const body=item.type==="agentMessage" && item.phase!=="commentary" ? item.text :
                                item.type==="userMessage" ? item.content?.filter((c:any)=>c.type==="text").map((c:any)=>c.text).join("\n") : null;
                            if(typeof body!=="string")continue;
                            const at=body.toLowerCase().indexOf(scan.query);
                            if(at<0)continue;
                            data.push({...hit,turnId:turn.id,itemId:item.id,
                                snippet:body.slice(Math.max(0,at-42),at+scan.query.length+65)});
                            found=true;
                            break;
                        }
                        if(found)break;
                    }
                    if(!found && page.nextCursor!=null) {
                        const next=page.nextCursor;
                        if(typeof next!=="string" || !next || scan.seen.has(next))throw Error();
                        scan.seen.add(next);
                        scan.cursor=next;
                        continue;
                    }
                } catch { scan.skipped++; }
                scan.offset++;
                scan.cursor=undefined;
                scan.seen.clear();
            }
            const more=scan.offset<scan.rows.length;
            scan.expires=Date.now()+300000;
            scan.token=crypto.randomUUID();
            if(!more && this.scan===scan)this.scan=undefined;
            return {data,checked:scan.offset,total:scan.rows.length,skipped:scan.skipped,nextCursor:more?scan.token:null};
        } finally {scan.busy=false}
    }

    async list(p:any) {
        const {limit=50, groupKey, searchTerm="", cursor, focusId, draftIds=[]} = p;
        if (!Number.isInteger(limit) || limit<1 || limit>100 || typeof searchTerm!=="string" ||
            !Array.isArray(draftIds) || !draftIds.every(id => typeof id==="string") ||
            (groupKey!=null && typeof groupKey!=="string")) throw Error("分页参数错误");
        const timeKey = calendar(p);
        const archived = p.archived===true;
        const query = searchTerm.trim().toLowerCase();
        const scope = JSON.stringify([archived, groupKey ?? null, query, p.zoneId, p.dayStarts]);
        const {threads,projects,snapshotId} = await this.snapshot(archived, p.refresh===true, p.knownSnapshot);
        const reset = {snapshotId, reset:true, data:[], nextCursor:null};
        if (p.snapshotId != null && p.snapshotId !== snapshotId) return reset;
        if (groupKey!=null && !timeKeys.includes(groupKey) && !projects.some(g=>g.key===groupKey))
            throw Error("分组不存在，请刷新");
        const matching = (text:string) => text.toLowerCase().includes(query);
        const projectMatches = new Set(projects.filter(g => matching(g.name) ||
            g.folders.some(matching)).map(g => g.key));
        const rows = threads.filter(t => (groupKey==null || groupKey===t.projectKey || groupKey===timeKey(time(t))) &&
            (!query || projectMatches.has(t.projectKey) || matching(t.name?.trim() || t.preview || "")));
        let start = 0;
        if (cursor != null) {
            const [key, version, at, id] = JSON.parse(cursor);
            if (scope!==key || !Number.isFinite(at) || typeof id!=="string") throw Error("会话游标无效");
            if (version!==snapshotId) return reset;
            while (start<rows.length && (time(rows[start])>at || time(rows[start])===at && rows[start].id<=id)) start++;
        }
        // Never mutate the cached rows: two requests can use different local calendars.
        const annotate = (t:Summary) => ({...t,timeKey:timeKey(time(t))});
        const data = rows.slice(start,start+limit).map(annotate);
        const end = data.at(-1);
        const nextCursor = end && start+data.length<rows.length ? JSON.stringify([scope,snapshotId,time(end),end.id]) : null;
        if (groupKey!=null || cursor!=null) return {snapshotId,data,nextCursor};
        const counts = new Map<string,number>();
        const lastMatch = new Map<string,number>();
        const missing = new Set<string>(draftIds);
        for (const t of rows) {
            for (const key of [t.projectKey,timeKey(time(t))]) counts.set(key,(counts.get(key) || 0)+1);
            // Rows are newest first. Only matching conversations determine search order.
            if (!lastMatch.has(t.projectKey)) lastMatch.set(t.projectKey,time(t));
            missing.delete(t.id);
        }
        const focus = focusId && rows.find(t=>t.id===focusId);
        return {
            snapshotId, data, nextCursor, focus:focus ? annotate(focus) : null,
            missingDraftIds:!archived && !query ? [...missing] : [],
            times:timeKeys.filter(k=>counts.has(k)).map(key=>({key,count:counts.get(key)!})),
            projects:projects.filter(g=>counts.has(g.key) || !archived && projectMatches.has(g.key))
                .map(g=>({...g,count:counts.get(g.key) || 0,lastActiveAt:lastMatch.get(g.key) ?? 0}))
                .sort((a,b)=>b.lastActiveAt-a.lastActiveAt || compare(a.key,b.key))
        };
    }
}

// Multiplex private list requests on the existing initialized runtime, preserving notifications
// and reverse requests. Only responses with one of our IDs are consumed.
export function activityStream(open:(channel:Channel)=>Stream, channel:Channel, nativeProjects:boolean):Stream {
    const prefix = "activity-" + crypto.randomUUID() + "-";
    let seq = 0, ready = false, closed = false;
    const replies = new Map<string,(result?:any)=>void>();
    const upstream = open({
        close:channel.close,
        send(line) {
            if (line.includes(prefix)) {
                const q=JSON.parse(line);
                if (!q.method && typeof q.id==="string" && q.id.startsWith(prefix)) {
                    // Never forward a private reply, even if the caller already timed out.
                    replies.get(q.id)?.(q.result);
                    return;
                }
            }
            channel.send(line);
        }
    });
    const activity = new ActivityIndex((method,params)=>new Promise((resolve,reject)=>{
        if (closed) return reject(Error("引擎连接已断开"));
        const id = prefix + seq++;
        const timer = setTimeout(()=>finish(), 15000);
        function finish(result?:any) {
            replies.delete(id);
            clearTimeout(timer);
            if (result) resolve(result); else reject(Error("无法读取引擎活动列表"));
        }
        replies.set(id,finish);
        try { upstream.write(JSON.stringify({id,method,params})); } catch { finish(); }
    }),nativeProjects);
    return {
        write(line) {
            const q=JSON.parse(line);
            if (q.method==="initialized") ready=true;
            if (q.method!=="activity/list" && q.method!=="activity/search") return upstream.write(line);
            if (!ready || q.id==null) throw Error("引擎未初始化");
            const reply = q.method==="activity/search" ? activity.search(q.params ?? {}) : activity.list(q.params ?? {});
            reply.then(result=>channel.send(JSON.stringify({id:q.id,result})),
                ()=>channel.send(JSON.stringify({id:q.id,error:{code:-32010,message:"无法读取会话目录，请刷新重试"}})));
        },
        close() {
            closed=true;
            for (const finish of replies.values()) finish();
            upstream.close();
        }
    };
}
