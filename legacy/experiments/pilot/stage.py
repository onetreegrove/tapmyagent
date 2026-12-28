from pathlib import Path
import runpy
config=runpy.run_path('outputs/Codex-Share/manage.py')
print('desktop already running:',config['desktop_running']())
config['prepare']()
print('Staged private files, no service activated. Permissions:',oct(config['ROOT'].stat().st_mode&511))
