from pathlib import Path
import subprocess as sp, tempfile, sys, runpy, os
g=runpy.run_path(str(Path(__file__).resolve().parents[2]/'outputs/Codex-Share/manage.py'))
if len(sys.argv)>1:
 r=Path(sys.argv[1])
 for t in [None,(r/'access-token').read_bytes().strip()]:
  g['exchange']('127.0.0.1',int(sys.argv[2]),g['HERE']/'mac-public.pem',t)
 print("Manager certificate and WSS auth checks OK")
 sys.exit()
g=g['install'].__globals__
base=Path(tempfile.mkdtemp(dir=Path(__file__).resolve().parent))
g.update(ROOT=base/'lib',AGENTS=base/'agents',SOCK=base/'lib/server.sock')
g['gw'].HOST='127.0.0.1'
g['gw'].PORT=0
running=set()
def ctl(cmd,*args):
 if cmd=='print': return sp.CompletedProcess([],int(args[0].split('/')[-1] not in running))
 if cmd=='bootstrap':
  sp.run(['/usr/bin/plutil','-lint',args[1]],check=True)
  running.add(Path(args[1]).stem)
 elif cmd=='bootout':running.remove(args[0].split('/')[-1])
 return sp.CompletedProcess([],0,'','')
g.update(ctl=ctl,check=lambda:None)
g['install']();g['install']();assert len(running)==2
g['stop']();assert not running and not list(g['AGENTS'].glob('*'))
g.update(check=lambda:(_ for _ in ()).throw(ValueError('forced error')))
try:g['install']()
except ValueError:pass
assert not running and not list(g['AGENTS'].glob('*'))
print('Simulated login job install / stop / rollback OK')
