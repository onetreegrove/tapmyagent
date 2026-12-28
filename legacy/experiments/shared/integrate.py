from pathlib import Path
s=Path('core-check.cjs').read_text().replace("new WS('ws+unix://'+sock","new WS('ws+unix://localhost'+sock")
a=s.index('async function run(){')
s=s[:a]+"""async function androidClient(sock,tid,turn){
 const token=crypto.randomBytes(36).toString('hex');
 const gateway=http.createServer((req,res)=>res.writeHead(404).end());
 gateway.on('upgrade',(req,conn,head)=>{
  if(req.url!=='/'||req.headers.authorization!=='Bearer '+token||req.headers.origin){conn.end('HTTP/1.1 401 Unauthorized\\r\\nConnection: close\\r\\n\\r\\n');return}
  const local=net.createConnection(sock,()=>{
   local.write('GET /rpc HTTP/1.1\\r\\nHost: localhost\\r\\nUpgrade: websocket\\r\\nConnection: Upgrade\\r\\nSec-WebSocket-Key: '+req.headers['sec-websocket-key']+'\\r\\nSec-WebSocket-Version: 13\\r\\n\\r\\n');
   if(head.length)local.write(head);
   conn.pipe(local);local.pipe(conn)
  });
  local.on('error',()=>conn.destroy());conn.on('error',()=>local.destroy());conn.on('close',()=>local.destroy());local.on('close',()=>conn.destroy());
 });
 const port=await listen(gateway);
 const denied=new WS('ws://127.0.0.1:'+port);denied.on('error',()=>{});await new Promise((ok,err)=>{denied.on('unexpected-response',(q,r)=>{console.log('anonymous test',r.statusCode);r.destroy();ok()});denied.on('open',()=>err(Error('missing auth')))});
 const proc=spawn('bash',[path.join(__dirname,'android.sh'),String(port),tid,turn],{stdio:['pipe','pipe','pipe']});children.push(proc);
 proc.stdin.end(token+'\\n');let output='';proc.stdout.on('data',d=>{output+=d;process.stdout.write(d)});proc.stderr.on('data',d=>{if(!d.toString().startsWith('SLF4J'))process.stderr.write(d.toString().slice(0,200))});
 if(!await waitFor(()=>output.includes('Android steer acknowledged')||proc.exitCode!=null,7000)||proc.exitCode!=null)throw Error('JVM probe failed');
 return proc;
}
"""+s[a:]
s=s.replace(' if(delayed)delayed();',' const mobile=await androidClient(sock,threadId,turnId); if(delayed)delayed();')
a=s.index(" const steer=await")
b=s.index(" await b.call('turn/interrupt'",a)
s=s[:a]+s[b:]
a=s.index(" console.log('methods'")
b=s.index(" await a.call('turn/interrupt'",a)
s=s[:a]+""" const lateConn=await connect(sock,'late_approval_client');const pending=await lateConn.call('thread/resume',par);await sleep(200);
 console.log('approval after late resume',lateConn.events.filter(e=>e.id!=null).map(e=>e.method),pending.thread.status);
 await waitFor(()=>mobile.exitCode!=null,4000);
 console.log('mobile exit',mobile.exitCode,'decline resolved both',a.has('serverRequest/resolved'),b.has('serverRequest/resolved'));
 if(mobile.exitCode!==0)throw Error("mobile validation failed");
"""+s[b:]
Path('probe.cjs').write_text(s)
