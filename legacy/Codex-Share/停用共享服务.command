#!/bin/zsh -f
set -eu
umask 077
/usr/bin/osascript -e 'display dialog "这会断开共享端并中断仍在运行的共享任务。请先保存工作并退出共享桌面端。原 8390 服务不受影响。" buttons {"取消","确认停用"} default button "取消" cancel button "取消"' >/dev/null
exec /opt/homebrew/bin/python3.13 -I "${0:A:h}/manage.py" stop
