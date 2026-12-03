# 飞Q项目文档

核对日期：2026-12-03。文档入库基线为 `13ab6dc`；当前版本见 [Windows](../src/AssemblyInfo.cs) / [Android](../android/app/build.gradle)，同版修订见变更记录。

## 阅读入口

| 内容 | 文档 |
| --- | --- |
| 功能与使用 | [项目 README](../README.md) |
| 行为、权限与限制 | [设计与边界](设计与边界.md) |
| 设置、数据与升级 | [配置与数据](配置与数据.md) |
| 构建、测试与交付 | [开发与验证](开发与验证.md) |
| 通信格式与兼容 | [协议](协议.md) |
| 版本变化 | [变更记录](变更记录.md) |
| 文档维护 | [文档维护规范](文档维护规范.md) |
| 小文件性能 | [基准说明](../tests/small-file-bench.md) |

功能以源码为准；安装包与验收结果查对应交付记录。

## 源码定位

| 领域 | Windows | Android / 共用资源 |
| --- | --- | --- |
| 启动、设置、窗口和托盘 | [Program.cs](../src/Program.cs)、[MainForm.cs](../src/MainForm.cs)、[Models.cs](../src/Models.cs)、[Dialogs.cs](../src/Dialogs.cs) | [MainActivity.java](../android/app/src/main/java/org/feiqlight/android/MainActivity.java)、[ChatService.java](../android/app/src/main/java/org/feiqlight/android/ChatService.java) |
| 网络、消息、文件及确认队列 | [LanService.cs](../src/LanService.cs) 与同名部分类型、[Protocol.cs](../src/Protocol.cs) | [LanNode.java](../android/app/src/main/java/org/feiqlight/android/core/LanNode.java)、[Protocol.java](../android/app/src/main/java/org/feiqlight/android/core/Protocol.java)、[StoredOffers.java](../android/app/src/main/java/org/feiqlight/android/core/StoredOffers.java) |
| 历史、草稿与文件保存 | [Models.cs](../src/Models.cs)、[ChatForm.cs](../src/ChatForm.cs) | [ChatStore.java](../android/app/src/main/java/org/feiqlight/android/ChatStore.java)、[DraftStore.java](../android/app/src/main/java/org/feiqlight/android/DraftStore.java)、[ReceivedStorage.java](../android/app/src/main/java/org/feiqlight/android/ReceivedStorage.java) |
| 剪贴板同步 | [ClipboardSync.cs](../src/ClipboardSync.cs) | [ClipboardSync.java](../android/app/src/main/java/org/feiqlight/android/ClipboardSync.java)、[ShizukuClipboard.java](../android/app/src/main/java/org/feiqlight/android/ShizukuClipboard.java) |
| 临时浏览器传输 | [GuestTransfer.cs](../src/GuestTransfer.cs)、[GuestWindow.cs](../src/GuestWindow.cs) | [GuestTransfer.java](../android/app/src/main/java/org/feiqlight/android/GuestTransfer.java)、[guest.js](../assets/tools/guest.js) |
| 共享与远控 | [ToolsService.cs](../src/ToolsService.cs)、[ToolsGateway.cs](../src/ToolsGateway.cs)、[RemoteDesktop.cs](../src/RemoteDesktop.cs) | [SharedFiles.java](../android/app/src/main/java/org/feiqlight/android/SharedFiles.java)、[PhoneRemoteService.java](../android/app/src/main/java/org/feiqlight/android/PhoneRemoteService.java)、[app.js](../assets/tools/app.js) |

## 版本管理与本地资料

现行文档随源码提交；验证记录放 `build/`，历史资料放 `docs/archive/`。密钥、签名、聊天资料和本机记录不提交。新增公开文档按 `.gitignore` 白名单放行；构建所需的 [素材许可](Twemoji-LICENSE-GRAPHICS.txt) 须保留。
