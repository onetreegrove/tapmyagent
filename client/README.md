# TapMyAgent Preview

独立的 Tauri 2 + Vue 3 + Rust 只读原型。启动默认显示离线示例，不会自动连接网关。手机布局点左上角切换引擎和会话。浏览器只能看示例。

## 本机运行

准备 Bun、Rust stable 和 [Tauri 平台依赖](https://v2.tauri.app/start/prerequisites/)。在本目录运行以下命令。

```sh
bun install --frozen-lockfile
bun run tauri dev
```

单独运行前端用 `bun run dev`。在 Mac 上打包调试应用用 `bun run tauri build --debug --bundles app`，产物位于 `src-tauri/target/debug/bundle/macos/`。
## 手机端构建

以下命令均在 `client/` 运行。首次构建前执行 `bun install --frozen-lockfile`。脚本在缺少原生工程时调用 Tauri 初始化，默认仅构建 ARM64 真机目标。前端资源随应用打包。两端的预览标识均为 `com.tapmyagent.client.preview`。

`src-tauri/gen/` 由工具生成，不提交到 Git。持久修改放在 Tauri 配置、构建脚本和 `src-tauri/mobile/`。构建脚本不会自动安装、上传或发布应用。

### Android

本机采用 JDK 21、CMake、Android SDK 37.0 和 NDK 29。需要可用的 Android 命令行工具。设置 `ANDROID_HOME` 指向 SDK 根目录，在 Mac 上默认使用 `~/Library/Android/sdk`。若使用其他 NDK 路径，请设置 `NDK_HOME`。

```sh
rustup target add aarch64-linux-android
sdkmanager --sdk_root="$ANDROID_HOME" 'platform-tools' 'platforms;android-37.0' 'build-tools;36.0.0' 'build-tools;37.0.0' 'ndk;29.0.14206865'
bun run android:device
```

构建输出到 仓库根目录的 `artifacts/mobile/` 下的 `TapMyAgent-arm64-debug.apk`。脚本检查 APK 签名、包名、ABI、局域网权限声明和 ZIP 对齐。调试签名由本机 Android 工具链管理，同一设备覆盖安装需使用相同签名。ADB 连接且授权后可运行以下命令。

```sh
adb devices -l
adb install -r ../artifacts/mobile/TapMyAgent-arm64-debug.apk
adb shell am start -n com.tapmyagent.client.preview/.MainActivity
```

Android 17 及以上在用户提交配对时才请求[局域网权限](https://developer.android.com/privacy-and-security/local-network-permission)。拒绝后应在系统设置恢复授权。权限桥接由 Rust 构建脚本添加到生成工程中，不持有配对码或令牌。

### iPhone

使用安装了 iOS 平台的完整 Xcode、XcodeGen 和 CocoaPods。用 `xcodebuild -showsdks` 核对 SDK。若归档提示缺少目标，在 Xcode 的 Settings → Components 补齐匹配的 iOS 平台。仅安装命令行工具不足以打包。

```sh
rustup target add aarch64-apple-ios
bun run ios:unsigned
```

脚本检查 iPhoneOS 平台、ARM64 架构、包标识和局域网用途说明。未签名归档位于仓库根目录的 `artifacts/mobile/TapMyAgent-iphoneos-arm64-unsigned.xcarchive.zip`，用于验证编译和链接，不能直接安装到 iPhone。准备好 Xcode 账号、Apple Development 身份、开发团队以及覆盖测试设备与应用标识的开发描述文件后，在终端设置 `APPLE_DEVELOPMENT_TEAM` 并执行 `bun run ios:device`。开发签名导出使用 debugging 模式。不要把证书、私钥、描述文件或团队配置提交到仓库。

### 首次装机检查

1. 不运行 Vite，启动后检查离线示例、引擎切换、侧栏与代码块滚动。
2. 用 Mac 的局域网或 VPN 地址配对，不能用手机自身的 localhost。验证首次授权、拒绝后的提示和恢复。
3. 先试只读设备，确认 AGY 会话与桌面一致，Codex 不可访问。撤销设备后刷新，应拒绝读取。当前退出进程后需重新配对。

## 读取现有网关

1. 按[网关手册](../gateway/README.md#配对和权限)生成一次性码。建议先用只读码查看 AGY。Codex 需要操作权限，该授权本身具备写权限，原型仅暴露查询操作。
2. 在应用中点「连接网关」，输入 WSS 根地址和配对码。默认使用 webpki-roots 公共根证书。自签名部署需从可信 Mac 复制公开的 mac-public.pem 全文，作为此次连接的唯一信任根。不要填写私钥。证书域名和有效期仍须匹配。
3. 选择引擎查看前 50 个会话和最近 20 轮文字摘要。搜索仅过滤已加载的标题与项目。点刷新重新查询。每次请求独立建立 WSS，没有后台订阅、自动重试、消息发送或工具执行。
4. 点「管理」断开。令牌只在 Rust 进程内保存，退出后需重新配对。断开不会撤销服务端授权，请在 Mac 使用 devices 和 revoke 清理测试设备。

## 验证

```sh
bun run build
cargo test --locked --manifest-path src-tauri/Cargo.toml --lib
cargo build --locked --manifest-path ../gateway/Cargo.toml
bun smoke.ts
```

最后两步用于 macOS 联调，需要 Bun 和 OpenSSL。测试复用仓库的隔离网关及合成 AGY 数据，在回环地址生成临时 TLS 服务，验证拒绝未信任证书、配对、目录和历史文本。不会使用真实配对码或向模型发消息。
