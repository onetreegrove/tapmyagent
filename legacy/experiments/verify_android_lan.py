import os,socket,base64,struct,subprocess as sp,time,json,pathlib,re,sys
target='gui/501/com.local.codex-android'
key=(pathlib.Path.home()/'Library/Application Support/CodexAndroidLocal/access-token').read_text().strip()
def jobpid():
    info=sp.check_output(['/bin/launchctl','print',target],text=True)
    m=re.search(r'^\s*pid = (\d+)',info,re.M)
    return m[1] if m else None
def listen():
    rows=[s.split() for s in sp.check_output(['/usr/sbin/netstat','-anv','-p','tcp'],text=True).splitlines() if 'LISTEN' in s and '.8390 ' in s]
    print('Listen addresses', [s[3] for s in rows])
    assert len(rows)==1 and rows[0][3]=='10.130.0.141.8390'
def send(sock,body):
    data=json.dumps(body).encode()
    mask=os.urandom(4)
    size=len(data)
    prefix=bytes([128+size]) if size<126 else b'\xfe'+struct.pack('>H',size)
    sock.sendall(b'\x81'+prefix+mask+bytes(v^mask[i%4] for i,v in enumerate(data)))
def read_response(f,ident):
    for _ in range(20):
        hdr=f.read(2)
        assert len(hdr)==2
        count=hdr[1]&127
        if count==126:count=int.from_bytes(f.read(2),'big')
        elif count==127:count=int.from_bytes(f.read(8),'big')
        assert count<1000000
        frame=f.read(count)
        if hdr[0]&15!=1: continue
        msg=json.loads(frame)
        if msg.get('id')==ident:
            if 'error' in msg:sys.exit('RPC error '+str(msg['error'].get('code')))
            return msg['result']
    sys.exit('No RPC response')
def verify():
    listen()
    for auth in [None,'invalid-test-token',key]:
        with socket.create_connection(('10.130.0.141',8390),4) as s, s.makefile('rb') as f:
            headers=['GET / HTTP/1.1','Host: 10.130.0.141:8390','Upgrade: websocket','Connection: Upgrade','Sec-WebSocket-Version: 13','Sec-WebSocket-Key: '+base64.b64encode(os.urandom(16)).decode()]
            if auth: headers.append('Authorization: Bearer '+auth)
            s.sendall(('\r\n'.join(headers)+'\r\n\r\n').encode())
            status=f.readline().split()[1]
            print('auth:',('missing' if not auth else 'valid' if auth==key else 'wrong'),status.decode())
            if auth!=key:
                assert status in (b'401',b'403')
                continue
            assert status==b'101'
            while f.readline() not in (b'\r\n',b''): pass
            send(s,dict(method='initialize',id=1,params={'clientInfo':{'name':'local_android_setup_check','title':'Local setup check','version':'1.0.0'}}))
            read_response(f,1)
            send(s,dict(method='initialized'))
            send(s,dict(method='account/read',id=2,params={'refreshToken':False}))
            account=read_response(f,2).get('account') or {}
            print('Signed in:',bool(account),'type:',account.get('type'))
            assert account
if __name__=='__main__':
    old=jobpid()
    assert old
    verify()
    if '--test-restart' in sys.argv:
        sp.run(['/bin/launchctl','kill','SIGTERM',target],check=True)
        for _ in range(80):
            time.sleep(.3)
            new=jobpid()
            if not new or new==old: continue
            try:
                with socket.create_connection(('10.130.0.141',8390),.3):break
            except OSError:continue
        else:sys.exit('No automatic restart')
        print('Restarted',old,'->',new)
        verify()
