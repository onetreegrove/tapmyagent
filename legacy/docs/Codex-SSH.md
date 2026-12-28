**Codex Android｜手机 SSH 专用修订版**

请用这条替换上一条。用 justonetree 登录 Mac，不用 sudo。每段可单独复制。刚检查时，Mac 桌面已登录，ChatGPT 和旧 8390 正在运行，8391 尚未启动。先做第 1～4 步即可试用手机，不需要退出桌面端。

**1. 预检**
```bash
"$HOME/Library/CodexSharePilot/ssh-test2/share-ssh" preflight
```
看到“通过”再继续。后台仍依赖 Mac 上这个账号已登录图形桌面。只有 SSH 登录且没有图形会话时，先停在这里。

**2. 启动共享服务及登录自启，再检查**
```bash
"$HOME/Library/CodexSharePilot/ssh-test2/share-ssh" install
```
```bash
"$HOME/Library/CodexSharePilot/ssh-test2/share-ssh" status
```
看到“通过 · 后台、证书、匿名拒绝、令牌及 WebSocket 握手”再继续。8391 允许内网可达设备尝试认证，保留 8390。SSH 断开后后台由 launchd 管理。Mac 休眠或注销会影响连接。

**3. 在手机 SSH 终端查看 8391 的 Token**
旧命令会在 Mac 上弹窗并复制到 Mac 剪贴板。请关闭会话录制、日志和共享屏幕，仅在自己的私密终端运行下面这条。
```bash
/bin/cat "$HOME/Library/CodexSharePilot/access-token"
```
长按复制完整的 64 位小写十六进制字符，不带空格、换行或 Bearer 前缀。窄屏可能折行。不要截图、转发或贴回聊天。填好后清除手机剪贴板和 SSH 客户端回滚记录。普通 clear 不能保证删除历史输出。

**4. 手机连接**
已装 test.2 可直接连接。否则用手机 SSH 客户端的 SFTP 功能下载这个文件，在 Android 兼容环境安装。原先的 open -R 只会在 Mac 上显示文件。
`/Users/justonetree/Library/CodexSharePilot/ssh-test2/Codex-Android-0.1.6-test.2.apk`

保持 VPN 连接，在「Codex 测试」新增「Mac 共享」。地址填 `wss://10.130.0.141:8391`，选「直连」和 Capability Token，粘贴第 3 步的值，测试、保存并选中。先在手机新建会话发“只回复收到，不改文件”。本机检查通过后，手机仍需要能经 VPN 访问 TCP 8391。

**可选 A · 让 Mac 桌面端加入共享**
如果只是手机干活，到第 4 步就可以。要同步桌面端，先确认所有桌面任务已完成、工作已保存。退出会断开当前桌面会话。无法确认就先跳过。
```bash
"$HOME/Library/CodexSharePilot/ssh-test2/share-ssh" desktop-state
```
若正在运行且确认能退出，执行下条并在 SSH 提示时输入 QUIT。
```bash
"$HOME/Library/CodexSharePilot/ssh-test2/share-ssh" quit
```
确认已退出或原本未运行，再执行下条。若无法退出、提示权限不足或仍在等待桌面确认，请停下，不要强杀进程。
```bash
"$HOME/Library/CodexSharePilot/ssh-test2/share-ssh" desktop
```
```bash
"$HOME/Library/CodexSharePilot/ssh-test2/share-ssh" desktop-state
```
这会请求在 Mac 图形会话中打开 ChatGPT。看到 PID 只说明进程在运行，双向同步还需在桌面上核对同一条会话。今后完全退出后仍需用 desktop 命令启动。旧会话若报 active writer，等原实例释放后在手机点「重试加入」，不要删锁文件。

**可选 B · 仅需停用时执行**
等所有共享任务完成，先按 A 退出桌面端，执行下条并输入 STOP。这会断开 8391，撤销共享自启，保留令牌和原 8390。
```bash
"$HOME/Library/CodexSharePilot/ssh-test2/share-ssh" stop
```
手机切回旧 8390。如需恢复普通桌面端且 Mac 图形会话可用，再执行下面这条。
```bash
/usr/bin/open "/Applications/ChatGPT.app"
```
