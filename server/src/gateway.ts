import { DesktopClient } from "./desktop-client";
import { DesktopService, type Change } from "./desktop-service";
import { Continuation } from "./continuation";
import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import { createInterface } from "node:readline";
import { readFileSync, lstatSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import type { ServerWebSocket } from "bun";
import { Registry } from "./registry";
import { DesktopAdapter,hello } from "./adapter";

import { host, port, node, shared, stateDirectory as state } from "./config";
export { host, port, shared, state };
export function secret(path:string){
    const s=lstatSync(path);
    if(!s.isFile()||s.uid!==process.getuid!()||(s.mode&0o077))throw Error("本机文件权限错误");
    return readFileSync(path);
}
type Client={route:string,token:string,up?:ChildProcessWithoutNullStreams,peer:number,init:boolean};
type Peer=ServerWebSocket<Client>;
export function serve(reg:Registry,adapter:DesktopAdapter|null,config:{
    host:string,port:number,key:Buffer,cert:Buffer,continuation?:Continuation
}){
    let nextPeer=1;
    let desktop:DesktopClient | DesktopService;
    const peers=new Set<Peer>();
    function transmit(ws:Peer,s:string){
        if(ws.readyState===1 && ws.send(s)===0)ws.close(1013,"resync");
    }
    function send(ws:Peer,obj:unknown){transmit(ws,JSON.stringify(obj))}
    function authorized(data:Client){
        if(data.route==="/pair")return reg.valid(data.token);
        const device=reg.find(data.token);
        return !!device&&(data.route==="/agy"||device.role==="operator");
    }
    const server=Bun.serve<Client>({
        hostname:config.host,port:config.port,development:false,tls:{cert:config.cert,key:config.key},
        maxRequestBodySize:1024,
        fetch(req,server){
            const url=new URL(req.url),route=url.pathname;
            const token=/^Bearer ([a-f0-9]{32}|[a-f0-9]{64})$/.exec(req.headers.get("authorization")||"")?.[1];
            const data:Client={route,token:token||"",peer:nextPeer++,init:false};
            if(req.method!=="GET"||!token||url.search||req.headers.has("origin")||
                !["/codex","/agy","/pair"].includes(route)||!authorized(data))
                return new Response("Unauthorized",{status:401});
            if(peers.size>=24)return new Response("Busy",{status:503});
            if(!server.upgrade(req,{data}))return new Response("Upgrade required",{status:400});
        },
        websocket:{
            maxPayloadLength:42*1024*1024,idleTimeout:120,backpressureLimit:48*1024*1024,closeOnBackpressureLimit:true,
            open(ws){
                peers.add(ws);
                const d=ws.data;
                if(d.route!=="/codex")return;
                try{
                    const up=d.up=spawn(node,[join(import.meta.dir,"codex.mjs"),shared],{
                        env:{HOME:homedir(),PATH:"/usr/bin:/bin",VOLTA_HOME:join(homedir(),".volta")},stdio:"pipe"
                    });
                    const closed=()=>ws.close(1011,"Codex offline");
                    up.once("exit",closed);
                    up.on("error",closed);
                    up.stdin.on("error",closed);
                    up.stderr.resume();
                    createInterface({input:up.stdout}).on("line",line=>{
                        if(ws.readyState===1&&authorized(d))transmit(ws,line);
                        else up.kill();
                    });
                }catch{ws.close(1011,"Codex offline")}
            },
            close(ws){
                peers.delete(ws);
                ws.data.up?.kill();
                if(ws.data.route==="/agy"){
                    try{desktop.dispatch({type:"forget",peer:ws.data.peer})}catch{ /* worker already stopped */ }
                }
            },
            async message(ws,raw){
                const d=ws.data;
                if(typeof raw!=="string"||!authorized(d)){ws.close(1008,"expired");return}
                if(d.route==="/codex"){
                    if(!d.up || d.up.stdin.writableLength>48*1024*1024 || /[\r\n]/.test(raw))ws.close(1013,"reconnect");
                    else d.up.stdin.write(raw+"\n");
                    return;
                }
                let q;
                try{
                    if(raw.length>65536)throw Error();
                    q=JSON.parse(raw);
                    if(!q.method||(!d.init&&q.method!=="initialize"))throw Error();
                    let result;
                    if(d.route==="/pair"){
                        if(q.method==="initialize")result={...hello,macPair:1};
                        else if(q.method==="initialized")return;
                        else if(q.method==="mac/pair" && q.id!=null)result=reg.claim(d.token);
                        else throw Error();
                    }else{
                        result=await desktop.dispatch({type:"rpc",peer:d.peer,token:d.token,
                            method:q.method,params:q.params??{},hasId:q.id!=null});
                        if(!authorized(d)){ws.close(1008,"revoked");return}
                    }
                    d.init=true;
                    if(q.id!=null)send(ws,{id:q.id,result});
                }catch(e){
                    const message=e instanceof Error&&/^[\u4e00-\u9fa5]|^AGY /.test(e.message)?e.message:"请求失败，请检查配对或桌面数据版本";
                    if(q?.id!=null)send(ws,{id:q.id,error:{code:-32010,message}});
                    else ws.close(1008,"bad request");
                }
            }
        }
    });
    // Bind before opening the sidecar socket. Tests can inject a fixture-backed adapter.
    desktop=adapter ? new DesktopService(reg,adapter,config.continuation) : new DesktopClient();
    let polling=false;
    const timer=setInterval(async ()=>{
        const subscribers=new Map<number,Peer>();
        for(const ws of peers){
            try{
                if(!authorized(ws.data)){ws.close(1008,"revoked");continue}
                if(ws.data.route==="/agy")subscribers.set(ws.data.peer,ws);
            }catch{ws.close(1011,"registry unavailable")}
        }
        if(polling || !subscribers.size)return;
        polling=true;
        try{
            const changes=await desktop.dispatch({type:"poll"}) as Change[];
            for(const {peer,threadId,state} of changes){
                const ws=subscribers.get(peer);
                if(ws && authorized(ws.data))send(ws,{method:"agy/changed",params:{threadId,state}});
            }
        }catch{
            for(const ws of subscribers.values())ws.close(1011,"sync unavailable");
        }finally{polling=false}
    },1600);
    timer.unref();
    return {port:server.port,async stop(){
        clearInterval(timer);
        server.stop(true);
        if(desktop instanceof DesktopClient)await desktop.close();
    }};
}
if(import.meta.main){
    process.umask(0o077);
    const registry=new Registry(join(state,"devices.sqlite"));
    const config={
        host,port,key:secret(join(shared,"tls.key")),cert:secret(join(shared,"tls.pem")),
    } as Parameters<typeof serve>[2];
    const gateway=serve(registry,null,config);
    for(const sig of ["SIGINT","SIGTERM"])process.once(sig,()=>{
        setTimeout(()=>process.exit(1),5000).unref();
        void gateway.stop().finally(()=>process.exit(0));
    });
}
