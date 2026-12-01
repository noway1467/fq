# 飞Q项目文档

核对日期：2026-12-01；初次入库基线为 `13ab6dc`（Windows `0.9.4.0`，Android `0.9.4` / `versionCode 106`）。现行版本以同一提交的 [AssemblyInfo.cs](../src/AssemblyInfo.cs) 和 [app/build.gradle](../android/app/build.gradle) 为准；同版本可能存在后续修订，不能只凭版本号认定安装包包含全部工作区改动。

## 阅读入口

| 要解决的问题 | 文档 | 内容边界 |
| --- | --- | --- |
| 安装、使用、了解主要功能 | [项目 README](../README.md) | 简介、功能、安装使用和开发入口 |
| 当前功能如何工作、有哪些限制 | [设计与边界](设计与边界.md) | 双端产品行为、权限、状态、限额和未支持能力 |
| 默认值、资料保存、覆盖升级 | [配置与数据](配置与数据.md) | 设置键、数据位置、恢复条件和升级保护 |
| 代码分工、构建、选择测试、交付 | [开发与验证](开发与验证.md) | 工程入口、真实脚本参数、验证范围和打包检查 |
| 线上报文和双端兼容 | [协议](协议.md) | 发现、TLS、消息、附件、可靠确认及远控帧 |
| 如何让说明持续与代码一致 | [文档维护规范](文档维护规范.md) | 文档职责、变更同步、证据、归档和检查流程 |
| 某版本改过什么 | [变更记录](变更记录.md) | 最近版本历史；更早内容查 Git 历史和 Releases |
| 小文件性能如何复测 | [小文件基准说明](../tests/small-file-bench.md) | 可执行基准入口、指标含义与回归选择 |

当前文档以源码与可执行契约为依据；验收结论必须另有本次日志。工作区有未提交改动时，阅读 `git diff` 确认实现范围，不能把本地实现、历史测试和已发布安装包混为一谈。

## 源码定位

| 领域 | Windows | Android / 共用资源 |
| --- | --- | --- |
| 启动、设置、窗口和托盘 | [Program.cs](../src/Program.cs)、[MainForm.cs](../src/MainForm.cs)、[Models.cs](../src/Models.cs)、[Dialogs.cs](../src/Dialogs.cs) | [MainActivity.java](../android/app/src/main/java/org/feiqlight/android/MainActivity.java)、[ChatService.java](../android/app/src/main/java/org/feiqlight/android/ChatService.java) |
| 网络、消息、文件及确认队列 | [LanService.cs](../src/LanService.cs) 与同名部分类型、[Protocol.cs](../src/Protocol.cs) | [LanNode.java](../android/app/src/main/java/org/feiqlight/android/core/LanNode.java)、[Protocol.java](../android/app/src/main/java/org/feiqlight/android/core/Protocol.java)、[StoredOffers.java](../android/app/src/main/java/org/feiqlight/android/core/StoredOffers.java) |
| 历史、草稿与文件保存 | [Models.cs](../src/Models.cs)、[ChatForm.cs](../src/ChatForm.cs) | [ChatStore.java](../android/app/src/main/java/org/feiqlight/android/ChatStore.java)、[DraftStore.java](../android/app/src/main/java/org/feiqlight/android/DraftStore.java)、[ReceivedStorage.java](../android/app/src/main/java/org/feiqlight/android/ReceivedStorage.java) |
| 临时浏览器传输 | [GuestTransfer.cs](../src/GuestTransfer.cs)、[GuestWindow.cs](../src/GuestWindow.cs) | [GuestTransfer.java](../android/app/src/main/java/org/feiqlight/android/GuestTransfer.java)、[guest.js](../assets/tools/guest.js) |
| 共享与远控 | [ToolsService.cs](../src/ToolsService.cs)、[ToolsGateway.cs](../src/ToolsGateway.cs)、[RemoteDesktop.cs](../src/RemoteDesktop.cs) | [SharedFiles.java](../android/app/src/main/java/org/feiqlight/android/SharedFiles.java)、[PhoneRemoteService.java](../android/app/src/main/java/org/feiqlight/android/PhoneRemoteService.java)、[app.js](../assets/tools/app.js) |

## 版本管理与本地资料

上表中的现行文档随源码提交，`.gitignore` 按文件逐一放行。历史审查、原始方案、本机归档、个人代理经验、验证日志和备份保留在本地，不属于公开文档。新增公开文档须先检查内容和链接，再放行具体文件，不使用 `git add -f` 或开放整个目录来绕过范围约束。

验证日志和本机交付记录放在 `build/`；密钥、签名、聊天资料和真实用户目录不属于文档。素材许可保留在 [Twemoji-LICENSE-GRAPHICS.txt](Twemoji-LICENSE-GRAPHICS.txt)，该文件也是 Windows 构建输入，不可作为旧资料清理。
