import os,tempfile,subprocess as sp,pathlib as pl,time,socket,base64,signal,shutil
P=pl.Path
src=P('outputs/启动 Codex Android.command').read_text()
with tempfile.TemporaryDirectory(dir=P('work').resolve()) as d:
 h=P(d)
 env=dict(HOME=d,PATH='/usr/bin:/bin',CODEX_HOME=str(h/'.codex'),VOLTA_HOME=str(P.home()/'.volta'),LANG='en_US.UTF-8')
 b=h/'.volta/bin';b.mkdir(parents=True)
 for name in ('codex','node'):
  (b/name).symlink_to(shutil.which(name))
 (h/'.codex').mkdir()
 with socket.socket() as s:
  s.bind(('127.0.0.1',0));port=s.getsockname()[1]
 test=src.replace('/usr/bin/osascript - "$key"', '/bin/cat').replace('8390',str(port))
 script=h/'start.command';script.write_text(test)
 proc=sp.Popen(['/bin/zsh','-f',str(script)],env=env,stdout=sp.PIPE,stderr=sp.STDOUT,start_new_session=True)
 try:
  for _ in range(60):
   if proc.poll()!=None: raise RuntimeError(proc.stdout.read().decode()[-650:])
   try:
    with socket.create_connection(('127.0.0.1',port),.5):break
   except ConnectionRefusedError:time.sleep(.1)
  key=h/'Library/Application Support/CodexAndroidLocal/access-token'
  assert key.stat().st_mode & 0o777==0o600
  token=key.read_text().strip()
  assert len(token)==64
  for auth in [False,True]:
   with socket.create_connection(('127.0.0.1',port),2) as s:
    headers=['GET / HTTP/1.1',f'Host: 127.0.0.1:{port}','Upgrade: websocket','Connection: Upgrade','Sec-WebSocket-Version: 13','Sec-WebSocket-Key: '+base64.b64encode(os.urandom(16)).decode()]
    if auth:headers.append('Authorization: Bearer '+token)
    s.sendall(('\r\n'.join(headers)+'\r\n\r\n').encode())
    status=s.recv(256).split(b'\r\n')[0]
    print('authenticated',auth,status)
    assert (b' 101 ' in status) == auth
 finally:
  if proc.poll()==None:os.killpg(proc.pid,signal.SIGTERM)
  proc.wait(timeout=3)
