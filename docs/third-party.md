# 第三方组件与许可记录

Android 客户端基于 [hebo6/codex-android](https://github.com/hebo6/codex-android) 修改，保留[上游 Apache 2.0 许可证](../android/LICENSE)。本项目修改了应用标识、网关配对、引擎适配、任务界面、缓存和分发配置。此许可证文件只说明 Android 上游来源。仓库没有为其余自有代码指定统一开源许可证。

## 如何核查 RC 附件

[分发指南](release.md) 中的命令会为 Android 和 Mac 分别生成 notices.zip 及对应的 SHA-256。每个压缩包包含 dependencies.json，按组件和版本列出上游声明和文本摘要。用摘要在 texts 目录查找对应的原文。相同文本只保存一次。请与当次构建制品一起归档，重新构建会覆盖同平台的清单。

- Android 根据 Gradle 的 releaseRuntimeClasspath 解析结果清点，沿 Maven POM 父级读取声明，收集本地 JAR、AAR 和其中 classes.jar 的许可及 NOTICE。Java-WebSocket 1.6.0 的 JAR 缺少许可文本，另附[上游 v1.6.0 原文](https://github.com/TooTallNate/Java-WebSocket/blob/v1.6.0/LICENSE)的[本地副本](licenses/Java-WebSocket-1.6.0.txt)。
- Mac 根据 Cargo.lock 和 distribution 特性解析本机目标平台依赖，收集 crate 目录中的许可及 NOTICE，保留多许可表达式。范围包含构建依赖，可能多于实际链接的组件。
- 清单不涵盖单独运行的 Codex、AGY、用户账号服务或旧版参考服务。构建前后仍需核对打包的原生库、内嵌代码、图片字体、上游署名及变更说明。清单是核查材料，不能代替逐项授权审查。
