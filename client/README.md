# TapMyAgent Preview

独立的 Tauri 2 + Vue 3 + Rust 原型，支持 Codex 和 AGY 原会话续聊。未保存配对时启动显示离线示例。Android 可选择保存配对并在启动时重新连接。手机布局点左上角切换引擎和会话。浏览器只能看示例。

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

构建输出到仓库根目录的 `artifacts/mobile/` 下的 `TapMyAgent-arm64-debug.apk`。脚本检查 APK 签名、包名、ABI、局域网权限声明和 ZIP 对齐。调试签名由本机 Android 工具链管理，同一设备覆盖安装需使用相同签名。使用支持 ARM64 的手机或模拟器。网络调试可先用 `adb connect 主机:端口` 连接可信设备。根据 `adb devices -l` 的结果设置 `SERIAL`，网络设备使用完整的主机和端口。

```sh
adb devices -l
SERIAL=emulator-5554  # 换成目标设备序列号
adb -s "$SERIAL" install -r ../artifacts/mobile/TapMyAgent-arm64-debug.apk
adb -s "$SERIAL" shell am start -n com.tapmyagent.client.preview/.MainActivity
```

Android 17 及以上在用户提交配对时才请求[局域网权限](https://developer.android.com/privacy-and-security/local-network-permission)。拒绝后应在系统设置恢复授权。[Android 桥接](src-tauri/mobile/AndroidBridge.java)由 Rust 构建脚本加入生成工程，负责权限、可选的凭据加密、系统栏和键盘适配，以及用户主动触发的代码复制。

### Android 签名与回退

各通道独立存储设备授权和待核对记录。首次安装正式包需要重新配对。请先在原应用核对未完成的发送。

| 通道 | 包名 | 签名 |
| --- | --- | --- |
| 调试 | `com.tapmyagent.client.preview` | 本机调试证书 |
| 升级演练 | `com.tapmyagent.client.rehearsal` | 同批三个包共用一把临时密钥，构建后销毁密钥 |
| 正式签名候选 | `com.tapmyagent.client` | [项目固定证书指纹](scripts/android-signer.sha256) |

在 macOS 安装上述工具及 Python 3.9 或更高版本后，从 `client/` 运行。以下是本轮构建示例。脚本默认从 Git 的 `HEAD` 导出客户端，不包含未提交的改动。仅选择受信任的提交，构建过程会运行该提交中的代码。

```sh
bun run android:rehearse --baseline 98cf60e
bun run android:release --code 1001 --revision d82c6fe
(cd ../artifacts/mobile/release-1001 && shasum -a 256 -c SHA256SUMS)
```

[构建脚本](scripts/android_release.py)在临时工程中生成 Android 入口，检查包名、版本、ARM64、权限声明、调试标记、签名和 16 KiB ZIP 对齐。输出目录包含 APK、校验清单 `SHA256SUMS` 和记录提交、版本、签名指纹的 `build.json`。同名输出目录已存在时会停止，复测前请归档已有产物。

正式签名使用 `~/.local/share/tapmyagent/release-keys/` 中已有的 `release.p12` 和单行 `password` 文件，密钥别名为 `tapmyagent`。目录和文件仅允许当前用户访问。缺失或指纹不符时应恢复原备份。脚本不会创建或替换正式密钥。演练无需正式密钥。

#### 保留凭据的升级演练

1. 从仓库根目录的 `artifacts/mobile/rehearsal/` 取同一批 APK。在未安装演练包的模拟器上先装 1000，配对隔离网关并勾选加密保存，核对一个已知会话并记录设备 ID。
2. 用 `adb -s "$SERIAL" install -r APK文件路径` 依次覆盖安装 1001 和 1002。每次安装后启动并强停重启，核对会话、设备 ID、授权数量和角色。期间不再申请配对码，也不卸载或清除应用数据。
3. 1002 来自基线代码。实际回退前先验证旧代码能读当前凭据格式，再用 `bun run android:release --revision 已验证的提交 --code 更高版本号` 构建。Android 会阻止直接安装更低版本号，详见 [Android 应用版本控制](https://developer.android.com/studio/publish/versioning)。
4. 测试结束后在应用内断开网关，在网关侧撤销测试设备。卸载演练包时确认包名以 `.rehearsal` 结尾。

### Android 内测交付

从 `client/` 运行 `bun run android:deliver --code 构建编号`。脚本会核对正式包的摘要、包名、版本、架构、签名指纹和对齐，随后在 `artifacts/mobile/delivery-构建编号/` 下生成 ZIP 与外部 `SHA256SUMS`。它不读取签名私钥，不覆盖已有交付目录，也不会上传文件。ZIP 仅含 APK、构建记录、[安装说明](../docs/android-install.md)、[隐私说明](../docs/privacy.md)、依赖清单、许可文本和包内校验清单。

新版正式构建在签名前从临时工程离线采集 Android ARM64 的 Cargo 普通依赖、Bun 生产依赖和 Gradle Release 运行库，随 APK 保存 `THIRD_PARTY.md` 和 `NOTICES.txt`。若缺少本地 POM、许可声明或所需许可文本，先核查依赖及缓存再构建。交付前需人工复核署名、通知与源码提供要求。

历史构建 1001 缺少随包归档的清单。仅在可核对原始提交、依赖锁文件、本机 Android 生成工程和离线缓存时，用以下命令补录。清单将注明补录来源，无法据此证明原构建的完整依赖状态。

```sh
bun run android:deliver --code 1001 --backfill
(cd ../artifacts/mobile/delivery-1001 && shasum -a 256 -c SHA256SUMS)
```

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
3. 先试只读设备，确认 AGY 会话与桌面一致，Codex 不可访问。撤销设备后刷新，应拒绝读取。再用操作码测试两个引擎。若勾选保存，强制停止再启动应用应能重新读取。

## 读取现有网关

1. 在 Mac 执行 `~/.local/bin/tapmyagent pair` 以读取两个引擎的会话，并向可用的原会话发消息。只看 AGY 时请用 `~/.local/bin/tapmyagent pair --read-only`。每个码五分钟内可用一次。详见[配对和权限](../gateway/README.md#配对和权限)。
2. 在应用中点「连接网关」，输入 WSS 根地址和配对码。默认使用 webpki-roots 公共根证书。自签名部署需从可信 Mac 复制 `~/Library/Application Support/TapMyAgent/server/mac-public.pem` 全文，作为此次连接的唯一信任根。不要填写私钥。证书域名和有效期仍须匹配。
3. Android 默认不保存。仅在可信设备上勾选加密保存选项。Android Keystore 管理密钥，AES-GCM 加密后的地址、公开证书、设备身份和令牌保存在应用私有的免备份目录。发送前会将待核对的文字、会话和请求标识一并加密保存，收到回执后补记轮次标识。确认结束、主动移除或断开配对时清除对应记录。配对码、历史回复和未发送草稿不写入该文件。其他平台或未勾选时，应用进程结束后需重新配对。
4. 打开左上角的会话列表切换引擎。每页请求 50 个会话，按 ID 去重，搜索过滤已加载的标题与项目。点「加载更多会话」翻页。正文展示最近 20 轮的用户与助手文字，可点「加载更早的对话」继续向前读。每次查询单独连接，点刷新同步最新内容。AGY 的 `history` 状态支持历史读取。
5. 「管理」显示设备 ID。断开会移除本地凭据，服务端授权需要在 Mac 通过 `~/.local/bin/tapmyagent revoke 设备ID` 撤销。撤销后刷新应清空历史并提示授权失效。服务端没有向该客户端实时推送撤销事件。

如果操作授权下缺少 Codex，先确认 Mac 上 Codex 已运行并执行 `~/.local/bin/tapmyagent engines`。旧版网关若在 Codex 之前自启，可能需要在连接空闲时重启网关。本分支的网关在查询时重新检查共享套接字，仍遵守显式启用列表。

### 切换网关

在「管理」中点「添加网关」，填写另一台 Mac 的地址、配对码和所需的公开证书。每次添加都需单独选择是否在 Android 加密保存。相同的 WSS 地址不能重复添加。若添加失败，原配对仍可用。

- 当前网关显示在顶部。点击列表中的其他地址即可切换，主界面只展示当前网关的会话和待处理任务。多台网关不会同时收取审批或回复。
- 正在跟踪任务时，请先在任务列表逐项暂停跟踪。桌面任务会继续。切换时未发草稿和模型选择保留在内存里。切回后打开原会话即可继续编辑，退出进程会丢弃未发草稿。
- 每台网关各有一条待核对记录。切回后只向原网关核对，消息不会重新投递。Android 重启时打开最近使用且已加密保存的网关。旧版保存的单个配对仍能读取。
- 「移除当前网关」会清除该配对的本地凭据、草稿和待核对记录，自动切到下一台。若下一台离线，客户端保留该配对，只重试加载会话。最后一台断开后返回离线示例。服务端仍需单独撤销设备授权。

### 配对时连接中断

- 建立连接时，若遇到网络中断、握手超时或网关繁忙，应用分别等待 1 秒、3 秒再试。界面会显示失败阶段和重试次数。证书不受信任、配对码无效或协议不匹配时直接停止。
- 网关在收到 `device/pair` 时才兑换配对码。应用只发送一次兑换请求。如果显示「未确认配对结果」，先在 Mac 执行 `~/.local/bin/tapmyagent devices` 核对新增设备，再决定是否重新申请配对码。
- 如果右上角已经显示「管理」，可直接刷新会话。无需断开连接或重新输入配对码。

## 跨会话任务列表

配对后点顶部刷新按钮左侧的清单图标。角标显示会话总数，有待处理项时变为橙色。列表覆盖当前网关已授权的在线 Codex 和 AGY，包含尚未在侧栏加载的会话。只读设备只能查看 AGY。

| 分类 | 如何处理 |
| --- | --- |
| 审批、输入 | 点选会话后，客户端会接入 Codex 原轮次。收到实际请求后才能操作。若同一轮有多项请求，可在弹窗顶部切换。若 Mac 已处理或没有重放请求，请回到 Mac 核对。 |
| 运行中 | 点选后查看原会话并接入支持交互的轮次。可向 Codex 补充输入，或按下文说明控制 AGY。 |
| 待核对 | 用原消息标识核对上次发送结果，不会再次提交消息。 |

切到其他会话时，原连接仍会接收请求和回复。「暂停跟踪」只断开该会话的本机订阅，不会停止桌面任务。要断开网关，请先暂停各项跟踪。应用退出后，需重新接入桌面任务。Android 已加密保存的待核对消息仍能恢复。

打开列表会刷新状态。前台列表打开时每 10 秒刷新，关闭后每分钟刷新，回到前台或网络恢复时也会刷新。列表只扫描未归档会话，每个引擎最多 32 页，每页请求 100 条。扫描不完整或刷新失败会显示提示。后台不保证持续更新。

## 原会话续聊

使用操作码配对。输入文字后点发送，或按 Ctrl / Command + Enter。任务沿用 Mac 上的会话权限，可能修改项目。AGY 工具审批仍需在 Mac 处理。每个配对一次保留一条待确认的发送记录，期间可以接入其他运行中的会话。草稿按引擎和会话保留在内存中。

| 引擎 | 如何开启 | 如何确认 |
| --- | --- | --- |
| Codex | 在线且提供 `runtime.full`，会话空闲并接受直接输入。单条最多 64 KiB。 | 按轮次 ID 合并流式增量。未收到回执时按客户端消息 ID 查找原轮次。 |
| AGY | 在 Mac 打开 Antigravity，选择有本地目录的普通项目顶层会话。运行 `~/.local/bin/tapmyagent engines`，操作设备应有 `message.submit`、`message.receipt` 和 `thread.watch`。单条最多 8192 字节。 | 通过变化通知获取增长中的公开回复快照。核对原消息回执和公开回复。停止时另核对桌面结束状态。 |

如果 AGY 没有发送能力，先检查桌面续聊扩展。需要启用时，在 Mac 运行 `~/.local/bin/tapmyagent agy-enable`，重新加载 Antigravity 后刷新手机。启用会让已授权的操作设备具备续聊能力。只读设备仍只能查看历史。文本续聊无需额外开启 Hook。

- AGY 发送前检查阅读时的版本。如果桌面会话已变化，先刷新、核对上下文和草稿，再决定是否发送。桌面忙碌或明确拒绝时会保留草稿。
- 连接中断后依次等待 1、3、8 秒重试核对，最多检查最近 20 轮。AGY 只查询原设备的消息回执并更新历史，即使暂时不能发新消息也可核对。Android 选择加密保存后，重启可继续核对。
- 「暂停跟踪」只停止本机等待。结果未知时可点「核对结果」。如果一直无法匹配，请在 Mac 检查原会话后再「移除」本地记录。移除不会取消桌面任务或清除网关回执，重新发送可能产生重复任务。

## 文件引用与会话变更

用操作码配对，进入可续聊的项目会话。点底栏的 **@** 或直接输入 `@文件名`。选中候选项后，项目相对路径会替换光标前的搜索词，含空格的路径会加引号。可以继续编辑或再次引用。发送前请核对正文，手机只插入路径文本，不上传文件。引擎能否读取文件取决于 Mac 会话权限。

点底栏的**文件差异图标**，按路径筛选，再点文件名展开。绿色表示新增，红色表示移除。这里展示会话记录，不能据此判断当前 Git 工作区的全部修改。面板只用于查看。待审批的提案仍在「查看审批」中处理。

| 引擎 | 读取范围 |
| --- | --- |
| Codex | 从最近 5 轮开始，点「查看更早轮次」继续查询。只展示已完成的文件编辑，排除拒绝或失败的提案。通过终端命令产生的修改可能没有对应的文件编辑记录。 |
| AGY | 按文件保留最近一次成功编辑或写入。新版网关在文件仍可访问且记录完整时展示 `edit_file` 替换片段。旧网关、整文件写入或缺少可靠片段时显示「仅摘要」。 |

没有入口时，检查配对角色和引擎能力。文件搜索需要 Codex 的 `input.files` 或 AGY 的 `input.paths`。查看变更需要 Codex 的 `runtime.full` 或 AGY 的 `desktop.inspect`。

## 模型选择

使用操作码配对，打开能续聊的空闲会话。点输入框下方的「模型」，按名称或 ID 搜索，选择后点「应用」。关闭弹窗会放弃这次修改。回到输入框检查模型和正文，点发送。

| 引擎 | 选择方式 | 不指定时 |
| --- | --- | --- |
| Codex | 需要 `model.select`。选模型后，可从它支持的推理强度中选择。「目录默认」表示引擎的推荐默认项，当前会话可能在用其他模型。 | 沿用会话。Codex 可能记住上一轮选用的模型和强度。 |
| AGY | 需要 `desktop.models`。本分支网关通过 Mac 的 `agy models` 读取目录。旧网关返回空目录时，可选 `flash_lite`、`flash` 或 `pro`，也可填写桌面支持的完整模型 ID。 | 使用桌面默认。「桌面上次回报」仅供核对，可能省略强度后缀。 |

选择随当前引擎和会话的草稿保留，发送成功后手机清除选择。点「沿用会话」或「桌面默认」再应用，也能主动清除。手机不会修改全局设置或切换正在运行的任务。

发送前会重新检查能力。Codex 还会核对最新目录，模型下架或强度无效时保留草稿。AGY 手填 ID 的可用性由桌面决定。发送后若断线，请核对原轮次，客户端不会自动改用其他模型重发。

## Codex 审批与补充输入

用操作码配对，打开在线的 Codex 原会话。从手机发送的轮次会自动跟踪。对于 Mac 发起的任务，刷新会话后点「接入本轮」，手机会订阅已有轮次，不会重新发送指令。是否能接到此前的审批取决于 Codex 是否重放请求。

| 入口 | 操作 |
| --- | --- |
| 查看审批 | 先核对会话、命令、目录、变更或权限范围，再从服务端允许的选项中决定。「拒绝」针对这次操作，「取消本轮」会中断任务。命令和文件仅允许一次，权限请求最多允许本轮。 |
| 填写答案 | 收到结构化问题时，逐题选择选项，或在允许时填写其他答案。填完后点「提交答案」。 |
| 补充输入 | 运行中可直接发送补充文字，最多 8192 字节。若 Codex 在正文中提问，任务仍在运行时可用此入口。若已结束，请直接在原会话续聊。摘要可能省略本轮中间的补充文字。 |

缺少可核对的文件差异、要求整个会话持续授权或手机无法识别的请求，请在 Mac 上处理。关闭弹窗会保留待处理请求。「暂停跟踪」会断开本机订阅，不会代替用户做决定。Mac 已处理、轮次结束或连接中断时，旧按钮失效。恢复后只处理当前连接重新收到的请求，客户端不会自动补交审批、答案或补充文字。

## AGY 本轮控制

先按上面的步骤开启桌面续聊。需要本轮控制时，在 Mac 运行 `~/.local/bin/tapmyagent agy-hooks-enable`，重新加载 Antigravity。用 `~/.local/bin/tapmyagent engines` 确认操作设备有 `desktop.control`。启用后，已授权的操作设备可以干预运行中的任务。可用 `agy-hooks-disable` 关闭。

在手机上发送消息后会自动跟踪。若任务从 Mac 发起，刷新原会话，点「接入本轮」。只有普通项目的顶层会话、当前用户步骤和有效的 Hook 都能核对时，才会出现控制按钮。

| 操作 | 效果 |
| --- | --- |
| 追加指令 | 向本轮补充最多 8192 个 UTF-8 字节的文字。AGY 在下一次模型调用前接收。如果本轮先结束，指令会过期，不会排入下一轮。 |
| 停止本轮 | 核对会话后点「确认停止」。AGY 在模型调用前后处理请求，当前回复仍可能完整输出。已执行的操作不会撤销。 |
| 暂停跟踪 | 只断开手机跟踪。已经转交的操作仍可能生效。 |

网关最多等待 45 秒。「已转交」表示指令已交给 Hook，请核对后续回复或「AGY 本轮已停止」提示。连接中断后，手机会重新查询会话，旧弹窗失效。控制指令不会保存到发送记录，也不会自动重试。结果未知时先在 Mac 核对。

## 阅读和断线恢复

- 进入真实会话时定位到最新消息。底部左右箭头跳到已加载内容的开头或结尾。加载更早的对话后，原先可见的消息留在原处。代码块可以横向滚动或一键复制。Android 返回键可逐层收起输入法、对话框和会话抽屉。
- 刷新时若停在底部，跟随最新回复。若正在读旧内容，保留阅读位置，右下角箭头变绿提示有更新。应用回前台或收到系统网络恢复事件时会重试未完成的读取，否则刷新当前会话。
- 连接中断、超时或网关繁忙时保留当前正文，前台依次等待 1、3、8 秒重试失败的查询，之后可点「立即重试」。切换操作会取消待执行的重试。证书不受信任和授权失效时停止重试。撤销授权后，下一次查询确认失效即清空会话。
- 恢复时先读最新一页，必要时再向前取最多四页。与已加载历史重叠时按轮次 ID 合并，更新未完成的回复。若间隔过长没有重叠，只显示新取到的连续历史，可继续向前翻页。已加载的历史和滚动位置仅在进程内保留。

## 验证

```sh
bun run build
bun test tests
cargo test --locked --manifest-path src-tauri/Cargo.toml --lib
cargo build --locked --manifest-path ../gateway/Cargo.toml
bun smoke.ts
```

[时间线测试](tests/timeline.test.ts)覆盖千条消息、重复页、断线补页、补页失败和异常游标。[发送测试](tests/turn.test.ts)覆盖重复点击、丢失回执、跨引擎草稿隔离、AGY 快照替换、本轮控制、旧操作失效和授权撤销。最后两步用于 macOS 联调，需要 Bun 和 OpenSSL。测试在回环地址启动两个独立的 Rust 网关，各自生成临时 TLS 证书、授权库和合成 AGY 数据。覆盖慢握手、初始化断线、配对回执丢失、一次性配对码、错误证书拒绝，以及切换和移除后同 ID 会话的权限与正文隔离。不会使用真实配对码或向模型发消息。

### 可选的真实网关测试

仅在本机使用默认安装路径、两边都有可读历史且无人正在配对时运行。该测试会在已安装的网关上生成一次操作码、注册临时设备、检查两个引擎的列表和正文，在有游标时验证续页，最后撤销设备并检查拒绝访问。它使用 macOS 上的 Rust 客户端，不能代替 Android 界面验证。

```sh
cargo test --locked --manifest-path src-tauri/Cargo.toml --lib live_gateway -- --ignored --nocapture
```

测试只输出数量，不输出配对码、令牌、会话 ID 或正文。若强制终止测试，请用 `~/.local/bin/tapmyagent devices` 核对并撤销遗留的临时设备。
