#!/bin/zsh -f
set -euo pipefail
umask 077
export PATH="$HOME/.volta/bin:/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
cd "$HOME"
if ! command -v codex >/dev/null; then
  print -u2 '找不到本机的 Codex，请先检查安装。'
  exit 1
fi
state="$HOME/Library/Application Support/CodexAndroidLocal"
key="$state/access-token"
if [[ -L "$state" || -L "$key" ]]; then
  print -u2 '令牌位置为符号链接，已停止。'
  exit 1
fi
/bin/mkdir -p "$state"
/bin/chmod 700 "$state"
if [[ ! -e "$key" ]]; then
  (set -C; /usr/bin/openssl rand -hex 32 > "$key")
fi
if [[ ! -f "$key" || ! -O "$key" ]] || ! /usr/bin/grep -Eq '^[0-9a-f]{64}$' "$key"; then
  print -u2 '本机专用令牌异常，已停止。'
  exit 1
fi
/bin/chmod 600 "$key"
print '手机连接 VPN 后，在 Codex Android 中选 SSH 代理。'
print 'SSH 主机 10.130.0.141    端口 22    用户 justonetree'
print 'Codex 地址 ws://127.0.0.1:8390'
print '首次请在弹窗中点「查看令牌」，仅填入你信任的客户端。'
/usr/bin/osascript - "$key" >/dev/null <<'APPLESCRIPT'
on run argv
  set choice to button returned of (display dialog "仅在 Mac 本机启动 Codex 服务。手机通过 SSH 代理连接。首次配对可查看专用令牌，请勿将它发给他人。" buttons {"取消", "查看令牌", "启动"} default button "启动" cancel button "取消" with title "Codex Android")
  if choice is "查看令牌" then
    set tokenFile to POSIX file (item 1 of argv)
    set secretText to paragraph 1 of (read tokenFile as «class utf8»)
    display dialog "下方是手机端的专用令牌。填入后点「启动」，再测试连接。不要分享或截图。" default answer secretText buttons {"取消", "启动"} default button "启动" cancel button "取消" with title "Codex Android"
  end if
end run
APPLESCRIPT
if /usr/bin/nc -z -w 1 127.0.0.1 8390 2>/dev/null; then
  print '8390 端口已在使用，未重复启动。请确认原服务仍在运行。'
  exit 1
fi
print '正在启动。请保留此窗口，可最小化。结束任务后按 Control+C 停止服务。'
exec codex app-server --listen ws://127.0.0.1:8390 --ws-auth capability-token --ws-token-file "$key"
