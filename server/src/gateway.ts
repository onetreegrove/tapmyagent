import { readFileSync, lstatSync } from "node:fs";
import { join } from "node:path";
import type { ServerWebSocket } from "bun";
import { ActivityIndex, activityStream } from "./activity";
import { Registry } from "./registry";
import { Engines, type EngineAdapter, type Stream } from "./engines";
import { builtins } from "./builtins";
import { host, port, tlsDirectory, stateDirectory as state } from "./config";
export { host, port, tlsDirectory, state };

export function secret(path:string){
    const s=lstatSync(path);
    if(!s.isFile()||s.uid!==process.getuid!()||(s.mode&0o077))throw Error("本机文件权限错误");
    return readFileSync(path);
}

type Client={
    route:string, token:string, peer:number, init:boolean,
    adapter?:EngineAdapter, stream?:Stream, activity?:ActivityIndex, subscribed?:string
};
type Peer=ServerWebSocket<Client>;

export function serve(reg:Registry,engines:Engines,config:{
    host:string,port:number,key:Buffer,cert:Buffer
}){
    let nextPeer=1;
    const peers=new Set<Peer>();
    function transmit(ws:Peer,s:string){
        if(ws.readyState===1 && ws.send(s)===0)ws.close(1013,"resync");
    }
    function send(ws:Peer,obj:unknown){transmit(ws,JSON.stringify(obj))}
    function authorized(d:Client){
        if(d.route==="/pair")return reg.valid(d.token);
        const device=reg.find(d.token);
        return !!device && (d.route==="/gateway" || !!d.adapter && engines.get(d.adapter.id,device)===d.adapter);
    }
    const server=Bun.serve<Client>({
        hostname:config.host,port:config.port,development:false,tls:{cert:config.cert,key:config.key},
        maxRequestBodySize:1024,
        fetch(req,server){
            const url=new URL(req.url),route=url.pathname;
            const token=/^Bearer ([a-f0-9]{32}|[a-f0-9]{64})$/.exec(req.headers.get("authorization")||"")?.[1];
            const data:Client={route,token:token||"",peer:nextPeer++,init:false};
            const id=/^\/engines\/([a-z0-9_-]+)$/.exec(route)?.[1];
            if(id&&token){
                const device=reg.find(token);
                if(device)data.adapter=engines.get(id,device);
            }
            if(req.method!=="GET"||!token||url.search||req.headers.has("origin")||!authorized(data))
                return new Response("Unauthorized",{status:401});
            if(peers.size>=24)return new Response("Busy",{status:503});
            if(!server.upgrade(req,{data}))return new Response("Upgrade required",{status:400});
        },
        websocket:{
            maxPayloadLength:42*1024*1024,idleTimeout:120,backpressureLimit:48*1024*1024,closeOnBackpressureLimit:true,
            open(ws){
                peers.add(ws);
                const d=ws.data;
                try{
                    if (d.adapter?.open) d.stream=activityStream(d.adapter.open,{
                        send:line=>{
                            if(ws.readyState===1 && authorized(d))transmit(ws,line);
                            else ws.close(1008,"revoked");
                        },
                        close:()=>ws.close(1011,"engine unavailable")
                    },!!d.adapter.nativeProjects);
                    if (d.adapter?.rpc) {
                        const adapter=d.adapter;
                        d.activity=new ActivityIndex(async (method,params)=>{
                            if (!authorized(d) || ws.readyState!==1) throw Error("设备已断开");
                            return adapter.rpc!({peer:d.peer,token:d.token,method,params,hasId:true});
                        },!!adapter.nativeProjects);
                    }
                }catch{ws.close(1011,"engine unavailable")}
            },
            close(ws){
                peers.delete(ws);
                const d=ws.data;
                d.stream?.close();
                try{d.adapter?.forget?.(d.peer)}catch{ /* adapter already stopped */ }
            },
            async message(ws,raw){
                const d=ws.data;
                if(typeof raw!=="string"||!authorized(d)){ws.close(1008,"expired");return}
                if(d.stream){
                    try{d.stream.write(raw)}catch{ws.close(1013,"reconnect")}
                    return;
                }
                let q;
                try{
                    if(raw.length>65536)throw Error();
                    q=JSON.parse(raw);
                    if(!q.method||(!d.init&&q.method!=="initialize"))throw Error();
                    let result;
                    if(q.method==="activity/search" && d.activity && q.id!=null) {
                        result=await d.activity.search(q.params??{});
                    }else if(q.method==="activity/list" && d.activity && q.id!=null) {
                        result=await d.activity.list(q.params??{});
                    }else if(d.adapter?.rpc){
                        result=await d.adapter.rpc({peer:d.peer,token:d.token,method:q.method,params:q.params??{},hasId:q.id!=null});
                        if(q.method==="initialize")result={protocol:"agent-v1",engineId:d.adapter.id};
                    }else if(q.method==="initialize"){
                        result={protocol:"gateway-v1",channel:d.route.slice(1)};
                    }else if(q.method==="initialized")return;
                    else if(d.route==="/pair" && q.method==="device/pair" && q.id!=null){
                        // Claim exactly once. Discovery uses the durable device credential afterwards.
                        result=reg.claim(d.token);
                    }else if(d.route==="/gateway" && q.method==="engines/list" && q.id!=null){
                        const list=await engines.list(reg.find(d.token)!);
                        if(q.params?.subscribe===true)d.subscribed=JSON.stringify(list);
                        result={engines:list};
                    }else throw Error();
                    if(d.route!=="/pair" && !authorized(d)){ws.close(1008,"revoked");return}
                    d.init=true;
                    if(q.id!=null)send(ws,{id:q.id,result});
                }catch(e){
                    const message=e instanceof Error&&/^[\u4e00-\u9fa5]|^AGY /.test(e.message)?e.message:"请求失败，请检查配对或服务版本";
                    if(q?.id!=null)send(ws,{id:q.id,error:{code:-32010,message}});
                    else ws.close(1008,"bad request");
                }
            }
        }
    });
    const polling=new Set<EngineAdapter>();
    let ticks=0;
    function refresh(only?:EngineAdapter){
        const subscribers=new Map<EngineAdapter,Map<number,Peer>>();
        if(!only)++ticks;
        for(const ws of peers){
            try{
                const d=ws.data;
                if(!authorized(d)){ws.close(1008,"revoked");continue}
                if(only && d.adapter!==only)continue;
                if(!only && d.subscribed!==undefined && ticks%10===0){
                    const previous=d.subscribed;
                    void engines.list(reg.find(d.token)!).then(list=>{
                        const current=JSON.stringify(list);
                        if(!peers.has(ws)||!authorized(d)||previous!==d.subscribed||current===previous)return;
                        d.subscribed=current;
                        send(ws,{method:"engines/changed",params:{engines:list}});
                    }).catch(()=>ws.close(1011,"catalog unavailable"));
                }
                if(!d.adapter?.poll)continue;
                if(!subscribers.has(d.adapter))subscribers.set(d.adapter,new Map());
                subscribers.get(d.adapter)!.set(d.peer,ws);
            }catch{ws.close(1011,"registry unavailable")}
        }
        for(const [adapter,group] of subscribers){
            if(polling.has(adapter))continue;
            polling.add(adapter);
            void Promise.resolve().then(()=>adapter.poll!()).then(changes=>{
                for(const {peer,threadId,state} of changes){
                    const ws=group.get(peer);
                    if(ws && authorized(ws.data))send(ws,{method:"thread/changed",params:{threadId,state}});
                }
            }).catch(()=>{
                for(const ws of group.values())ws.close(1011,"sync unavailable");
            }).finally(()=>polling.delete(adapter));
        }
    }
    // Bind TLS before starting any worker that owns a local socket.
    engines.start(refresh);
    const timer=setInterval(refresh,800);
    timer.unref();
    return {port:server.port,async stop(){
        clearInterval(timer);
        server.stop(true);
        await engines.stop();
    }};
}
if(import.meta.main){
    process.umask(0o077);
    const registry=new Registry(join(state,"devices.sqlite"));
    const config={host,port,key:secret(join(tlsDirectory,"tls.key")),cert:secret(join(tlsDirectory,"tls.pem"))};
    const gateway=serve(registry,new Engines(builtins()),config);
    for(const sig of ["SIGINT","SIGTERM"])process.once(sig,()=>{
        setTimeout(()=>process.exit(1),5000).unref();
        void gateway.stop().finally(()=>process.exit(0));
    });
}
