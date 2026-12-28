const fs=require('node:fs'), path=require('node:path'), http=require('node:http'), net=require('node:net'), os=require('node:os'), crypto=require('node:crypto'), {spawn}=require('node:child_process'),{once}=require('node:events');
const WS=require(path.join(os.homedir(),'.bun/install/cache/ws@8.20.0@@@1'));
const base=fs.mkdtempSync(path.join(__dirname,'sandbox-')),sockdir=fs.mkdtempSync('/tmp/cdx-probe-');
const mac='/Applications/ChatGPT.app/Contents/Resources/codex-cli/CodexCLI.app/Contents/MacOS/codex';
const clients=[],servers=[],children=[],timeout=setTimeout(()=>{console.log('time budget exceeded');end(1)},48000);
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
const listen=async srv=>{servers.push(srv);srv.listen(0,'127.0.0.1');await once(srv,'listening');return srv.address().port};
function end(code){clearTimeout(timeout);clients.forEach(c=>c.terminate());servers.forEach(s=>s.close());children.forEach(c=>c.kill('SIGTERM'));setTimeout(()=>process.exit(code),300)}
let delayed, hits=0,mode='hold',observedSteer=false;
const mock=http.createServer(async (req,res)=>{
 let parts=[];for await (const buf of req)parts.push(buf);
 if(!req.url.endsWith('/responses')){res.writeHead(404).end();return}
 if(!hits)console.log('mock command tools', (JSON.parse(Buffer.concat(parts)).tools||[]).map(x=>x.name).filter(x=>/command|shell|exec/.test(x))); const id='resp_'+(++hits);const content=Buffer.concat(parts).toString();observedSteer ||= content.includes("PHONE_EXTRA");
 res.writeHead(200,{'Content-Type':'text/event-stream','Cache-Control':'no-cache'});
 function emit(type,body){res.write('event: '+type+'\ndata: '+JSON.stringify({type,...body})+'\n\n')}
 emit('response.created',{response:{id,status:'in_progress',output:[]}});
 const item={id:'msg_'+hits,type:'message',role:'assistant',content:[]};
 if(mode==='approval'){
  const tool={id:'fc_test',type:'function_call',call_id:'call_test',name:'exec_command',arguments:JSON.stringify({cmd:'echo MOCK_ONLY',sandbox_permissions:'require_escalated',justification:'Test approval flow only'})};
  mode='hold';emit('response.output_item.added',{output_index:0,item:tool});
  emit('response.output_item.done',{output_index:0,item:tool});
  emit('response.completed',{response:{id,status:'completed',output:[tool]}});res.end();return;
 }
 emit('response.output_item.added',{output_index:0,item});
 if(mode==='hold'&&hits===1)await new Promise(r=>{delayed=r});
 emit('response.output_text.delta',{output_index:0,item_id:item.id,content_index:0,delta:'LOCAL_MOCK_TEXT'});
 if(mode==='hold')return;
 item.content.push({type:'output_text',text:'LOCAL_MOCK_TEXT',annotations:[]});
 emit('response.output_item.done',{output_index:0,item});
 emit('response.completed',{response:{id,status:'completed',output:[item]}});res.end();
});
async function server(bin,name){
 const root=fs.mkdtempSync(sockdir+'/run-');const sock=path.join(root,'server.sock');
 const env={HOME:base,PATH:process.env.PATH,CODEX_HOME:base,LANG:'en_US.UTF-8',TMPDIR:sockdir,NO_PROXY:'127.0.0.1,localhost'};
 const c=spawn(bin,['app-server','--listen','unix://'+sock],{cwd:base,env,stdio:['ignore','ignore',fs.openSync(path.join(base,name+'.log'),'w')]});children.push(c);
 for(let i=0;i<120&&!fs.existsSync(sock);i++){if(c.exitCode!=null)break;await sleep(50)}
 if(!fs.existsSync(sock))throw Error('socket did not start: '+name);
 return sock;
}
async function connect(sock,name){
 const w=new WS('ws+unix://localhost'+sock+':/rpc',{perMessageDeflate:false});clients.push(w);await once(w,'open');
 const events=[],pending=new Map();let seq=1;
 w.on('message',raw=>{const m=JSON.parse(raw);if(m.method){events.push(m);return} const callback=pending.get(m.id);if(callback){pending.delete(m.id);callback(m)}});
 const send=x=>w.send(JSON.stringify(x));
 function call(method,params={}){return new Promise((resolve,reject)=>{
  const id=seq++,t=setTimeout(()=>reject(Error('timeout '+method)),7500);
  pending.set(id,m=>{clearTimeout(t);if(m.error)reject(Error(method+' '+m.error.code+' '+m.error.message.slice(0,155)));else resolve(m.result)});send({id,method,params})
 })}
 await call('initialize',{clientInfo:{name,version:'0.1.6-test.1'},capabilities:{experimentalApi:true}});send({method:'initialized',params:{}});
 return {events,send,call,w,has:(method,t)=>events.filter(e=>e.method===method&&(!t||e.params.threadId===t)).length};
}
async function waitFor(check,ms=3800){for(let i=0;i<ms/40;i++){if(check())return true;await sleep(40)}return false}
async function androidClient(sock,tid,turn){
 const token=crypto.randomBytes(32).toString('hex');
 const root=path.dirname(sock);console.log('sock',fs.lstatSync(sock).isSymbolicLink(),fs.realpathSync(sock),fs.statSync(sock).isSocket(),(fs.statSync(sock).mode&511).toString(8),(fs.statSync(path.dirname(fs.realpathSync(sock))).mode&511).toString(8));
 fs.writeFileSync(root+'/access-token',token,{mode:0o600});fs.copyFileSync(__dirname+'/private/tls.key',root+'/tls.key');fs.copyFileSync(__dirname+'/private/tls.pem',root+'/tls.pem');
 const gateway=spawn('/opt/homebrew/bin/python3.13',['-I',path.resolve(__dirname,'../../Codex-Share/gateway.py'),'--local-test',root],{stdio:['ignore','pipe','inherit']});children.push(gateway);
 const port=Number(String((await once(gateway.stdout,'data'))[0]).trim());
 const status=require('child_process').spawnSync('/opt/homebrew/bin/python3.13',['-I','-B',__dirname+'/lifecycle.py',root,String(port)],{stdio:'inherit'});if(status.status!==0)throw Error('WSS status test failed')
 const url='wss://127.0.0.1:'+port;const ca=fs.readFileSync(root+'/tls.pem');
 for(const [name,headers] of [['anonymous',{}],['wrong',{Authorization:'Bearer incorrect'}],['browser',{Origin:'https://example.org',Authorization:'Bearer '+token}]]){
 const denied=new WS(url,{ca,headers});denied.on('error',()=>{});await new Promise((ok,err)=>{denied.on('unexpected-response',(q,r)=>{console.log(name,'test',r.statusCode);r.destroy();if(r.statusCode===401)ok();else err(Error("auth failed"))});denied.on('open',()=>err(Error('missing auth')))});
 }
 const proc=spawn('bash',[path.join(__dirname,'android.sh'),String(port),tid,turn],{stdio:['pipe','pipe','pipe']});children.push(proc);
 proc.stdin.end(token+'\n');let output='';proc.stdout.on('data',d=>{output+=d;process.stdout.write(d)});proc.stderr.on('data',d=>{if(!d.toString().startsWith('SLF4J'))process.stderr.write(d.toString().slice(0,200))});
 if(turn==='readonly'){
   await waitFor(()=>proc.exitCode!==null,7000);
   if(proc.exitCode!==0||!output.includes("Kotlin OK"))throw Error('read-only failed');return proc
 }
 if(!await waitFor(()=>output.includes('Android steer acknowledged')||proc.exitCode!=null,7000)||proc.exitCode!=null)throw Error('JVM probe failed');
 return proc;
}
async function run(){
 const port=await listen(mock);fs.writeFileSync(path.join(base,'config.toml'),`model="gpt-5.4"
model_provider="offline"
approval_policy="on-request"
sandbox_mode="read-only"
[model_providers.offline]
name="offline"
base_url="http://127.0.0.1:${port}/v1"
wire_api="responses"
supports_websockets=false
request_max_retries=0
stream_max_retries=0
`);
 const sock=await server(mac,'main'),a=await connect(sock,'mac_probe'),b=await connect(sock,'codex_android');
 const screen=fs.mkdtempSync(sockdir+'/ui-'), uiSock=screen+'/test.sock';
 const mux=http.createServer();servers.push(mux);const wss=new WS.Server({server:mux,perMessageDeflate:false});const methods=new Set();
 wss.on('connection',w=>{
  const peer=new WS('ws+unix://localhost'+sock+':/rpc',{perMessageDeflate:false});const q=[],map=new Map();
  w.on('message',buf=>{let r=JSON.parse(buf);if(r.method&&r.id!=null)map.set(r.id,r.method);if(peer.readyState===1)peer.send(buf.toString());else q.push(buf.toString())});
  peer.on('open',()=>q.forEach(m=>peer.send(m)));peer.on('message',buf=>{const r=JSON.parse(buf);if(r.result&&map.has(r.id))methods.add(map.get(r.id));if(w.readyState===1)w.send(buf.toString())});
  w.on('close',()=>peer.close());peer.on('close',()=>w.close());peer.on('error',()=>w.close());w.on('error',()=>peer.close())
 });
 mux.listen(uiSock);await once(mux,'listening');
 const env={};for(const k of ['HOME','PATH','TMPDIR','LOGNAME','USER','LANG','SHELL','__CF_USER_TEXT_ENCODING']) if(process.env[k])env[k]=process.env[k];
 const ui=spawn('/Applications/ChatGPT.app/Contents/MacOS/ChatGPT',['--user-data-dir='+screen+'/app','--no-first-run','--disable-background-networking'],{cwd:base,env:{...env,CODEX_HOME:base,CODEX_ELECTRON_USER_DATA_PATH:screen+'/app',CODEX_APP_SERVER_WS_URL:'ws+unix://localhost'+uiSock+':/rpc'},stdio:'ignore'});
 children.push(ui);
 if(!await waitFor(()=>methods.has('thread/list'),16000))throw Error('real desktop did not list threads');
 console.log('real desktop connected and listed threads',methods.has('initialize'),methods.has('thread/list'));
 const {thread}=await a.call('thread/start',{cwd:base,historyMode:'paginated',approvalPolicy:'on-request',sandbox:'read-only'});
 const threadId=thread.id,par={threadId,excludeTurns:true,initialTurnsPage:{limit:20,sortDirection:'desc',itemsView:'summary'}};
 const input=text=>({threadId,clientUserMessageId:crypto.randomUUID(),input:[{type:'text',text}]});
 let start=await a.call('turn/start',input('LOCAL_MOCK_ONLY'));const turnId=start.turn.id;
 await waitFor(()=>hits>0,2300); await sleep(300);
 let r=await b.call('thread/resume',par);console.log('same id',r.thread.id===threadId,'history',r.thread.historyMode, 'initial page',!!r.initialTurnsPage);
 const mobile=await androidClient(sock,threadId,turnId); if(delayed)delayed(); await sleep(300);
 console.log('mock requests',hits,'turn started both',a.has('turn/started'),b.has('turn/started'),'text deltas both',a.has('item/agentMessage/delta'),b.has('item/agentMessage/delta'));
 if(!hits){console.log(a.events.filter(x=>x.method==='error').map(x=>x.params.error?.message?.slice(0,120)));throw Error('mock did not receive request')}
 const c=await connect(sock,'phone_reconnected');
 const late=await c.call('thread/resume',par);console.log('join active',late.thread.id===threadId,'status',late.thread.status.type,'page fields',Object.keys(late).filter(x=>/turn/i.test(x)));
 await waitFor(()=>observedSteer,1200);console.log('steer delivered to model',observedSteer); await b.call('turn/interrupt',{threadId,turnId});await waitFor(()=>a.has('turn/completed')&&b.has('turn/completed'));
 console.log('interrupt statuses',...[a,b].map(x=>x.events.find(m=>m.method==='turn/completed')?.params.turn.status));
 mode='finish';await b.call('turn/start',input('MOBILE_MOCK_ONLY'));await waitFor(()=>a.has('turn/completed')>=2&&b.has('turn/completed')>=2);
 console.log('stream counts after second turn',a.has('item/agentMessage/delta'),b.has('item/agentMessage/delta'),c.has('item/agentMessage/delta'));console.log('mobile started, statuses',...[a,b].map(x=>x.events.filter(m=>m.method==='turn/completed').at(-1)?.params.turn.status));
 const idleClient=await connect(sock,'after_task');const idleResult=await idleClient.call('thread/resume',par);
 console.log('after completion, same server',idleResult.thread.id===threadId,idleResult.thread.status.type,'history',idleResult.initialTurnsPage.data.length,JSON.stringify(idleResult.initialTurnsPage).includes('MOBILE_MOCK_ONLY'));
 await idleClient.call('thread/unsubscribe',{threadId});idleClient.w.close();
 const other=await server(process.argv[2],'independent'),d=await connect(other,'android_separate');
 for(const [method,params] of [['thread/resume',par],['thread/read',{threadId}],['thread/turns/list',{threadId,limit:10,itemsView:'summary'}],['thread/items/list',{threadId,limit:30}]]){
  try{let result=await d.call(method,params); console.log('other server',method,'ok',result.data?.length??result.thread?.id===threadId,'contains completed message',JSON.stringify(result).includes('MOBILE_MOCK_ONLY'))}catch(e){console.log('other server',e.message)}
 }
 await androidClient(other,threadId,'readonly');
 mode='approval';const step=await a.call('turn/start',input('MOCK_APPROVAL'));await waitFor(()=>a.events.some(e=>e.id!=null)||b.events.some(e=>e.id!=null));
 const requests=[a,b,c].map(x=>x.events.filter(e=>e.id!=null));console.log('approval requests',[...requests.map(s=>s.map(x=>x.method))]);
 const lateConn=await connect(sock,'late_approval_client');const pending=await lateConn.call('thread/resume',par);await sleep(200);
 console.log('approval after late resume',lateConn.events.filter(e=>e.id!=null).map(e=>e.method),pending.thread.status);
 await waitFor(()=>mobile.exitCode!=null,4000);
 console.log('replayed approval cleared',lateConn.has('serverRequest/resolved'));console.log('mobile exit',mobile.exitCode,'decline resolved both',a.has('serverRequest/resolved'),b.has('serverRequest/resolved'));
 console.log('desktop still open',ui.exitCode==null);if(mobile.exitCode!==0)throw Error("mobile validation failed");
 await a.call('turn/interrupt',{threadId,turnId:step.turn.id}).catch(()=>{});
}
run().then(()=>end(0),err=>{console.error(err.message);end(1)});
