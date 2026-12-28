**Codex Android 共享会话｜Mac 终端命令**

在 Mac 的「终端」中逐步执行，每段都能单独复制。遇到报错先停下。共享模式用 8391，保留原来的 8390。

**1. 找到测试版 APK**
```bash
/usr/bin/open -R "$HOME/wwwroot/tapmyagent/artifacts/android/Codex-Android-0.1.6-test.2.apk"
```
这会在访达中选中安装包。把它传到手机，在 Android 兼容环境中安装。可以覆盖 test.1，已装 test.2 可跳过。

**2. 启用共享服务和登录自启（首次执行）**
```bash
"$HOME/wwwroot/tapmyagent/legacy/Codex-Share/1 启用共享服务.command"
```
服务绑定 Mac 内网地址，不限制手机 IP。能访问该地址的设备都可尝试认证，请勿映射到公网。

**3. 检查服务**
```bash
"$HOME/wwwroot/tapmyagent/legacy/Codex-Share/检查共享连接.command"
```
检查通过后再继续。这一步只验证 Mac 本机。

**4. 退出原桌面端**
等现有任务结束并保存工作后再执行。已完全退出可跳过。
```bash
/usr/bin/osascript -e 'tell application id "com.openai.codex" to quit'
```

**5. 用共享模式重新打开桌面端**
```bash
"$HOME/wwwroot/tapmyagent/legacy/Codex-Share/2 以共享模式打开桌面端.command"
```
以后每次完全退出后，都要用这条命令打开共享桌面端。登录自启只负责后台服务。

**6. 在 Mac 本地复制共享令牌**
```bash
"$HOME/wwwroot/tapmyagent/legacy/Codex-Share/3 复制共享令牌.command"
```
在弹窗中确认。请通过可信方式把令牌填到手机，不要发到聊天里。旧 8390 的令牌不能用。

**7. 手机连接（无需命令）**
连上 VPN，在「Codex 测试」里添加服务器「Mac 共享」。
WebSocket URL 填 `wss://10.130.0.141:8391`，代理选「直连」，认证选 Capability Token，填入第 6 步的新令牌。测试连接、保存，切到「Mac 共享」。用完后清空剪贴板。

**8. 验证双端同步**
在共享桌面端新建会话，发送“只回复收到，不改文件”。等回复后，在手机打开同一会话发一句话，确认 Mac 能看到。如果旧会话显示「只读历史」，等原实例结束任务并释放会话，再点「重试加入」。不要删除锁文件。

**仅需恢复旧模式时执行，正常使用到第 8 步结束**
等共享任务结束，按第 4 步完全退出桌面端。执行下面的命令并确认停用，这会撤销共享服务的登录自启。
```bash
"$HOME/wwwroot/tapmyagent/legacy/Codex-Share/停用共享服务.command"
```
停用成功后正常打开桌面端，手机切回原来的 8390 配置。
```bash
/usr/bin/open "/Applications/ChatGPT.app"
```
