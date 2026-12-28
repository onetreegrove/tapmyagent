#!/bin/zsh -f
set -eu
key="$HOME/Library/Application Support/CodexAndroidLocal/access-token"
if [[ ! -f "$key" || ! -O "$key" || -L "$key" ]]; then
  print -u2 '没有找到本机专用令牌。'
  exit 1
fi
/usr/bin/osascript - "$key" >/dev/null <<'APPLESCRIPT'
on run argv
  set response to display dialog "请在私密环境中查看。此令牌可以控制本机 Codex，请勿截图、转发或发到聊天中。" with title "Codex Android 配对" buttons {"关闭", "查看令牌"} default button "关闭"
  if button returned of response is "查看令牌" then
    set tokenFile to POSIX file (item 1 of argv)
    set secretText to paragraph 1 of (read tokenFile as «class utf8»)
    display dialog "请将下方完整内容填入 Codex Android 的 Token 栏。窗口将在两分钟后关闭。" default answer secretText buttons {"关闭"} default button "关闭" giving up after 120 with title "Codex Android 配对"
  end if
  return
end run
APPLESCRIPT
