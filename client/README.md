# TapMyAgent Preview

独立的 Tauri 2 + Vue 3 + Rust 只读原型。启动默认显示离线示例，不会自动连接网关。手机布局点左上角切换引擎和会话。浏览器只能看示例。

## 本机运行

准备 Bun、Rust stable 和 [Tauri 平台依赖](https://v2.tauri.app/start/prerequisites/)。在本目录运行以下命令。

```sh
bun install --frozen-lockfile
bun run tauri dev
```

单独运行前端用 `bun run dev`。在 Mac 上打包调试应用用 `bun run tauri build --debug --bundles app`，产物位于 `src-tauri/target/debug/bundle/macos/`。移动工程按目标平台执行 `bun run tauri android init` 或 `bun run tauri ios init`，再执行对应的 `android dev` 或 `ios dev`。生成的原生工程不纳入 Git。移动端仍需验证工具链、签名、网络权限与真机行为。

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
