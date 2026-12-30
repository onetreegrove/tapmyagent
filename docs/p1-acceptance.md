# P1 修复与验收记录

2026-12-30，本地基线 `9bac587`（v0.2.0-rc.5）加工作区修复。原始问题见[技术债清单](technical-debt.md)。本轮未发布版本，未替换正在运行的网关。历史分发包用于验证安装与升级，不能证明其中包含本轮修复。

## 结论

| 项目 | 本轮验证 | 结论 |
|---|---|---|
| 01 设备级核销 | Rust 与 Python 管理命令均要求设备 ID 和消息 ID。两台设备共用消息 ID 时只修改选中记录，错误设备、已终结记录或缺失参数不能核销。仍须先停服。 | 本地通过 |
| 02 幂等校验 | 设备、消息、会话、版本、正文和模型选择共同约束提交。显式模型、缺省模型不能互换。模型元数据与回执同事务写入，桌面核对仍使用原正文摘要。旧库无模型证据时拒绝重复提交，原 ID 可继续查回执。 | 本地通过 |
| 03 回执异常 | 两端分别模拟桌面索引不可读与确认写入失败。索引恢复后查原回执，最终确认且只投递一次。Rust 另用两个 SQLite 连接复现写锁，重启保留 unknown 和会话占用。诊断见[管理说明](server-guide.md)。 | 本地通过 |
| 04 候选包与稳定性 | 已核对 RC5 分发摘要、签名版 APK 升级、双架构 Mac 程序及两台模拟器。 | 部分通过，缺异厂真机、真实 launchd 和七天观察 |
| 05 联调 | 双后端合成联调通过，工作流的 bundle 依赖 synthetic-integration。真实 AGY 单次投递及新版两端回执恢复通过。 | 本地通过，待云端执行 |

## 测试结果

| 范围 | 结果 |
|---|---|
| Android debug JVM | 116 份报告共 613 项，失败、错误和跳过均为 0 |
| Rust 默认及 distribution | 各 35 项通过。两项依赖真实环境的只读测试另行运行，桌面映射与指定回执恢复均通过。fmt 和全特性 Clippy 通过 |
| 参考端和兼容性 | Bun 54 项、Python 12 项、Rust/Bun 互操作 2 项通过 |
| 发布和回滚 | cloud-release 5 项通过，更新元数据验签及篡改拒绝通过。模拟升级、待确认保护和回滚通过 |
| JVM 与临时网关 | Rust、Bun 各通过一次完整流程。一次性配对、只读拒写、分页检索、两个项目写入、丢回执后断开重连、模型冲突、Hook 补充与停止、重放拒绝、撤权下线及拒绝重连均通过 |
| 审批 | 独立回环 TLS 模拟端向 Android JVM 客户端发起命令审批，收到且仅收到一次原请求 ID 对应的拒绝。没有执行命令，未覆盖真实 Codex 进程或手机 UI 点击 |

### 真实 AGY 桌面写入

使用用户指定项目中唯一符合条件的空闲顶层会话。发送前核对项目 ID、会话 ID、空闲版本和待定回执。通过已安装的 RC3 网关与 AGY 2.43.1 桌面扩展临时配对，发送一条仅要求原样回复随机标记的消息。首次返回 sending，随即断开客户端。重连后只查询原消息 ID，返回 confirmed。已撤销临时设备并确认设备表无此记录。桌面保留新增的一问一答。

只读检查桌面索引，步骤数 279 → 282。三个新步骤类型依次为用户输入 14、系统消息 101 和模型回复 15，状态均为 3，无工具调用。用户标记只出现一次，全部匹配记录均在原会话，模型回复与标记逐字相同，原项目未变并恢复空闲。

将该条真实回执分别复制至 Rust 和 Bun 的内存库，模拟发送中重启。两端均从 sending 恢复为 unknown，再根据真实桌面步骤确认 confirmed。Bun 发送计数为零，Rust 复核只使用桌面读取函数。真实投递使用已安装网关，新版网关的写入链路由隔离联调覆盖。没有向该会话重复发送。

可用已确认测试回执的设备 ID 和消息 ID 设置 TMA_PROBE_DEVICE 和 TMA_PROBE_CLIENT，再运行以下只读复核。输入是标识符，不要提供令牌。测试不会调用提交接口。

```sh
cargo test --locked --manifest-path server-rs/Cargo.toml verify_recorded_delivery -- --ignored
```

### Android

