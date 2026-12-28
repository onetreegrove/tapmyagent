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
const service=new DesktopService(reg,new DesktopAdapter(desktop),new Continuation(reg.db,desktop,bridge));

self.onmessage=({data}:{data:{id:number,command:Command | {type:"stop"}}})=>{
    const {id,command}=data;
    if(command.type==="stop"){
        bridge.close();
        reg.db.close();
        self.postMessage({id});
        return;
    }
    try{
        const result=service.dispatch(command);
        if(id)self.postMessage({id,result});
    }catch(error){
        if(id)self.postMessage({id,error:error instanceof Error ? error.message : "AGY 同步失败"});
    }
};
