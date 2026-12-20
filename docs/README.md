# 飞Q项目文档

本次整理：2026-12-09，清理过期审查、计划与交接快照，保留现行说明、验证入口和原始证据。当前版本以 [Windows](../src/AssemblyInfo.cs) / [Android](../android/app/build.gradle) 为准，版本变化见 [变更记录](变更记录.md)；安装包与设备验收状态按实际交付记录核对。

## 阅读入口

附件历史索引与中断恢复分别见 [Windows 附件索引](../src/LocalStore.AttachmentIndex.cs) 和 [删除恢复](../src/LocalStore.ReceivedRecovery.cs)。Android 的 [SQLite 附件索引](../android/app/src/main/java/org/feiqlight/android/FileTaskIndex.java) 为分页和重试提供候选，来源摘要校验见 [SourceDigest](../android/app/src/main/java/org/feiqlight/android/core/SourceDigest.java)。

普通文本恢复的记录模型见 [ChatRecord.cs](../src/ChatRecord.cs)，Android 的持久提交入口见 [TextOutbox.java](../android/app/src/main/java/org/feiqlight/android/TextOutbox.java)。Windows 会话剪贴板的模态确认和身份核验见 [ChatForm.ClipboardSync.cs](../src/ChatForm.ClipboardSync.cs)。

Windows 的离线通知与发送接口约束共用 [LanService.Transport.cs](../src/LanService.Transport.cs)，退出收尾见 [LanService.cs](../src/LanService.cs)。定向回归使用 [connection-status.ps1](../tests/connection-status.ps1)，名称筛选规则见 [开发与验证](开发与验证.md)。

