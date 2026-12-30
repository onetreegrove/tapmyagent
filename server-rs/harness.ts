// Test launcher only. The native binary owns all network and engine traffic.
// The Bun fixture pretends to be the external AGY desktop during write tests.
import {join} from "node:path";
import {chmodSync,mkdtempSync,rmSync} from "node:fs";
import {Registry} from "../server/src/registry";
import {shared,tlsDirectory,desktopHome,desktopPlist,desktopVersion} from "../server/src/config";

export function isolatedRegistry(){
    const dir=mkdtempSync("/tmp/tma-rs-");
    const reg=new Registry(join(dir,"devices.sqlite"));
    chmodSync(join(dir,"devices.sqlite"),0o600);
    return {dir,reg,dispose(){reg.db.close();rmSync(dir,{recursive:true,force:true})}};
}

export async function rustGateway(dir:string, synthetic?:()=>Promise<void>){
    const child=Bun.spawn([join(import.meta.dir,"target/debug/tapmyagent"),"--isolated",dir,
        "serve",synthetic ? process.env.TMA_TEST_TLS ?? tlsDirectory : tlsDirectory,shared,synthetic?dir:desktopHome,desktopPlist,desktopVersion,
        synthetic?"synthetic":"desktop"],{stdin:"pipe",stdout:"pipe",stderr:"inherit"});
    const started=Promise.withResolvers<number>();
    const output=(async()=>{
        let buffer="";
        for await(const chunk of child.stdout){
            buffer+=new TextDecoder().decode(chunk);
            const lines=buffer.split("\n");
            buffer=lines.pop()!;
            for(const line of lines){
                if(line==="control-waiting" && synthetic)await synthetic();
                else if(/^\d+$/.test(line))started.resolve(Number(line));
            }
        }
        started.reject(Error("Rust 网关启动失败"));
    })();
    async function stop(){
        child.stdin.end();
        const status=await child.exited;
        await output;
        if(status!==0)throw Error("Rust 网关退出异常 "+status);
    }
    try{return {port:await started.promise,stop}}catch(error){await stop();throw error}
}
