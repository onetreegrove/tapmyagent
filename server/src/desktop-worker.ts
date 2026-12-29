import { DesktopLive } from "./desktop-live";
import { serveHooks } from "./agy-hook";
import { existsSync } from "node:fs";
import { join } from "node:path";
import { Desktop } from "./desktop";
import { Registry } from "./registry";
import { DesktopAdapter } from "./adapter";
import { Continuation } from "./continuation";
import { SidecarBridge, directory } from "./sidecar";
import { DesktopService, type Command } from "./desktop-service";

declare const self: Worker;
const reg=new Registry(join(directory,"devices.sqlite"));
const desktop=new Desktop();
const bridge=new SidecarBridge();
let wake:ReturnType<typeof setTimeout>|undefined;
const enabled=()=>bridge.online() && existsSync(join(directory,"agy-hooks-enabled"));
const live=new DesktopLive(id=>desktop.activeTurn(id),()=>{
    wake??=setTimeout(()=>{
        wake=undefined;
        adapter.invalidate();
        self.postMessage({wake:true});
    },100);
},Date.now,45000,enabled,(id,turn)=>desktop.recordStop(id,turn));
const adapter=new DesktopAdapter(desktop,undefined,live);
const hooks=serveHooks(live,enabled);
const service=new DesktopService(reg,adapter,new Continuation(reg.db,desktop,bridge));

self.onmessage=async({data}:{data:{id:number,command:Command | {type:"stop"}}})=>{
    const {id,command}=data;
    if(command.type==="stop"){
        hooks.close();live.close();clearTimeout(wake);
        bridge.close();
        reg.db.close();
        self.postMessage({id});
        return;
    }
    try{
        const result=await service.dispatch(command);
        if(id)self.postMessage({id,result});
    }catch(error){
        if(id)self.postMessage({id,error:error instanceof Error ? error.message : "AGY 同步失败"});
    }
};
