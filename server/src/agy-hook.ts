import { createConnection,createServer } from "node:net";
import { chmodSync,existsSync,lstatSync,unlinkSync } from "node:fs";
import { join } from "node:path";
import { desktopHome,stateDirectory } from "./config";
import { sanitize, type DesktopLive } from "./desktop-live";

const path=(dir:string)=>join(dir,"agy-hook.sock");
const owned=(p:string,dir=false)=>{
    const st=lstatSync(p);
    return st.uid===process.getuid!() && !(st.mode&0o077) && (dir?st.isDirectory():st.isSocket());
};

export function hookEvent(data:any,base=desktopHome){
    const id=data?.conversationId;
    if(typeof id!=="string")return;
    // App 2.43.1 reports transcript_full.jsonl. Match the exact per-session
    // path for both App variants without opening either transcript.
    const logs=join(base,"antigravity/brain",id,".system_generated/logs");
    if(data.transcriptPath!==join(logs,"transcript_full.jsonl") &&
        data.transcriptPath!==join(logs,"transcript.jsonl"))return;
    return sanitize({id,root:data.rootConversationId,event:data.hookEventName,num:data.invocationNum,
        tool:data.toolCall?.name,reason:data.terminationReason,idle:data.fullyIdle});
}

export function serveHooks(live:DesktopLive,enabled:()=>boolean,dir=stateDirectory){
    const file=path(dir);
    if(!owned(dir,true))throw Error("AGY 通道目录权限异常");
    if(existsSync(file)){
        if(!owned(file))throw Error("AGY Hook 通道权限异常");
        unlinkSync(file);
    }
    const server=createServer(socket=>{
        socket.setTimeout(1500,()=>socket.destroy());
        socket.on("error",()=>socket.destroy());
        let buffer="";
        socket.setEncoding("utf8");
        socket.on("data",part=>{
            buffer+=part;
            if(buffer.length>2048){socket.destroy();return}
            if(!buffer.endsWith("\n"))return;
            socket.removeAllListeners("data");
            try{
                const result=enabled()?live.accept(JSON.parse(buffer)):{};
                socket.end(JSON.stringify(result)+"\n");
            }catch{socket.end("{}\n")}
        });
    });
    server.maxConnections=32;
    server.listen(file,()=>chmodSync(file,0o600));
    return server;
}

export async function exchange(frame:unknown,dir=stateDirectory){
    if(!frame || !owned(dir,true) || !owned(path(dir)))return {};
    return new Promise<object>(resolve=>{
        const socket=createConnection(path(dir));
        const finish=(v={})=>{socket.destroy();resolve(v)};
        const timer=setTimeout(()=>finish(),1800);
        socket.once("close",()=>{clearTimeout(timer);resolve({})});
        socket.on("error",()=>finish());
        socket.once("connect",()=>socket.write(JSON.stringify(frame)+"\n"));
        let buffer="";
        socket.setEncoding("utf8");
        socket.on("data",part=>{
            buffer+=part;
            if(buffer.length>65536)return finish();
            if(buffer.endsWith("\n")){
                try{finish(JSON.parse(buffer))}catch{finish()}
            }
        });
    });
}

if(import.meta.main){
    let reply={};
    try{
        if(existsSync(join(stateDirectory,"agy-enabled")) && existsSync(join(stateDirectory,"agy-hooks-enabled")) && existsSync(path(stateDirectory))){
            const chunks:Buffer[]=[];
            let size=0;
            for await(const chunk of process.stdin){
                size+=chunk.length;
                if(size>4*1024*1024)throw Error();
                chunks.push(chunk);
            }
            const input=JSON.parse(Buffer.concat(chunks).toString());
            reply=await exchange(hookEvent(input));
        }
    }catch{/* no phone operation; ordinary AGY permission checks still apply */}
    process.stdout.write(JSON.stringify(reply)+"\n");
}
