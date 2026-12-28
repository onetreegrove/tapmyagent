import os,subprocess as sp,pathlib,plistlib,tempfile,time,sys,socket,stat
import verify_android_lan as lan
os.umask(0o077)
home=pathlib.Path.home()
label='com.local.codex-android'
domain='gui/501'
service=domain+'/'+label
ip='10.130.0.141'
plist=home/'Library/LaunchAgents'/(label+'.plist')
store=home/'Library/Application Support/CodexAndroidLocal'
assert os.getuid()==501 and plist.is_file() and not plist.is_symlink()
assert sp.check_output(['/usr/sbin/ipconfig','getifaddr','en1'],text=True).strip()==ip
old=plist.read_bytes()
cfg=plistlib.loads(old)
args=cfg['ProgramArguments']
assert cfg['Label']==label and args[1:]==['app-server','--listen','ws://127.0.0.1:8390','--ws-auth','capability-token','--ws-token-file',str(store/'access-token')]
assert cfg['KeepAlive'] and cfg['RunAtLoad']
assert len(lan.key)==64 and stat.S_IMODE((store/'access-token').stat().st_mode)==0o600
assert lan.jobpid()
with socket.socket() as s:s.bind((ip,8390))
args[3]='ws://'+ip+':8390'
def ctl(*a,check=True):
    return sp.run(['/bin/launchctl',*a],check=check,stdout=sp.DEVNULL,stderr=sp.PIPE)
def save(content):
    with tempfile.NamedTemporaryFile(dir=store,delete=False) as f:
        f.write(content)
    sp.run(['/usr/bin/plutil','-lint',f.name],check=True,stdout=sp.DEVNULL)
    os.replace(f.name,plist)
def wait_ready(host):
    for _ in range(60):
        try:
            with socket.create_connection((host,8390),.5):return
        except OSError:time.sleep(.2)
    raise RuntimeError('No listener')
backup=store/('localhost-backup-'+str(time.time_ns())+'.plist')
with backup.open('xb') as f:f.write(old)
ctl('bootout',service)
try:
    save(plistlib.dumps(cfg))
    ctl('bootstrap',domain,str(plist))
    wait_ready(ip)
    assert 'interface: lo0' in sp.check_output(['/sbin/route','-n','get',ip],text=True)
    lan.verify()
    print('Loaded login service, PID',lan.jobpid())
except BaseException:
    ctl('bootout',service,check=False)
    save(old)
    ctl('bootstrap',domain,str(plist))
    wait_ready('127.0.0.1')
    print('Restored loopback service')
    raise
