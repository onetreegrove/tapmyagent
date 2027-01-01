# Mac 与 Android 交付演练

两个产品分别组装、校验和签署更新清单。演练不会创建标签、发布 GitHub Release 或替换本机已安装的服务。交付目录位于 Git 忽略的 `artifacts/distribution/`。已有同名目录时请先归档，脚本不会覆盖。

## 本地演练

从仓库根目录执行。使用 Apple Silicon Mac、完整 Xcode、Rust stable、Python 3.9+ 和 Rosetta。两个架构的程序都需要能在构建机上运行。Android 另按[客户端构建说明](../client/README.md#android)准备 Bun、JDK 21、CMake、Android SDK 和 NDK。

```sh
rustup target add aarch64-apple-darwin x86_64-apple-darwin aarch64-linux-android
cargo fetch --locked --manifest-path gateway/Cargo.toml
cargo fetch --locked --manifest-path client/src-tauri/Cargo.toml
python3 scripts/release.py gateway
(cd client && bash scripts/mobile.sh android-candidate --code 1003)
python3 scripts/release.py android --code 1003
```

| 目录示例 | 交付内容 | 验证范围 |
| --- | --- | --- |
| `gateway-0.2.0-rc.4-internal` | ARM64、x86_64 两份 PKG | 解包核对标识、路径、版本、架构和程序内容。临时 HOME 测试首次安装、TLS、无授权拒绝、异常退出与重启 |
| `android-1003-internal` | ARM64 APK | 检查独立包名、版本、启动入口、权限、调试标记、v2/v3 签名和 16 KiB ZIP 对齐 |

Mac 演练为可执行文件做 ad hoc 签名，PKG 无 Developer ID 签名和 Apple 公证。Android 从当前工作区复制构建输入，包含未提交且未被忽略的客户端源码。构建使用独立的 `com.tapmyagent.client.candidate` 和一次性证书，不声明安装来源权限。构建结束后清除临时密钥。工作区摘要见 `build.json` 的 `source` 字段。演练包文件名带 `-internal`，不生成 `update.json`。不同批次的演练包不能相互覆盖。验证同签名升级与回退请使用[三包演练](../client/README.md#android-签名与回退)。

[手动流水线](../.github/workflows/distribution.yml)使用只读仓库权限，运行防误发测试和上述两组构建。仅在手动触发时上传演练产物到 Actions，保留 7 天。流水线不注入正式密钥，不调用公证或发布命令。确认目标仓库及产物可见范围后再触发。

## 交付前复核

- 各目录分别附 `INSTALL.md`、`PRIVACY.md`、`THIRD_PARTY.md`、`NOTICES.txt`、`build.json` 与 `SHA256SUMS`。在目录内运行 `shasum -a 256 -c SHA256SUMS`。从可信渠道独立确认签名和校验清单。两个目录中有同名文件，请勿合并。
- Mac 清单取两种架构的 Cargo 依赖并集。Android 按构建时的 Rust 普通依赖、Bun 生产依赖、Gradle Release 运行库和 APK 中的声明汇总。清单可能包含编译工具。对外提供前逐项核对许可文本、署名、源码提供方式及项目自身的分发授权，特别是 MPL-2.0 条目和 Maven 依赖。自动采集结果不构成许可审批。
- 对照[隐私说明](privacy.md)复核配对凭据、草稿、代理、日志、备份和更新请求。核查 APK 权限，确认不附带开发者路径、私钥、设备库、真实日志或本机配置。
- 版本、授权兼容性、待确认发送、已知问题与回退办法应写入发布说明。每个平台独立核对[更新标签和清单约定](../updates/README.md)。发布前保留原安装包及同证书、更高构建号的可用回退方案。

## 正式签名路径

使用经过评审的干净 Git 提交。以下命令与演练分开，需发布负责人准备相应凭据。脚本只组装本地目录。明确指定 `--notarize` 才会将签名后的 PKG 送交 Apple 公证。

**Mac**　预先在钥匙串配置 Developer ID Application、Developer ID Installer 与公证描述文件。环境变量 `MAC_APP_IDENTITY`、`MAC_INSTALLER_IDENTITY` 填完整身份名称，`NOTARY_PROFILE` 填公证描述文件名。单独使用 `--signed` 只签名并校验，不提交公证。完整交付先申请公证，通过后装订票据、验证并执行系统评估，最后计算摘要。

```sh
python3 scripts/release.py gateway --signed --notarize --notes "$NOTES" --key "$SIGNING_KEY"
```

**Android**　先核对目标版本、递增的 versionCode 及[固定签名指纹](../client/scripts/android-signer.sha256)。组装使用当前提交生成的正式包，二次校验证书与安装来源权限。

```sh
(cd client && bun run android:release --code "$CODE")
python3 scripts/release.py android --code "$CODE" --signed --notes "$NOTES" --key "$SIGNING_KEY"
```

`SIGNING_KEY` 是更新清单签名私钥的路径，存放在仓库与交付目录外。更新清单签名与 APK、PKG 签名相互独立。缺少 `update.json` 或 `build.json` 中的 `updateSigned` 为 false 时，不能用于在线更新。各产品复核完毕后分别使用记录的标签与同目录文件，公开发布另行授权。
