set tokenPath to POSIX path of (path to library folder from user domain) & "CodexSharePilot/access-token"
set t to paragraph 1 of (read POSIX file tokenPath as «class utf8»)
set a to display dialog "共享服务使用独立令牌。只填入 Codex 测试的 8391 服务器，请勿发给他人。" buttons {"取消", "复制令牌"} default button "复制令牌" cancel button "取消" with title "Codex 共享服务"
if button returned of a is "复制令牌" then set the clipboard to t
return ""