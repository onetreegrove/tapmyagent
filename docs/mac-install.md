# TapMyAgent Mac 网关安装

核对可信来源、签名状态和 `SHA256SUMS`。在解压目录运行 `shasum -a 256 -c SHA256SUMS`。Apple Silicon 选择 `arm64`，Intel 选择 `x86_64`。两种包使用相同标识和安装位置，只需安装对应的一份。

查看 `build.json`。文件名含 `-internal` 的包只用于隔离验证，PKG 未经 Developer ID 签名或 Apple 公证。请勿绕过系统安全提示。正式包应核对 `pkgutil --check-signature 包文件`、`xcrun stapler validate 包文件` 和 `spctl --assess --type install 包文件` 的结果。校验文件不能单独证明发布者身份。

## 安装与升级

PKG 只提供 `/usr/local/libexec/tapmyagent/tapmyagent`，不会自动注册登录项、启动服务或替换用户目录中的网关。以下操作均使用已登录桌面的普通用户，逐步确认结果。

- **首次安装**　在个人目录创建 `config.local.json`，例如 `{"host":"mac.example.org","tlsDirectory":"~/Library/Application Support/TapMyAgentTLS"}`。替换成这台 Mac 可绑定且客户端能访问的主机名。使用新的证书目录时会生成自签名证书。
- **已有 Rust 安装**　确认没有处理中的任务和待核对的消息，备份后执行 `~/.local/bin/tapmyagent stop`，再执行 `~/.local/bin/tapmyagent upgrade /usr/local/libexec/tapmyagent/tapmyagent`。回退到上一个 Rust 版本时先停服务，再执行 `~/.local/bin/tapmyagent rollback`。
- **已有 Python 安装**　先用 `/usr/local/libexec/tapmyagent/tapmyagent migrate --check` 预检。确认任务空闲、退出 AGY、停止网关并备份，随后用同一路径执行 `migrate`。回退时恢复扩展启用状态，退出 AGY、停服务，再执行 `~/.local/bin/tapmyagent rust-backout`。保留 Python、Bun、Node 和原源码。切换版本请勿使用 `uninstall`，它会撤销设备授权。

仅首次安装需要执行下一条命令。

```sh
/usr/local/libexec/tapmyagent/tapmyagent setup config.local.json
```

安装、升级或回退后检查服务。

```sh
~/.local/bin/tapmyagent doctor
~/.local/bin/tapmyagent start
~/.local/bin/tapmyagent status
```

## 配对

只读 AGY 使用 `~/.local/bin/tapmyagent pair --read-only`。操作 AGY 或访问 Codex 使用 `~/.local/bin/tapmyagent pair`。仅向本人设备提供配对码和 `~/Library/Application Support/TapMyAgent/server/mac-public.pem` 公开证书，不要分享私钥。数据保留与撤权见 PRIVACY.md，第三方清单与许可文本见 THIRD_PARTY.md 和 NOTICES.txt。
