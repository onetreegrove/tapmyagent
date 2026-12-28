#!/bin/zsh -f
set -euo pipefail
domain="gui/$(/usr/bin/id -u)"
label=com.local.codex-android
agent="$HOME/Library/LaunchAgents/$label.plist"
host=10.130.0.141
if [[ "$(/usr/sbin/ipconfig getifaddr en1 || true)" != "$host" ]]; then
  print -u2 '当前 Mac 的内网地址已变，请先检查网络和登录项中的监听地址。'
  exit 1
fi
if ! /bin/launchctl print "$domain/$label" >/dev/null 2>&1; then
  /bin/launchctl bootstrap "$domain" "$agent"
fi
/bin/launchctl kickstart "$domain/$label"
for attempt in {1..30}; do
  if /usr/bin/curl --noproxy '*' --max-time 1 -fsS "http://$host:8390/readyz" >/dev/null 2>&1; then
    print 'Codex 服务已就绪。手机保持 VPN 连接，代理选「直连」。'
    print "WebSocket URL   ws://$host:8390"
    print '服务由 macOS 在后台运行，关闭此窗口不会停止服务。'
    exec /bin/zsh -f "${0:A:h}/查看 Codex Android 令牌.command"
  fi
  sleep 0.5
done
print -u2 '服务尚未就绪，请检查 Codex Android 登录项和网络地址。'
exit 1
