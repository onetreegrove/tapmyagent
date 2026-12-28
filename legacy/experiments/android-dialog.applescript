on run argv
  set choice to button returned of (display dialog "仅在 Mac 本机启动 Codex 服务。手机通过 SSH 代理连接。首次配对可查看专用令牌，请勿将它发给他人。" buttons {"取消", "查看令牌", "启动"} default button "启动" cancel button "取消" with title "Codex Android")
  if choice is "查看令牌" then
    set tokenFile to POSIX file (item 1 of argv)
    set secretText to paragraph 1 of (read tokenFile as «class utf8»)
    display dialog "下方是手机端的专用令牌。填入后点「启动」，再测试连接。不要分享或截图。" default answer secretText buttons {"取消", "启动"} default button "启动" cancel button "取消" with title "Codex Android"
  end if
end run
