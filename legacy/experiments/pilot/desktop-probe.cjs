const fs=require("fs"),os=require("os"),path=require("path"),http=require("http"),cp=require("child_process");
const WS=require(path.join(os.homedir(),'.bun/install/cache/ws@8.20.0@@@1'));
const d=fs.mkdtempSync('/tmp/codex-desktop-test-'), sock=d+'/local.sock',back=d+'/core.sock',home=d+'/home',data=d+'/profile';
fs.mkdirSync(home,{mode:0o700});fs.mkdirSync(data,{mode:0o700});
fs.writeFileSync(home+'/config.toml','cli_auth_credentials_store = "file"\nmodel_provider="mock"\n[model_providers.mock]\nname="mock"\nbase_url="http://127.0.0.1:1/v1"\nwire_api="responses"\n');
let children=[],methodSet=new Set,answered=new Set,connections=0,app,stopped=false;
const env={};for(const k of ['HOME','PATH','TMPDIR','LOGNAME','USER','LANG','SHELL','__CF_USER_TEXT_ENCODING']) if(process.env[k])env[k]=process.env[k];
env.CODEX_HOME=home;
function run(prog,args,name,extra={}){
 const log=fs.openSync(d+'/'+name+'.log','w',0o600);
 const p=cp.spawn(prog,args,{cwd:home,env:{...env,...extra},stdio:['ignore',log,log]});children.push(p);p.on('exit',(code,sig)=>console.log(name,'exit',code,sig));return p
}
const main=run('/Applications/ChatGPT.app/Contents/Resources/codex-cli/CodexCLI.app/Contents/MacOS/codex',['app-server','--listen','unix://'+back],'core');
const server=http.createServer();const wss=new WS.Server({server,perMessageDeflate:false});
wss.on('connection',w=>{
 connections++;console.log('desktop connection',connections);
 const peer=new WS('ws+unix://localhost'+back+':/rpc',{perMessageDeflate:false});const q=[],map=new Map();
 w.on('message',b=>{let r=JSON.parse(b);if(r.method){methodSet.add(r.method);if(r.id!=null)map.set(r.id,r.method)}if(peer.readyState===1)peer.send(b.toString());else q.push(b.toString())});
 peer.on('open',()=>q.forEach(m=>peer.send(m)));peer.on('message',b=>{const r=JSON.parse(b);if(r.result&&map.has(r.id))answered.add(map.get(r.id));if(w.readyState===1)w.send(b.toString())});
 w.on('close',()=>peer.close());peer.on('close',()=>w.close());peer.on('error',()=>w.close());w.on('error',()=>peer.close())
});
function stop(){
 if(stopped)return;stopped=true;
 console.log('requested',Array.from(methodSet).join(','),'answered',Array.from(answered).join(','));
 console.log('profile created',fs.existsSync(data+'/Local State'),'pilot dir',d);
 if(app&&app.exitCode===null)app.kill('SIGTERM');
 setTimeout(()=>{if(main.exitCode===null)main.kill('SIGTERM');server.close();setTimeout(()=>process.exit(answered.has('initialize')?0:2),650)},1200)
}
server.listen(sock,()=>{setTimeout(()=>{
 app=run('/Applications/ChatGPT.app/Contents/MacOS/ChatGPT',['--user-data-dir='+data,'--disable-background-networking','--no-first-run'],'pilot',{CODEX_ELECTRON_USER_DATA_PATH:data,CODEX_APP_SERVER_WS_URL:'ws+unix://localhost'+sock+':/rpc'});
 console.log('isolated desktop PID',app.pid,'core PID',main.pid);
},900)});
setTimeout(stop,21000);process.on('SIGTERM',stop);
