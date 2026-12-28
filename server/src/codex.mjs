// One process per authenticated operator. Only the existing user's Codex socket is reachable.
import { lstatSync,readlinkSync } from "node:fs";
import { dirname,join } from "node:path";
import { createInterface } from "node:readline";
import WS from "ws";
const uid=process.getuid();
const link=join(process.argv[2],"server.sock");
const path=readlinkSync(link);
if(!path.startsWith("/private/tmp/codex-daemon-"+uid+"/") || !/^[a-f0-9]{64}$/.test(path.split("/").at(-1)) ||
    dirname(path)!=="/private/tmp/codex-daemon-"+uid || lstatSync(link).uid!==uid)process.exit(1);
const dir=lstatSync(dirname(path)),sock=lstatSync(path);
if(dir.uid!==uid||sock.uid!==uid||!dir.isDirectory()||!sock.isSocket()||((dir.mode|sock.mode)&0o077))process.exit(1);
const ws=new WS("ws+unix://"+path+":/rpc",{handshakeTimeout:5000,maxPayload:48*1024*1024,perMessageDeflate:false});
ws.on("open",()=>{
    const lines=createInterface({input:process.stdin,crlfDelay:Infinity});
    lines.on("line",line=>{
        if(ws.bufferedAmount>48*1024*1024)process.exit(1);
        ws.send(line);
    });
    lines.on("close",()=>process.exit(0));
});
ws.on("message",(body,binary)=>{
    if(binary||body.includes(10)||body.includes(13)||process.stdout.writableLength>48*1024*1024)process.exit(1);
    process.stdout.write(body.toString()+"\n");
});
ws.on("close",()=>process.exit(0));
ws.on("error",()=>process.exit(1));
process.stdin.on("error",()=>process.exit(1));
process.stdout.on("error",()=>process.exit(1));
