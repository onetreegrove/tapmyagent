import os, pathlib, plistlib, subprocess as sp, time, socket, secrets, re, stat, sys, http.client
home=pathlib.Path.home()
uid=os.getuid()
label="com.local.codex-android"
domain=f"gui/{uid}"
target=f"{domain}/{label}"
base=home/"Library/Application Support/CodexAndroidLocal"
token=base/"access-token"
agent=home/"Library/LaunchAgents"/(label+".plist")
binary=home/".volta/bin/codex"
log=base/"service-error.log"
os.umask(0o077)
def stop(msg):
    sys.exit(msg)
def job():
    return sp.run(['/bin/launchctl','print',target],capture_output=True,text=True)
def is_ready():
    conn = http.client.HTTPConnection('127.0.0.1',8390,timeout=1)
    try:
        conn.request('GET','/readyz')
        return conn.getresponse().status == 200
    except OSError:
        return False
    finally:
        conn.close()
if not os.access(binary,os.X_OK) or uid!=501: stop('Unexpected account or missing Codex executable')
if job().returncode==0 or os.path.lexists(agent): stop('LaunchAgent already exists, left unchanged.')
if 'com.local.codex-android" => disabled' in sp.check_output(['/bin/launchctl','print-disabled',domain],text=True):stop('Previously disabled job')
with socket.socket() as sock:
    sock.bind(('127.0.0.1',8390))
if base.is_symlink() or agent.parent.is_symlink(): stop('Unexpected symbolic link')
base.mkdir(mode=0o700,exist_ok=True)
if base.stat().st_uid!=uid: stop('Wrong directory owner')
base.chmod(0o700)
for f in (token,log):
    if os.path.lexists(f):
        s=f.lstat()
        if not stat.S_ISREG(s.st_mode) or s.st_nlink!=1 or s.st_uid!=uid: stop('Unsafe private file')
    else:
        with f.open('x') as fp:
            if f==token: fp.write(secrets.token_hex(32)+'\n')
    f.chmod(0o600)
if not re.fullmatch(b'[a-f0-9]{64}\n?',token.read_bytes()):stop('Existing token format is unexpected')
cfg={
 'Label':label, 'ProgramArguments':[str(binary),'app-server','--listen','ws://127.0.0.1:8390','--ws-auth','capability-token','--ws-token-file',str(token)],
 'RunAtLoad':True, 'KeepAlive':True, 'ThrottleInterval':10,
 'WorkingDirectory':str(home),
 'EnvironmentVariables':{'HOME':str(home),'VOLTA_HOME':str(home/'.volta'),'PATH':str(home/'.volta/bin')+':/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin','LANG':'en_US.UTF-8'},
 'Umask':0o077, 'StandardErrorPath':str(log)
}
with agent.open('xb') as fp: plistlib.dump(cfg,fp)
sp.run(['/usr/bin/plutil','-lint',str(agent)],check=True)
sp.run(['/bin/launchctl','bootstrap',domain,str(agent)],check=True)
for _ in range(65):
    if is_ready():break
    time.sleep(.2)
else: stop('Not ready. Check launchctl status and error log.')
print('ready',target,'token mode',oct(token.stat().st_mode & 0o777))
for line in job().stdout.splitlines():
    if line.strip().startswith(('state =','pid =','runs =','properties =')):print(line.strip())
