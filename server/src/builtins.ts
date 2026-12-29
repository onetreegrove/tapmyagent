import { spawn } from "node:child_process";
import { createInterface } from "node:readline";
import { existsSync, lstatSync, readlinkSync, readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import { DesktopClient } from "./desktop-client";
import { DesktopService, desktopAvailability } from "./desktop-service";
import { DesktopAdapter } from "./adapter";
import { Desktop } from "./desktop";
import { desktopPlist, enabledEngines, node, shared, stateDirectory } from "./config";
import type { Availability, Change, EngineAdapter } from "./engines";

export function codexEngine():EngineAdapter {
    return {
        id:"codex",name:"Codex",nativeProjects:true,allowed:device=>device.role==="operator",
        describe(){
            const path=readlinkSync(join(shared,"server.sock"));
            const s=lstatSync(path);
            if(!s.isSocket()||s.uid!==process.getuid!()||(s.mode&0o077))throw Error("Codex 离线");
            return {status:"online",capabilities:[
                "thread.list","thread.create","runtime.full","model.select","account.read",
                "input.files","input.apps","input.plugins","input.skills",
                "thread.shell","thread.goal","thread.review","thread.compact",
            ]};
        },
        open(channel){
            const up=spawn(node,[join(import.meta.dir,"codex.mjs"),shared],{
                env:{HOME:homedir(),PATH:"/usr/bin:/bin",VOLTA_HOME:join(homedir(),".volta")},stdio:"pipe"
            });
            up.once("exit",channel.close);
            up.on("error",channel.close);
            up.stdin.on("error",channel.close);
            up.stderr.resume();
            let initId:string|number|undefined;
            createInterface({input:up.stdout}).on("line",line=>{
                if(initId!==undefined){
                    try {
                        const q=JSON.parse(line);
                        if(q.id===initId && !q.method && q.result){
                            initId=undefined;
                            line=JSON.stringify({id:q.id,result:{protocol:"agent-v1",engineId:"codex"}});
                        }
                    }catch{channel.close();return}
                }
                channel.send(line);
            });
            let first=true;
            return {
                write(raw){
                    if(up.stdin.writableLength>48*1024*1024 || /[\r\n]/.test(raw))throw Error();
                    if(first){
                        const q=JSON.parse(raw);
                        if(q.method!=="initialize"||q.id==null)throw Error();
                        initId=q.id;
                        first=false;
                    }
                    up.stdin.write(raw+"\n");
                },
                close(){up.kill()}
            };
        }
    };
}

export function desktopEngine(service?:DesktopService):EngineAdapter {
    let desktop:DesktopClient | DesktopService | undefined=service;
    return {
        id:"agy",name:"Antigravity",nativeProjects:true,allowed:()=>true,
        start(wake){desktop ??= new DesktopClient(wake)},
        async describe(device){
            if(!desktop){
                // CLI inspection never starts the sidecar or touches its socket.
                const writable=existsSync(join(stateDirectory,"agy-enabled")) && existsSync(join(stateDirectory,"agy-connected"));
                const operator=device.role==="operator";
                const result=desktopAvailability(new DesktopAdapter(new Desktop()),operator,operator && writable);
                if(result.capabilities.includes("message.submit") && readFileSync(join(stateDirectory,"agy-connected"),"utf8")==="models")
                    result.capabilities.push("desktop.models");
                if(result.capabilities.includes("message.submit") && existsSync(join(stateDirectory,"agy-hooks-enabled")))
                    result.capabilities.push("desktop.control");
                return result;
            }
            return await desktop.dispatch({type:"describe",operator:device.role==="operator"}) as Availability;
        },
        rpc:call=>desktop!.dispatch({type:"rpc",...call}),
        forget:peer=>{desktop!.dispatch({type:"forget",peer})},
        poll:async()=>await desktop!.dispatch({type:"poll"}) as Change[],
        async stop(){if(desktop instanceof DesktopClient)await desktop.close()}
    };
}

// An omitted allowlist uses auto-detection. An explicit list keeps configured
// engines visible when offline and never exposes unregistered services.
export function builtins(){
    const registrations:[EngineAdapter,()=>boolean][]=[
        [codexEngine(),()=>existsSync(join(shared,"server.sock"))],
        [desktopEngine(),()=>existsSync(desktopPlist)],
    ];
    return registrations.filter(([adapter,detected])=>enabledEngines?.includes(adapter.id) ?? detected())
        .map(([adapter])=>adapter);
}
