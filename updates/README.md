# 手动更新与离线签名

Android 正式包和 Mac 网关共享 [feed.rs](feed.rs)。只在用户主动检查时读取 GitHub 仓库 `onetreegrove/tapmyagent` 最近 30 条发布。两个产品独立发版。原生版的 `v…` 标签不参与选择。正式版本忽略预发布和 RC。RC 可以升级到后续 RC 或正式版本。没有适用条目时不会下载包。

| 项目 | Android | Mac |
| --- | --- | --- |
| 标签示例 | `tauri-android-v0.1.2-1002` | `tauri-gateway-v0.2.0-rc.5` |
| product | `com.tapmyagent.client` | `tapmyagent-gateway` |
| 文件示例 | `TapMyAgent-0.1.2-1002-arm64.apk` | `TapMyAgent-Mac-0.2.0-rc.5-arm64.pkg`、`TapMyAgent-Mac-0.2.0-rc.5-x86_64.pkg` |
| code | Android versionCode 必须严格增加，versionName 不得降低 | 主、次、修订号按千进制合并后乘以 100，再加 RC 序号 1–98 或正式版标记 99 |
| SHA-256 字段 | android | arm64、x86_64 |

每个标签单独附加 `update.json`。沿用 main 的 RSA 公钥、SHA256withRSA 签名和 Base64 信封格式。[public.b64](public.b64) 是原生版公开密钥的 PKCS#1 DER 编码，[fixture.sig](fixture.sig) 是 main 已有的公开验签样本。载荷含 product、version、code、notes 和对应平台的包摘要。验签覆盖原始载荷字节，下载链接由程序拼出。列表最多 4,000,000 字节，清单最多 65,536 字节，每个包最多 200,000,000 字节。Mac PKG 需能由 pkgutil 展开为 `Payload/tapmyagent`，可执行文件的版本必须与清单一致。

## 发布前检查

优先使用[交付脚本](../docs/release.md)检查安装包与渠道，再签署更新清单并汇总最终 SHA256SUMS。下列低层命令只适用于已单独完成这些安装包检查的正式产物。

1. 在独立目录存放已核对的正式产物。先完成 Android 包签名与[内测交付校验](../client/README.md#android-内测交付)，或分别核对 Mac 两种架构、版本及分发签名。清单签名只覆盖版本信息与包摘要。
2. 准备不超过 3500 字的 UTF-8 更新说明。将已有的清单签名私钥保存在发布目录外，只允许本人读取。不要将私钥加入项目。示例从仓库根目录执行，变量仅表示文件路径。

```sh
python3 updates/sign.py tauri-android-v0.1.2-1002 "$ANDROID_DIST" --notes "$NOTES" --key "$SIGNING_KEY"
python3 updates/sign.py tauri-gateway-v0.2.0-rc.5 "$MAC_DIST" --notes "$NOTES" --key "$SIGNING_KEY"
```

3. 脚本核对内置公钥、包名对应的文件名与大小，生成新清单。拒绝覆盖已有清单。生成后再汇总最终校验文件。脚本不会上传或发布任何内容。
4. `python3 updates/test_sign.py` 使用一次性密钥。两个 Rust 工程的单测覆盖验签、渠道和摘要，macOS 网关测试另建一次性 PKG，验证升级及本地回退。
