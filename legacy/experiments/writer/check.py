import os,subprocess as sp,pathlib as p,json,select,time,tempfile,sys
base=p.Path(tempfile.mkdtemp(dir=p.Path(__file__).resolve().parent))
env={k:v for k,v in os.environ.items() if k in ('PATH','HOME','USER','TMPDIR','LANG','VOLTA_HOME')}
env['CODEX_HOME']=str(base)
procs=[]
def call(proc,method,params):
 i=time.time_ns()//1000000
 proc.stdin.write((json.dumps(dict(id=i,method=method,params=params))+'\n').encode())
 proc.stdin.flush()
 for _ in range(80):
  if not select.select([proc.stdout],[],[],8)[0]: raise TimeoutError(method)
  msg=json.loads(proc.stdout.readline())
  if msg.get('id')==i:
   if 'error' in msg: print(method,str(msg['error'])[:240],flush=True)
   return msg.get('result',{})
 raise ValueError(method)
def spawn(bin):
 proc=sp.Popen([bin,'app-server','--listen','stdio://'],cwd=base,env=env,stdin=sp.PIPE,stdout=sp.PIPE,stderr=open(base/('err%d'%len(procs)),'wb'),bufsize=0)
 procs.append(proc)
 res=call(proc,'initialize',dict(clientInfo=dict(name='local_test',version='1.0'),capabilities=dict(experimentalApi=True)))
 assert res.get('codexHome')==str(base),res.get('codexHome')
 proc.stdin.write(b'{"method":"initialized"}\n')
 return proc
try:
 a=spawn('/Applications/ChatGPT.app/Contents/Resources/codex-cli/CodexCLI.app/Contents/MacOS/codex')
 b=spawn('codex')
 r=call(a,'thread/start',dict(cwd=str(base),historyMode='paginated',sandbox='read-only'))
 tid=r['thread']['id']
 print('temporary thread',tid,flush=True)
 call(a,'thread/inject_items',dict(threadId=tid,items=[dict(type='message',role='user',content=[dict(type='input_text',text='offline sample')])]))
 a.stdin.close()
 a.wait(5)
 src=next(base.glob("sessions/**/*"+tid+".jsonl"))
 records=[json.loads(line) for line in src.read_text().splitlines()]
 stamp=records[-1]["timestamp"]
 def row(ty,**kw): return dict(timestamp=stamp,type=ty,payload=kw)
 start=next(i for i,r in enumerate(records) if "offline sample" in str(r))
 records.insert(start,row("event_msg",type="task_started",turn_id="sample-turn",model_context_window=10000,collaboration_mode_kind="default"))
 records.extend([row("event_msg",type="user_message",message="offline sample",images=[],local_images=[],text_elements=[]),row("response_item",type="message",role="assistant",content=[dict(type="output_text",text="offline answer")]),row("event_msg",type="agent_message",message="offline answer"),row("event_msg",type="task_complete",turn_id="sample-turn",last_agent_message="offline answer")])
 for n,rec in enumerate(records): rec["ordinal"]=n
 src.write_text("".join(json.dumps(x)+"\n" for x in records))
 a=spawn('/Applications/ChatGPT.app/Contents/Resources/codex-cli/CodexCLI.app/Contents/MacOS/codex')
 print("desktop reopened",bool(call(a,'thread/resume',dict(threadId=tid,excludeTurns=True))))
 time.sleep(.5)
 print('files',len(list(base.glob('sessions/**/*jsonl'))))
 resume=dict(threadId=tid,excludeTurns=True,initialTurnsPage=dict(limit=20,sortDirection='desc',itemsView='summary'))
 print('resume while held',bool(call(b,'thread/resume',resume)))
 fork=call(b,'thread/fork',dict(threadId=tid,excludeTurns=True))
 print('fork while held',bool(fork),fork.get('thread',{}).get('historyMode'))
 if fork:
  nf=fork['thread']['id']
  print('fork contains test items', 'offline sample' in str(call(b,'thread/turns/list',dict(threadId=nf,limit=10))))
  print('different thread', nf!=tid,'fork can resume',bool(call(b,'thread/resume',{**resume,'threadId':nf})))
 print('unsubscribe',call(a,'thread/unsubscribe',dict(threadId=tid)))
 if fork: print('sample carried',any(('offline sample' in f.read_text()) for f in base.glob('sessions/**/*'+nf+'.jsonl')))
 time.sleep(3)
 if not call(b,'thread/resume',resume):
  a.stdin.close()
  a.wait(5)
  print('desktop test process exited')
 print('resume after release',bool(call(b,'thread/resume',resume)))
finally:
 for pr in procs:
  pr.stdin.close()
  try: pr.wait(2)
  except sp.TimeoutExpired: pr.terminate()