| 内容 | 文档 |
| --- | --- |
| 功能与使用 | [项目 README](../README.md) |
| 行为、权限与限制 | [设计与边界](设计与边界.md) |
| 设置、数据与升级 | [配置与数据](配置与数据.md) |
| 构建、测试与交付 | [开发与验证](开发与验证.md) |
| 缺陷审查、验收判据和进度记录 | [审查与验收标准](审查与验收标准.md) |
| 历史迁移、弱网恢复和任务分页 | [后续优化计划与验收](后续优化计划与验收.md) |
| 1.0.0 后的收发与体验优化 | [实施方案](双端收发与体验实施方案.md) · [验收场景](双端收发与体验验收.md) |
| 1.0.0 同版修订的用户操作检查 | [用户操作审查](用户操作审查.md) · [修复与发布验收](修复与发布验收.md) |
| 1.0.1 临时分享暂停、恢复与撤销 | [修复计划](临时分享修复计划.md) · [验收方案](临时分享验收方案.md) |
| 按改动选择回归、控制测试成本 | [验证策略与命令](开发与验证.md#控制回归成本)、[验证入口](../tools/verify.ps1)、[用例映射](../tools/verification-plan.ps1) |
| 通信格式与兼容 | [协议](协议.md) |
| 版本变化 | [变更记录](变更记录.md) |
| 文档维护 | [文档维护规范](文档维护规范.md) |
| 小文件性能 | [基准说明](../tests/small-file-bench.md) |

功能以源码为准；安装包与验收结果查对应交付记录。已结项方案中的有效行为与命令并入现行文档，版本历史查 Git；未定位现象与原始证据留在 `build/` 对应记录中。

## 源码定位

更新检查流程由 `UpdatePrompt` / `UpdateUi` 承载；Windows 弹窗布局位于 [UpdateDialog.cs](../src/UpdateDialog.cs)，日志测量、绘制和滚动共用 [UpdateDialog.Notes.cs](../src/UpdateDialog.Notes.cs) 的像素布局。逐功能检查、修复方案与验收状态见 [全功能检查与修复](全功能检查与修复.md)。

Android 接收目录控件与提交后的界面更新位于 [ReceivedDirectoryUi.java](../android/app/src/main/java/org/feiqlight/android/ReceivedDirectoryUi.java)；`ReceivedStorage.tree/setTree` 串行读写该配置，`MainActivity` 保留目录请求代次和标签引用，系统选择器结果仍由 `ActivityResultsUi` 分发。

Windows 历史、归档和引用的共同读取规则由 `LocalStore.HydrateRecord` 维护，覆盖五个入口的用例在 [SendPreparationRecoveryTests.History.cs](../tests/SendPreparationRecoveryTests.History.cs)。Android 聊天、传输任务和重试从 `ChatStore` 读取逐项终态，临时重发进度由 `TransferCoordinator` 管理。

Windows 的取消标记由 [IncomingCancellationStore.cs](../src/IncomingCancellationStore.cs) 保存，双端共用的入站批次状态纯函数位于 [ChatRecord.cs](../src/ChatRecord.cs)（`IncomingBatchState`）与 [IncomingBatchState.java](../android/app/src/main/java/org/feiqlight/android/core/IncomingBatchState.java)，跨端共用向量为 [incoming-batch-vectors.json](../tests/incoming-batch-vectors.json)。Android 的附件终态与消息汇总由 [IncomingOfferCompletion.java](../android/app/src/main/java/org/feiqlight/android/IncomingOfferCompletion.java) 事务提交，[ReceiveScheduler.java](../android/app/src/main/java/org/feiqlight/android/ReceiveScheduler.java) 接管提交后的在途任务。双端「先提交再发布」公共助手在 [CommitPublish.cs](../src/CommitPublish.cs) 与 [CommitPublish.java](../android/app/src/main/java/org/feiqlight/android/CommitPublish.java)。Android 待确认通知的数据和退避投递逻辑位于 [LanReleaseQueue.java](../android/app/src/main/java/org/feiqlight/android/core/LanReleaseQueue.java)。

接收消息的提交与显示见 Windows [MainForm.Messages.cs](../src/MainForm.Messages.cs) 和 Android [LanIncoming.java](../android/app/src/main/java/org/feiqlight/android/core/LanIncoming.java)。Android 的系统文档选择入口共用 [DocumentPicker.java](../android/app/src/main/java/org/feiqlight/android/DocumentPicker.java)。

Windows 接收操作的回归按职责分在 [接收与历史](../tests/TransferFeatureTests.Receive.cs)、[传输窗口操作](../tests/TransferFeatureTests.TransferActions.cs) 和 [本机文件](../tests/TransferFeatureTests.LocalFiles.cs)。三组均由 `tests/transfer-features.ps1` 编译。

| 领域 | Windows | Android / 共用资源 |
| --- | --- | --- |
| 启动、设置、窗口和托盘 | [Program.cs](../src/Program.cs)、[MainForm.cs](../src/MainForm.cs)、[Models.cs](../src/Models.cs)、[Dialogs.cs](../src/Dialogs.cs) | [MainActivity.java](../android/app/src/main/java/org/feiqlight/android/MainActivity.java)、[ChatService.java](../android/app/src/main/java/org/feiqlight/android/ChatService.java) |
| 网络、消息、文件及确认队列 | [LanService.cs](../src/LanService.cs) 与同名部分类型、[Protocol.cs](../src/Protocol.cs) | [LanNode.java](../android/app/src/main/java/org/feiqlight/android/core/LanNode.java)、[Protocol.java](../android/app/src/main/java/org/feiqlight/android/core/Protocol.java)、[StoredOffers.java](../android/app/src/main/java/org/feiqlight/android/core/StoredOffers.java) |
| 历史、草稿与文件保存 | [LocalStore.cs](../src/LocalStore.cs)、[LocalStore.History.cs](../src/LocalStore.History.cs)、[Models.cs](../src/Models.cs)、[ChatForm.cs](../src/ChatForm.cs) | [ChatStore.java](../android/app/src/main/java/org/feiqlight/android/ChatStore.java)、[DraftStore.java](../android/app/src/main/java/org/feiqlight/android/DraftStore.java)、[ReceivedStorage.java](../android/app/src/main/java/org/feiqlight/android/ReceivedStorage.java) |
| 历史备份、迁移与旧会话关联 | [HistoryBackup.cs](../src/HistoryBackup.cs)、[HistoryStorage.cs](../src/HistoryStorage.cs)、[HistoryStorageDialog.cs](../src/HistoryStorageDialog.cs) | [HistoryArchive.java](../android/app/src/main/java/org/feiqlight/android/HistoryArchive.java)、[HistoryStorageUi.java](../android/app/src/main/java/org/feiqlight/android/HistoryStorageUi.java)、[HistoryMirror.java](../android/app/src/main/java/org/feiqlight/android/HistoryMirror.java) |
| 检查更新 | [UpdateChecker.cs](../src/UpdateChecker.cs)、[UpdateChecks.cs](../src/UpdateChecks.cs)、[MainForm.Updates.cs](../src/MainForm.Updates.cs) | [UpdateChecker.java](../android/app/src/main/java/org/feiqlight/android/UpdateChecker.java)、[UpdateChecks.java](../android/app/src/main/java/org/feiqlight/android/UpdateChecks.java)、[UpdateUi.java](../android/app/src/main/java/org/feiqlight/android/UpdateUi.java) |
| 剪贴板同步 | [ClipboardSync.cs](../src/ClipboardSync.cs)、[ClipboardDelivery.cs](../src/ClipboardDelivery.cs)、[LanService.Clipboard.cs](../src/LanService.Clipboard.cs) | [ClipboardSync.java](../android/app/src/main/java/org/feiqlight/android/ClipboardSync.java)、[ClipboardInbox.java](../android/app/src/main/java/org/feiqlight/android/ClipboardInbox.java)、[ClipboardImage.java](../android/app/src/main/java/org/feiqlight/android/ClipboardImage.java)、[ClipboardImageProvider.java](../android/app/src/main/java/org/feiqlight/android/ClipboardImageProvider.java)、[ShizukuClipboard.java](../android/app/src/main/java/org/feiqlight/android/ShizukuClipboard.java) |
| 临时浏览器传输 | [GuestTransfer.cs](../src/GuestTransfer.cs)、[GuestWindow.cs](../src/GuestWindow.cs) | [GuestTransfer.java](../android/app/src/main/java/org/feiqlight/android/GuestTransfer.java)、[guest.js](../assets/tools/guest.js) |
| 分享列表与重启恢复 | [GuestWindow.Shares.cs](../src/GuestWindow.Shares.cs)、[GuestShares.cs](../src/GuestShares.cs)、[GuestLink.cs](../src/GuestLink.cs) | [GuestListUi.java](../android/app/src/main/java/org/feiqlight/android/GuestListUi.java)、[GuestSessions.java](../android/app/src/main/java/org/feiqlight/android/GuestSessions.java)、[GuestLink.java](../android/app/src/main/java/org/feiqlight/android/GuestLink.java) |
| 共享与远控 | [ToolsService.cs](../src/ToolsService.cs)、[ToolsGateway.cs](../src/ToolsGateway.cs)、[RemoteDesktop.cs](../src/RemoteDesktop.cs) | [SharedFiles.java](../android/app/src/main/java/org/feiqlight/android/SharedFiles.java)、[PhoneRemoteService.java](../android/app/src/main/java/org/feiqlight/android/PhoneRemoteService.java)、[app.js](../assets/tools/app.js) |

### 拆分模块与细分职责入口

Windows 独立聊天记录窗口由 [MainForm.Menus](../src/MainForm.Menus.cs) 管理，分页见 [HistoryDialog](../src/HistoryDialog.cs)，定位见 [ChatForm.HistoryLoad](../src/ChatForm.HistoryLoad.cs)。清理提交后的刷新见 [MainForm.LocalFiles](../src/MainForm.LocalFiles.cs)，窗口回归见 [PerformanceExperienceTests.CleanupUi](../tests/PerformanceExperienceTests.CleanupUi.cs)。

主菜单主题选择见 [ThemeModeMenu](../src/ThemeModeMenu.cs) 和 [NavigationMenusUi](../android/app/src/main/java/org/feiqlight/android/NavigationMenusUi.java)。配对及剪贴板确认见 [ConfirmDialog.Connection](../src/ConfirmDialog.Connection.cs) 和 [ConnectionPrompt](../android/app/src/main/java/org/feiqlight/android/ConnectionPrompt.java)。

| 职责 | Windows | Android / 共用资源 |
| --- | --- | --- |
| 主窗口、页面、菜单与系统结果 | [MainForm.Shell.cs](../src/MainForm.Shell.cs)、[MainForm.Menus.cs](../src/MainForm.Menus.cs) | [MainPagesUi.java](../android/app/src/main/java/org/feiqlight/android/MainPagesUi.java)、[NavigationMenusUi.java](../android/app/src/main/java/org/feiqlight/android/NavigationMenusUi.java)、[ActivityResultsUi.java](../android/app/src/main/java/org/feiqlight/android/ActivityResultsUi.java) |
| 自动重试、传输、取消与本机文件 | [MainForm.AutoRetry.cs](../src/MainForm.AutoRetry.cs)、[MainForm.Transfers.cs](../src/MainForm.Transfers.cs)、[MainForm.TransferActions.cs](../src/MainForm.TransferActions.cs)、[MainForm.LocalFiles.cs](../src/MainForm.LocalFiles.cs)、[MainForm.Rejections.cs](../src/MainForm.Rejections.cs)、[LocalStore.Rejections.cs](../src/LocalStore.Rejections.cs)、[ReceiveCoordinator.cs](../src/ReceiveCoordinator.cs)、[TransferFailureFeedback.cs](../src/TransferFailureFeedback.cs)、[TransferWindow.Batch.cs](../src/TransferWindow.Batch.cs) | [AutoRetryCoordinator.java](../android/app/src/main/java/org/feiqlight/android/AutoRetryCoordinator.java)、[TransferCoordinator.java](../android/app/src/main/java/org/feiqlight/android/TransferCoordinator.java)、[HistoryQueryCoordinator.java](../android/app/src/main/java/org/feiqlight/android/HistoryQueryCoordinator.java)、[RejectionOutbox.java](../android/app/src/main/java/org/feiqlight/android/RejectionOutbox.java)、[ReceivedFilesManager.java](../android/app/src/main/java/org/feiqlight/android/ReceivedFilesManager.java)、[StorageMaintenance.java](../android/app/src/main/java/org/feiqlight/android/StorageMaintenance.java)、[TransferFailureFeedback.java](../android/app/src/main/java/org/feiqlight/android/TransferFailureFeedback.java)、[TransferBatchActions.java](../android/app/src/main/java/org/feiqlight/android/TransferBatchActions.java) |
| 发送准备恢复、接收与 SAF 授权 | [ChatForm.SendRecovery.cs](../src/ChatForm.SendRecovery.cs)、[ChatForm.Receive.cs](../src/ChatForm.Receive.cs) | [SendPreparationRecovery.java](../android/app/src/main/java/org/feiqlight/android/SendPreparationRecovery.java)、[SendContentAccess.java](../android/app/src/main/java/org/feiqlight/android/SendContentAccess.java)、[DocumentGrants.java](../android/app/src/main/java/org/feiqlight/android/DocumentGrants.java) |
| 设置、外观与关于更新 | [SettingsDialog.cs](../src/SettingsDialog.cs)、[SettingsDialog.Navigation.cs](../src/SettingsDialog.Navigation.cs)、[SettingsDialog.Controls.cs](../src/SettingsDialog.Controls.cs)、[SettingsDialog.Appearance.cs](../src/SettingsDialog.Appearance.cs)、[SettingsDialog.About.cs](../src/SettingsDialog.About.cs)、[UpdatePrompt.cs](../src/UpdatePrompt.cs) | [SettingsUi.java](../android/app/src/main/java/org/feiqlight/android/SettingsUi.java)、[AppearanceSettingsUi.java](../android/app/src/main/java/org/feiqlight/android/AppearanceSettingsUi.java)、[UpdateUi.java](../android/app/src/main/java/org/feiqlight/android/UpdateUi.java) |
| 主题、基础控件与联系人弹窗 | [Theme.cs](../src/Theme.cs)、[ThemedControls.cs](../src/ThemedControls.cs)、[ModernWindow.cs](../src/ModernWindow.cs)、[ContactDialogs.cs](../src/ContactDialogs.cs) | [MainActivityViews.java](../android/app/src/main/java/org/feiqlight/android/MainActivityViews.java)（状态仍由 `MainActivity` 持有） |
| 消息列表、绘制、回底与操作 | [BubbleHistory.cs](../src/BubbleHistory.cs)、[BubbleHistory.Layout.cs](../src/BubbleHistory.Layout.cs)、[BubbleHistory.Paint.cs](../src/BubbleHistory.Paint.cs)、[BubbleHistory.Media.cs](../src/BubbleHistory.Media.cs) | [ChatMessageListUi.java](../android/app/src/main/java/org/feiqlight/android/ChatMessageListUi.java)、[ChatPageLoader.java](../android/app/src/main/java/org/feiqlight/android/ChatPageLoader.java)、[ChatCardUi.java](../android/app/src/main/java/org/feiqlight/android/ChatCardUi.java)、[ChatMessageActionsUi.java](../android/app/src/main/java/org/feiqlight/android/ChatMessageActionsUi.java)、[ScrollBottomButton.java](../android/app/src/main/java/org/feiqlight/android/ScrollBottomButton.java) |
| 历史、任务和文件界面 | [HistoryDialog.cs](../src/HistoryDialog.cs)、[ChatForm.HistoryLoad.cs](../src/ChatForm.HistoryLoad.cs)、[HistoryCleanup.cs](../src/HistoryCleanup.cs)、[HistoryCleanupDialog.cs](../src/HistoryCleanupDialog.cs) | [HistorySearchUi.java](../android/app/src/main/java/org/feiqlight/android/HistorySearchUi.java)、[HistoryCleanup.java](../android/app/src/main/java/org/feiqlight/android/HistoryCleanup.java)、[HistoryCleanupUi.java](../android/app/src/main/java/org/feiqlight/android/HistoryCleanupUi.java)、[TransferTasksUi.java](../android/app/src/main/java/org/feiqlight/android/TransferTasksUi.java)、[ResumeProgress.java](../android/app/src/main/java/org/feiqlight/android/ResumeProgress.java)、[FileActionsUi.java](../android/app/src/main/java/org/feiqlight/android/FileActionsUi.java)、[ChatRow.java](../android/app/src/main/java/org/feiqlight/android/ChatRow.java) |
| 连接、发现、服务托管与剪贴板回连 | `LanService` 同名部分类型 | [ServiceConnectionHost.java](../android/app/src/main/java/org/feiqlight/android/ServiceConnectionHost.java)（状态仍归 `ChatService`）、[LanConnectionPool.java](../android/app/src/main/java/org/feiqlight/android/core/LanConnectionPool.java)、[LanDiscovery.java](../android/app/src/main/java/org/feiqlight/android/core/LanDiscovery.java)、[LanOfferStore.java](../android/app/src/main/java/org/feiqlight/android/core/LanOfferStore.java)、[LanClipboard.java](../android/app/src/main/java/org/feiqlight/android/core/LanClipboard.java) |
| 应用恢复与媒体预览 | [MediaPreview.cs](../src/MediaPreview.cs)、[MediaBrowserGrid.cs](../src/MediaBrowserGrid.cs) | [ConnectionRestore.java](../android/app/src/main/java/org/feiqlight/android/ConnectionRestore.java)、[MediaPreview.java](../android/app/src/main/java/org/feiqlight/android/MediaPreview.java) |
| 访客、共享入口与远控终端 | [GuestWindow.Controls.cs](../src/GuestWindow.Controls.cs)、[ToolsService.Requests.cs](../src/ToolsService.Requests.cs)、[RemoteTerminal.cs](../src/RemoteTerminal.cs) | [GuestToolsHost.java](../android/app/src/main/java/org/feiqlight/android/GuestToolsHost.java)、[GuestSharingUi.java](../android/app/src/main/java/org/feiqlight/android/GuestSharingUi.java)、[GuestConfigurationUi.java](../android/app/src/main/java/org/feiqlight/android/GuestConfigurationUi.java)、[RemoteConnectionRecovery.java](../android/app/src/main/java/org/feiqlight/android/RemoteConnectionRecovery.java)；共用网页 [terminal.js](../assets/tools/terminal.js)、[remote-input.js](../assets/tools/remote-input.js) |
| 截图监听与同步设置 | 系统图片剪贴板监听沿用 `ClipboardSync` | [ScreenshotSync.java](../android/app/src/main/java/org/feiqlight/android/ScreenshotSync.java)、[ClipboardSettingsUi.java](../android/app/src/main/java/org/feiqlight/android/ClipboardSettingsUi.java) |
| 快捷按钮、后台常驻与辅助恢复 | 沿用托盘连接 | [BackgroundRuntime.java](../android/app/src/main/java/org/feiqlight/android/BackgroundRuntime.java)、[BackgroundAssistService.java](../android/app/src/main/java/org/feiqlight/android/BackgroundAssistService.java)、[BackgroundKeepAliveOverlay.java](../android/app/src/main/java/org/feiqlight/android/BackgroundKeepAliveOverlay.java)、[FeiQTileService.java](../android/app/src/main/java/org/feiqlight/android/FeiQTileService.java)、[BackgroundSettingsUi.java](../android/app/src/main/java/org/feiqlight/android/BackgroundSettingsUi.java)、[BackgroundAssistRecovery.java](../android/app/src/main/java/org/feiqlight/android/BackgroundAssistRecovery.java)、[BackgroundAssistUserService.java](../android/app/src/main/java/org/feiqlight/android/BackgroundAssistUserService.java)、[IBackgroundAssistControl.aidl](../android/app/src/main/aidl/org/feiqlight/android/IBackgroundAssistControl.aidl) |
| 拆分后的定向测试入口 | [ToolsTests.cs](../tests/ToolsTests.cs)、[ToolsTests.Desktop.cs](../tests/ToolsTests.Desktop.cs)、[SendPreparationRecoveryTests.Rejections.cs](../tests/SendPreparationRecoveryTests.Rejections.cs)、[PerformanceExperienceTests.cs](../tests/PerformanceExperienceTests.cs)、[清理入口交互](../tests/PerformanceExperienceTests.CleanupUi.cs) | [UiSettingsFlowTest.java](../android/app/src/test/java/org/feiqlight/android/UiSettingsFlowTest.java)、[UiTestSupport.java](../android/app/src/test/java/org/feiqlight/android/UiTestSupport.java)、[RejectionOutboxTest.java](../android/app/src/test/java/org/feiqlight/android/RejectionOutboxTest.java)、[PerformanceExperienceTest.java](../android/app/src/test/java/org/feiqlight/android/PerformanceExperienceTest.java) |

访客窗口的会话结束、文本小窗和位置记忆见 [GuestWindow.Lifecycle.cs](../src/GuestWindow.Lifecycle.cs)；双端复审边界验证入口为 [recheck128.ps1](../tests/recheck128.ps1) 与 [Recheck128Test.java](../android/app/src/test/java/org/feiqlight/android/Recheck128Test.java)。

## 版本管理与本地资料

离线文本、图片暂存、聊天页重建与切网恢复的验证入口见[开发与验证](开发与验证.md#离线图文设备验证)。Android 的短期 URI 副本归 `SendDocumentBatch` 管理，雷电隔离包入口为 `OfflineChatInstrumentation`。

现行文档随源码提交；验证记录放 `build/`，过期审查和重复计划按用户要求回收，不再累积历史快照目录。密钥、签名、聊天资料和本机记录不提交。新增公开文档按 `.gitignore` 白名单放行；构建所需的 [素材许可](Twemoji-LICENSE-GRAPHICS.txt) 须保留。