- 本次构建的 deviceQa APK 在两台同型号 MuMu 上分别验证临时证书指纹、500 条合成会话中的分页、1,000 回合历史、中文草稿与配对恢复。中继双向每块延迟 50 ms，断流 4.3 秒。从断流开始至恢复分别为 8.531 秒和 8.377 秒，均重试 3 次。首台另验证后台重试 5 次耗尽后回到前台恢复。测试脚本退出成功。
- 另在一台空白模拟器验证原签名 APK 从 RC4（200004）覆盖至 RC5（200005）。首次启动遇到升级提示，脚本点「稍后」后检查首页。升级保留 UID 和首次安装时间，强停后进程变化，卸载重装及清理通过。没有把 QA 草稿恢复结果归入正式 APK 升级。
- 两包签名证书 SHA-256 均为 `ce5120de14fa62049cf21fe5a070d974d9069c213d80c41df75785b83d0e2448`。操作方法见[设备验收](../tests/device/README.md)。

### Mac

- RC5 的 SHA256SUMS 所列 7 项均匹配。已核对两包内 Mach-O 架构。PKG 均未做安装包签名，arm64 可执行文件为 ad hoc 签名并通过完整性检查，x86_64 可执行文件无签名。符合当前[分发说明](release.md)中未做 Developer ID 签名和公证的限制。
- 两包解包后分别执行 tests/distribution.py，临时 HOME 中的 setup、自签 TLS、强杀重启、SQLite 完整性、合法设备恢复和未授权拒绝通过。主机为 Apple Silicon，x86_64 通过转译运行。未执行管理员级安装或修改用户登录项。
- 修复后另以 scripts/build-mac-release.sh --offline 构建 arm64 分发程序并通过相同隔离测试。未执行标签版本改写，程序显示仓库默认 0.2.0-rc.1，按摘要区分。

### 产物 SHA-256

| 产物 | 摘要 |
|---|---|
| RC4 APK | `fdc7db23295009b02f64370a596442cbf5ffaab201b52d62a06f731c1cacc0d4` |
| RC5 APK | `b18b2587854e805f515231a1341196d63666a9688c0b30615b5f26cce5940b6e` |
| RC5 arm64 PKG | `3f081d763f0a7e15f171584554e9be61167be78c987528fa9cf9548fd01f86b8` |
| RC5 x86_64 PKG | `667e4bbe85523a5db68c6dd59b8891ae76dcbeadf4e639a127bca8baf61f2430` |
| 本轮 deviceQa APK | `35eb6a57e9ec48da154a2a326c27e706037e0149bb54ef8594f56582512e2423` |
| 模拟器测试用 Rust release | `c275bad3d364e0a2d40bf121499cc74cb07f52be0c4ef1ded731723520fd024a` |
| 本轮 arm64 distribution | `11d4e1fcc786f73f6e924dd00ef3c72e2af1c7d1b5df8f88cdd23271c3c09880` |

## 复现与尚缺证据

本地 macOS 需要 JDK 21、Android SDK、Rust、Bun 和已安装的项目依赖。联调脚本在临时目录生成回环证书，合成数据不依赖已登录的模型账号。首次运行先预热 JVM 构建依赖。

```sh
bash scripts/android.sh :app:exportIntegrationClasspath :app:testDebugUnitTest
bash scripts/test.sh server
TAPMYAGENT_TEST_BACKEND=reference bash scripts/test.sh server
bash tests/integration/synthetic.sh
cargo test --locked --manifest-path server-rs/Cargo.toml --features distribution
python3 tests/cloud-release.py
python3 tests/update-manifest.py
bash tests/upgrade-local.sh
```

1. 在含修复的最终候选包上记录摘要及云端任务结果。两种 Mac 架构分别核对真实安装、登录启动、异常退出后自动拉起和授权恢复。两台不同厂商 Android 真机分别记录系统版本、覆盖升级、锁屏、后台、切网和撤权结果。
2. 在最终候选替换旧网关后，按新的授权范围验证手机到真实桌面的全链路。实际 Codex 审批另需核对桌面最终状态，避免记录正文和凭证。
3. 依据[长稳说明](../tests/benchmark/README.md)采集同一候选程序 168 小时的健康数据，另核对真实任务无重复执行、错会话写入或撤权后成功操作。当前已安装 CLI 为 RC3，仅单次采样验证工具，不计入候选观察期。七天校验器测试使用合成时间序列。
