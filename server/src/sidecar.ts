import { createServer, createConnection, type Socket } from "node:net";
import { lstatSync, unlinkSync, chmodSync, existsSync, writeFileSync, rmSync } from "node:fs";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import { spawn } from "node:child_process";
import { stateDirectory as directory } from "./config";
import { Desktop, home, running } from "./desktop";
import { validModel, validMessage, type Submission, type Bridge, type Outcome } from "./continuation";

export { directory };
const enabled=(dir:string)=>existsSync(join(dir,"agy-enabled"));
const path=(dir:string)=>join(dir,"agy.sock");
function privatePath(file:string,dir=false){
    const stat=lstatSync(file);
    if(stat.uid!==process.getuid!() || stat.mode&0o077 || !(dir?stat.isDirectory():stat.isSocket()))
        throw Error("AGY 本地通道权限异常");
}
function listen(socket:Socket,onFrame:(v:any)=>void){
    let buf="";
    socket.setEncoding("utf8");
    socket.on("error",()=>socket.destroy());
    socket.on("data",part=>{
        buf+=part;
        for(;;){
            const end=buf.indexOf("\n");
            if(end<0)break;
            try{onFrame(JSON.parse(buf.slice(0,end)))}catch{socket.destroy();return}
            buf=buf.slice(end+1);
        }
        if(buf.length>65536)socket.destroy();
    });
}

// A single desktop-managed process connects out to a user-private Unix socket.
export class SidecarBridge implements Bridge {
    models=false;
    private peer?:Socket;
    private pending=new Map<string,(status:Outcome)=>void>();
    private server=createServer(socket=>{
        if(this.peer || !enabled(this.dir)){socket.destroy();return}
        this.peer=socket;
        writeFileSync(join(this.dir,"agy-connected"),"",{mode:0o600});
        listen(socket,({id,status})=>{
            if(status==="models"){
                this.models=true;
                writeFileSync(join(this.dir,"agy-connected"),"models",{mode:0o600});
                return;
            }
            if(!["conflict","unknown","submitted"].includes(status))throw Error();
            this.pending.get(id)?.(status);
        });
        socket.once("close",()=>{
            if(this.peer!==socket)return;
            this.peer=undefined;this.models=false;
            rmSync(join(this.dir,"agy-connected"),{force:true});
            for(const finish of this.pending.values())finish("unknown");
        });
    });
    constructor(private dir=directory){
        privatePath(dir,true);
        rmSync(join(dir,"agy-connected"),{force:true});
        if(existsSync(path(dir))){privatePath(path(dir));unlinkSync(path(dir))}
        this.server.listen(path(dir),()=>chmodSync(path(dir),0o600));
    }
    online(){return enabled(this.dir) && !!this.peer?.writable}
    submit(request:Submission):Promise<Outcome>{
        if(!this.online() || (request.model && !this.models))return Promise.resolve("conflict");
        return new Promise(resolve=>{
            const id=randomUUID();
            const timer=setTimeout(()=>this.pending.get(id)?.("unknown"),30000);
            this.pending.set(id,status=>{clearTimeout(timer);this.pending.delete(id);resolve(status)});
            this.peer!.write(JSON.stringify({id,request})+"\n");
        });
    }
    close(){
        this.peer?.destroy();
        this.server.close();
        rmSync(join(this.dir,"agy-connected"),{force:true});
    }
}

export function agentSend({threadId,text,model}:Submission):Promise<Outcome>{
    return new Promise(resolve=>{
        const child=spawn(join(home,"antigravity/bin/agentapi"),["send-message","--as-user",...(model?["--model="+model]:[]),threadId,text],
            {stdio:["ignore","pipe","ignore"],timeout:25000});
        let reply="";
        child.stdout.setEncoding("utf8").on("data",part=>{if(reply.length<65536)reply+=part});
        child.once("error",()=>resolve("unknown"));
        child.once("close",code=>{
            try{
                const data=JSON.parse(reply);
                resolve(code===0 && !data.error && data.response ? "submitted":"unknown");
            }catch{resolve("unknown")}
        });
    });
}

export function connectDesktop(dir:string,desktop:Desktop,send:typeof agentSend){
    privatePath(dir,true);
    privatePath(path(dir));
    const socket=createConnection(path(dir));
    socket.once("connect",()=>socket.write(JSON.stringify({status:"models"})+"\n"));
    listen(socket,({id,request})=>{
        const {threadId,text,revision}=request;
        if((request.model!==undefined && !validModel(request.model)) || typeof threadId!=="string" || !validMessage(text) || typeof revision!=="string")throw Error();
        const respond=(status:Outcome)=>{if(socket.writable)socket.write(JSON.stringify({id,status})+"\n")};
        try{
            if(!enabled(dir) || desktop.head(threadId)?.revision!==revision){respond("conflict");return}
        }catch{respond("conflict");return}
        void send(request).then(respond,()=>respond("unknown"));
    });
    return socket;
}

if(import.meta.main){
    if(!process.env.ANTIGRAVITY_EXECUTABLE_DATA_DIR)process.exit(1);
    const desktop=new Desktop();
    function reconnect(){
        if(enabled(directory) && running()){
            try {
                connectDesktop(directory,desktop,agentSend).once("close",()=>setTimeout(reconnect,2500));
                return;
            }catch{ /* gateway stopped */ }
        }
        setTimeout(reconnect,2500);
    }
    reconnect();
}
