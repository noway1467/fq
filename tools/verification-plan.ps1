# 这里只登记已有回归的选择关系；未登记的代码必须显式列出，不能用默认全量掩盖遗漏。
function Get-VerificationChangedFiles([string]$Project, [string]$BaseRef = 'HEAD') {
    $revision = & git -C $Project rev-parse --verify --end-of-options "$BaseRef^{commit}"
    if ($LASTEXITCODE -ne 0) { throw "无法解析验证基线：$BaseRef" }
    $files = [Collections.Generic.List[string]]::new()
    foreach ($cached in @($false, $true)) {
        $arguments = @('-C', $Project, '-c', 'core.quotepath=false', 'diff', '--name-only', '--no-renames')
        if ($cached) { $arguments += '--cached' }
        $changed = & git @arguments $revision --
        if ($LASTEXITCODE -ne 0) { throw '读取 Git 改动失败' }
        foreach ($file in $changed) { $files.Add($file) }
    }
    $untracked = & git -C $Project -c core.quotepath=false ls-files --others --exclude-standard
    if ($LASTEXITCODE -ne 0) { throw '读取 Git 新文件失败' }
    foreach ($file in $untracked) { $files.Add($file) }
    return @($files | Sort-Object -Unique)
}

function Get-VerificationPlan([string[]]$Files) {
    $android = 'org.feiqlight.android.'
    $rules = @(
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/Clipboard(Inbox|Sync)[.]java$'
            AndroidTests = @("${android}ClipboardTextRetryTest", "${android}ClipboardImageTest", "${android}CollaborationTest") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/ClipboardInbox[.]java$'
            AndroidTests = @("${android}CollaborationReviewTest.staleClipboardIntentCannotDiscardNewerNotification") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/core/LanReleaseQueue[.]java$'
            AndroidTests = @("${android}core.NetworkRecoveryTest.releaseConfirmationKeepsReplacedCallbackAndIgnoresDuplicateAck",
                "${android}RejectionOutboxTest") },
        @{ Pattern = ('^android/app/src/main/java/org/feiqlight/android/' +
                '(core/(LanOfferStore|StoredOffers|LanNode)|AutoRetryCoordinator|TransferCoordinator|' +
                'ChatStore|OutgoingRetryStore|ServiceConnectionHost)[.]java$')
            AndroidTests = @("${android}core.WholeOfferCancelTest",
                "${android}core.NetworkRecoveryTest.failedSnapshotRearmsAndClosingTimerKeepsCompletion",
                "${android}core.NetworkRecoveryTest.committedStopClosesActiveOfferEvenWhenSnapshotIsBlocked",
                "${android}FileFeaturesTest.autoRetryResumesHistoricalPartsAndReplaysOriginalAttachmentsWithoutPairing",
                "${android}SettingsMessageTest.offlineRetryStopRevokesDeliveredSnapshotAndReconcilesOlderHistory",
                "${android}SettingsMessageTest.legacyCompletionMigrates") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/OutgoingRetryStore[.]java$'
            AndroidTests = @("${android}PerformanceExperienceTest.p2BoundedRetryPaginationSkipsStoppedAndNeverStarvesTail",
                "${android}FileTaskIndexTest.upgrade12FindsOldInvitationsAndKeepsRetryCodesAcrossReopen",
                "${android}TransferMilestoneTest.failureAfterOnlineScanRetriesTextAndFileWithoutAnotherPresenceEvent") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/core/(LanNode|LanConnectionPool)[.]java$'
            AndroidTests = @("${android}core.NetworkRecoveryTest.shutdownDuringUdpBindingReleasesPortsBeforeBackgroundCleanup") },
        @{ Pattern = '^src/(LanService[.](Offers|Messages)|MainForm[.]AutoRetry)[.]cs$'
            WindowsPerformance = @('U2') },
        @{ Pattern = ('^(src/LanService[.](Messages|Offers)[.]cs|' +
                'tests/(WholeOfferCancelTests[.]cs|whole-offer-cancel[.]ps1))$')
            WindowsWholeOfferCancel = $true },
        @{ Pattern = '^src/BubbleHistory[.](Media|Layout)[.]cs$'; WindowsMedia = $true },
        @{ Pattern = '^(src/(LanService[.]Clipboard|ClipboardSync)|tests/UiSmokeTests[.]ClipboardHistory)[.]cs$|^tests/clipboard-sync[.]ps1$'
            WindowsClipboard = $true; WindowsTransfer = @('settings-cleanup'); Interop = $true },
        @{ Pattern = '^(src/StorageProbe|tests/SettingsCleanupTests)[.]cs$'
            WindowsTransfer = @('settings-cleanup', 'selection', 'local-files') },
        @{ Pattern = '^src/(LocalStore\.Rejections|MainForm\.Rejections|LanService\.Releases)\.cs$'
            WindowsSend = @('拒收通知写失败', '保存后拒收', '附件取消回执', '清理聊天记录后待发拒收'); Interop = $true },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/RejectionOutbox\.java$'
            AndroidTests = @("${android}RejectionOutboxTest", "${android}ReceiveRejectionTest",
                "${android}SendPreparationRecoveryTest.offlineRefusal*") },
        @{ Pattern = '^tests/SendPreparationRecoveryTests\.Rejections\.cs$'
            WindowsSend = @('拒收通知写失败', '保存后拒收', '附件取消回执', '清理聊天记录后待发拒收') },
        @{ Pattern = '^tests/SendPreparationRecoveryTests\.DraftCommit\.cs$'
            WindowsSend = @('草稿提交') },
        @{ Pattern = '^tests/SendPreparationRecoveryTests\.Preview\.cs$'
            WindowsSend = @('草稿混合预览') },
        @{ Pattern = '^(src/LanService\.Releases|tests/SendPreparationRecoveryTests\.Rejections)\.cs$'
            WindowsSend = @('拒收确认期间切网') },
        @{ Pattern = '^tests/SmallFileTransferTests\.cs$'; WindowsFileSync = $true },
        @{ Pattern = '^src/(LanService\.Offers|LocalStore\.History|ChatRecord)\.cs$'
            WindowsSend = @('重启后附件气泡') },
        @{ Pattern = '^src/(LocalStore\.(AttachmentIndex|ReceivedRecovery)|FileStamp|HistoryCompaction|HistoryStorage|Models)\.cs$'
            WindowsTransfer = @('local-files'); WindowsSend = @('单一读出口', '跨端共用入站批次', '普通文本') },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(FileTaskIndex|HistoryArchive|TaskAdapter|TaskPageQuery|TaskSource|core/HistoryCipher)\.java$'
            AndroidTests = @("${android}FileTaskIndexTest", "${android}TaskSourceTest",
                "${android}HistoryArchiveTest") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(HistoryArchive|HistoryMirror)\.java$'
            AndroidTests = @("${android}HistoryArchiveTest.firstMigrationSchedulesMessagesWrittenDuringVerification",
                "${android}HistoryArchiveTest.directoryMigrationVerifiesWritesAndKeepsOriginalOnFailure",
                "${android}HistoryArchiveTest.slowMirrorKeepsOnlyOneQueuedSaveAndCloseIsIdempotent") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/IconButton\.java$'
            AndroidTests = @("${android}TaskSourceTest.pagesKeepTheOldestSearchMatchAndGuestAtThePageBoundary") },
        @{ Pattern = '^src/ThemeModeMenu\.cs$'; WindowsPerformance = @('UI') },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(IconButton|NavigationMenusUi)\.java$'
            AndroidTests = @("${android}NightModeMenuTest") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/FileActionsUi\.java$'
            AndroidTests = @("${android}KeyboardInputTest.chatPasteMenuRoutesImagesOnceAndKeepsTextPlain") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/core/(ReceiveRetry|SendRetry|LanOfferStore|SourceDigest|TransferRate)\.java$'
            AndroidTests = @("${android}core.IncomingBatchVectorTest", "${android}core.TransferRateTest",
                "${android}FileTaskIndexTest",
                "${android}TransferMilestoneTest.failureAfterOnlineScanRetriesTextAndFileWithoutAnotherPresenceEvent"); Interop = $true },
        @{ Pattern = '^tests/(android-interop|partial-interop|network-pressure|small-file-transfer|small-file-bench|whole-offer-cancel)\.ps1$'
            Interop = $true; PlanCheck = $true },
        @{ Pattern = '^tests/AndroidInterop\.(cs|java)$'; Interop = $true },
        @{ Pattern = '^src/AssemblyInfo\.cs$'; WindowsPerformance = @('U4') },
        @{ Pattern = '^src/(FirstFrameForm|MainForm[.]Shell)[.]cs$'
            WindowsUiInteraction = $true
            WindowsChat = @('输入法消息：选词时不发送、不保存临时拼音，完成后恢复草稿与布局')
            WindowsUiSmoke = @('输入区：短文本无滚动箭头、长文本滚轮直滚、多行首行可见与按钮不变形') },
        @{ Pattern = '^src/(MediaBrowserGrid|HistoryDialog)[.]cs$'
            WindowsMedia = $true; WindowsRecheck = @('旧格式历史媒体')
            WindowsUiSmoke = @('历史分类：统一入口、空态、搜索与窗口尺寸记忆') },
        @{ Pattern = ('^(src/(MediaPreview|WebpPreview|MediaBrowserGrid)[.]cs|src/third_party/webp/.*|' +
                'tools/webp-resources[.]ps1|tests/(media-preview[.]ps1|MediaPreviewRegressionTests[.]cs))$')
            WindowsMedia = $true; WindowsTransfer = @('selection') },
        @{ Pattern = '^src/Dialogs[.]cs$'; WindowsTransfer = @('local-files', 'selection') },
        @{ Pattern = '^src/Theme[.]cs$'; WindowsTransfer = @('selection', 'source-layout') },
        @{ Pattern = '^(tests/ScrollbarTests|src/(MouseWheelHoverRouter|SmoothScrollView))[.]cs$'
            WindowsTransfer = @('scrollbar') },
        @{ Pattern = '^src/TransferWindow([.](Selection|Thumbnails|Batch|FailedRetry))?[.]cs$'
            WindowsTransfer = @('selection', 'scrollbar') },
        @{ Pattern = '^(src/MainForm[.]TransferActions|src/LocalStore[.]ReceivedRecovery|tests/TransferFeatureTests[.]Selection)[.]cs$'
            WindowsTransfer = @('selection', 'local-files') },
        @{ Pattern = ('^android/app/src/main/java/org/feiqlight/android/' +
                '(TaskSelection|TaskThumbnails|TaskFileDeletion|TaskRecordDeletion|' +
                'TaskAdapter|TransferTasksUi|TransferBatchActions|FailedRetrySheetUi|ReceivedFilesManager|TaskPageQuery|FileTaskIndex)[.]java$')
            AndroidTests = @("${android}TaskSelectionTest", "${android}TaskSourceTest") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/core/TransferStage[.]java$'
            AndroidTests = @("${android}TaskI18nTest.resumedVerificationStaysActiveUntilSave",
                "${android}TransferFeatureTest.finishingAtHundredPercentBlocksDeletionAndDisconnectEndsAllActiveStages",
                "${android}core.IncomingBatchVectorTest") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(FileActionsUi|TaskAdapter|I18n)[.]java$'
            AndroidTests = @("${android}TaskI18nTest") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/ChatCardUi[.]java$'
            AndroidTests = @("${android}TransferFeatureTest.taskButtonsReceivePauseCancelRejectOpenAndReReceive") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(ChatStore|TaskPageQuery|TransferTasksUi)[.]java$'
            AndroidTests = @("${android}TransferFeatureTest.taskButtonsReceivePauseCancelRejectOpenAndReReceive",
                "${android}TaskSelectionTest.savedProgressSupersedesOldRowUntilNextStorageCheck") },
        @{ Pattern = '^src/(ChatForm(\.(Send|SendRecovery))?|MainForm\.AutoRetry|ChatRecord)\.cs$'
            WindowsSend = @('*'); WindowsRecheck = @('草稿') },
        @{ Pattern = '^src/(MainForm\.TransferActions|CommitPublish)\.cs$'
            WindowsSend = @('取消发送等待写盘', '接收历史保存失败', '附件取消回执') },
        @{ Pattern = '^src/(MainForm\.(Messages|Transfers)|IncomingCancellationStore|LocalStore(\.History)?)\.cs$'
            WindowsSend = @('接收历史保存失败', '附件取消回执', '单一读出口') },
        @{ Pattern = '^src/(MainForm\.LocalFiles|LocalStore(\.History)?|ChatForm(\.Receive)?|BubbleHistory(\.Paint)?)\.cs$'
            WindowsTransfer = @('local-files') },
        @{ Pattern = '^src/ChatForm\.Receive\.cs$'; WindowsSend = @('附件取消回执') },
        @{ Pattern = '^(src/TransferWindow|tests/TransferSourceTests)\.cs$'; WindowsTransfer = @('sources') },
        @{ Pattern = '^src/(LanService\.Receive|Models|MainForm\.Transfers|ChatForm\.Receive|TransferWindow|BubbleHistory(\.(Paint|Media))?)\.cs$'
            WindowsTransfer = @('active-actions'); Interop = $true },
        @{ Pattern = ('^android/app/src/main/java/org/feiqlight/android/' +
                '(core/(LanFileTransfer|LanNode)|ReceiveScheduler|ChatService|TransferCoordinator|ChatCardUi|TransferTasksUi|ResumeProgress)\.java$')
            AndroidTests = @("${android}core.TransferRateTest",
                "${android}SettingsMessageTest.transferSpeedUpdatesCardAndClearsOnCompletionWithoutScrolling",
                "${android}TransferMilestoneTest.connectionAndServiceInterruptionKeepRealPartials"); Interop = $true },
        @{ Pattern = '^src/MainForm\.(Transfers|Menus)\.cs$'; WindowsTransfer = @('receive-menus') },
        @{ Pattern = '^(src/ToolsService(\.Requests)?|tests/ToolsTests(\.SharedFiles)?)\.cs$'; WindowsShare = $true },
        @{ Pattern = '^src/(LanService\.(Messages|Transport|Discovery|Unicast|SecureSync)|SecureIdentity|Protocol|MessageText)\.cs$'
            WindowsSend = @('*'); Interop = $true },
        @{ Pattern = '^src/PairingCode\.cs$'; Interop = $true },
        @{ Pattern = '^src/(ContactDialogs|LanService[.]SecureSync|MainForm[.](Menus|Shell))[.]cs$'
            WindowsRecheck = @('扫码配对成功') },
        @{ Pattern = '^src/(LanService|ChatForm[.]HistoryLoad|MainForm[.]TransferActions|LocalStore)[.]cs$'
            WindowsTransfer = @('selection', 'sources') },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/core/PairingCode\.java$'
            AndroidTests = @("${android}core.PairingCodeTest"); Interop = $true },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/core/(LanDiscovery|LanSecureSession|LanReleaseQueue)\.java$'
            AndroidTests = @("${android}core.NetworkRecoveryTest.lateReleaseAckDoesNotRestoreOldAddress") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/core/(LanDiscovery|LanSecureSession|LanConnectionPool)\.java$'
            AndroidTests = @("${android}core.NetworkRecoveryTest.rejectedRouteExhaustsPendingTextAttempts") },
        @{ Pattern = '^src/(GuestWindow(\..+)?|ModernWindow)\.cs$'; WindowsRecheck = @('A ') },
        @{ Pattern = '^(src/(GuestWindow(\..+)?|GuestLink|GuestShares|GuestTransfer|LanNetwork|ToolsHttp)|tests/GuestLifetimeTests(\..+)?)\.cs$'
            WindowsGuest = $true },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(GuestLink|GuestListUi|GuestSessions|GuestToolsHost|GuestConfigurationUi|GuestSharingUi|DocumentSource)\.java$'
            AndroidTests = @("${android}GuestLifetimeTest", "${android}GuestRecoveryTest") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(GuestLink|GuestListUi|GuestSessions|LanNetwork)[.]java$'
            AndroidTests = @("${android}GuestWifiRecoveryTest") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/core/ToolsHttp\.java$'
            AndroidTests = @("${android}GuestLifetimeTest", "${android}GuestRecoveryTest",
                "${android}GuestArchiveTest", "${android}SharedFilesTest", "${android}PhoneRemoteTest") },
        @{ Pattern = '^src/(MainForm(\.(Menus|Shell))?|ContactDialogs|HistoryDialog)\.cs$'
            WindowsRecheck = @('C '); WindowsSend = @('模态', '自动重试开关') },
        @{ Pattern = '^src/RemoteTerminal\.cs$'; WindowsReview = @('UTF-8', '真实 cmd')
            Browser = @('interaction', 'terminal-errors', 'terminal-lifecycle') },
        @{ Pattern = '^(src/(RemoteTerminal|ToolsService(\.Requests)?)|tests/ToolsTests(\.Desktop)?)\.cs$'
            WindowsTools = @('关闭终端唤醒', '终端等待桌面', '远控快捷键与远程终端', '移除过期远控', '锁屏或注销') },
        @{ Pattern = '^(src/RemoteDesktop|tests/ToolsTests\.Desktop)\.cs$'; DesktopInput = $true; Browser = @('interaction') },
        @{ Pattern = '^src/LanService\.cs$'; WindowsSend = @('工具回连额度'); Interop = $true },
        @{ Pattern = '^src/LanService(\.Transport)?\.cs$'; WindowsConnection = @('退出') },
        @{ Pattern = '^src/(Diagnostics|LanService([.](RefreshTiming|Discovery|Unicast|Transport))?|MainForm([.]Menus)?|SettingsDialog([.]Controls)?)[.]cs$'
            WindowsConnection = @('慢刷新')
            WindowsUiSmoke = @('诊断：默认关闭、持久化、轮转限额及清除不影响历史') },
        @{ Pattern = '^src/History(Backup|StorageDialog)\.cs$'; WindowsReview = @('历史缺失时间', '旧附件备份') },
        @{ Pattern = '^src/(ChatRecord|LocalStore\.History|GlobalHistorySearch)\.cs$'
            WindowsReview = @('旧附件检索', '旧附件备份'); WindowsRecheck = @('旧格式历史媒体') },
        @{ Pattern = '^(assets/tools/guest\.js|tests/guest-queue\.cjs)$'; GuestQueue = $true },
        @{ Pattern = '^(assets/tools/guest\.(js|css|html)|tests/guest-folder-browser\.cjs)$'
            GuestBrowser = $true; WindowsTransfer = @('guest-text') },
        @{ Pattern = '^src/SettingsDialog(\.Controls)?\.cs$'; WindowsSend = @('自动重试开关') },
        @{ Pattern = '^src/BubbleHistory\.Layout\.cs$'; WindowsRecheck = @('草稿') },
        @{ Pattern = '^src/(BubbleHistory([.](Paint|Layout))?|Models|TransferWindow)[.]cs$'
            WindowsChat = @('媒体传输进度：等待、续传、校验与重收不丢百分比')
            WindowsUiSmoke = @('文件进度卡片：逐文件渲染、方向隔离与更新不抢滚动') },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(ChatCardUi|I18n)[.]java$'
            AndroidTests = @("${android}UiTest.fileProgressRendersPerCardAndUpdatesWithoutRebuildingOrStealingScroll",
                "${android}UiTest.mediaBubblesKeepAspectRatioOverlayMenuAndStableDecodedLayout") },
        @{ Pattern = '^src/BubbleHistory[.](Paint|Media)[.]cs$'
            WindowsChat = @('图片气泡：比例、贴边、状态标签、文件命中与异步阅读位置') },
        @{ Pattern = '^(src/BubbleHistory(\.Layout)?|tests/ChatRegressionTests(\.Runner)?)\.cs$'
            WindowsChat = @('聊天区收起时连续收信与双图入队') },
        @{ Pattern = '^src/BubbleHistory\.Preparations\.cs$'
            WindowsSend = @('自动拖入和转发草稿', '离线切网自动恢复', '重启后丢弃附件草稿', '草稿混合预览') },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/MenuIcon\.java$'
            AndroidTests = @("${android}SettingsValidationTest.invalidConcurrencySelectsItsOwnPageAndKeepsOtherFieldsClear") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/NavigationMenusUi\.java$'
            AndroidTests = @("${android}Recheck128Test.hiddenOnlineContactsStayOutOfForwardAndSystemShare") },
        @{ Pattern = ('^android/app/src/main/java/org/feiqlight/android/' +
                '(MainActivity|NavigationMenusUi|core/(PairingCode|LanSecureSession))[.]java$')
            AndroidTests = @("${android}UiSettingsFlowTest.addContactActionsKeepGapsInBothThemes",
                "${android}core.PairingCodeTest.scannedTlsRequiresReceiverConsentAndPinnedCertificate") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(MainActivity|ChatWallpaper)[.]java$'
            AndroidTests = @("${android}SettingsValidationTest.backgroundImageSwapUpdatesWallpaperOwnerWithoutOverlayingScroll") },
        @{ Pattern = '^src/UpdateChecks\.cs$'; WindowsReview = @('持久化更新记录') },
        @{ Pattern = '^assets/tools/(terminal\.js|app\.js|index\.html|app\.css)$'
            Browser = @('interaction', 'terminal-errors', 'terminal-lifecycle') },
        @{ Pattern = '^assets/tools/remote-input\.js$'; Browser = @('interaction') },
        @{ Pattern = ('^android/app/src/main/java/org/feiqlight/android/' +
                '(SendPreparation.+|SendDocumentBatch|TextOutbox|AutoRetryCoordinator|TransferCoordinator|ChatService|ChatStore)\.java$')
            AndroidTests = @("${android}SendPreparationRecoveryTest", "${android}SendPreparationCaptureTest",
                "${android}SendPreparationDraftsTest") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(MainActivity|MainPagesUi|ChatMessageListUi|ChatPageLoader|ChatInput)\.java$'
            AndroidTests = @("${android}SendPreparationCaptureTest.waitingCardRendersAndCancelsInBothThemes",
                "${android}KeyboardInputTest") },
        @{ Pattern = ('^android/app/src/main/java/org/feiqlight/android/' +
                '(ChatScroll|ChatRow|ChatCardUi|ChatMessageListUi|MediaPreview|SendPreparationPreview)\.java$')
            AndroidTests = @("${android}ChatScrollAndHighlightTest.longChatShowsBothDirectionsAndReloadsOldPreviewsWhenScrolling",
                "${android}MediaPreviewRegressionTest", "${android}UiTest.sentImagePreviewPersistsAndMissingCacheKeepsFileActions",
                "${android}UiTest.mediaBubblesKeepAspectRatioOverlayMenuAndStableDecodedLayout") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/RemoteInputService\.java$'
            AndroidTests = @("${android}RemoteInputDeadlineTest", "${android}Recheck128Test.remote*") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(DocumentGrants|ActivityResultsUi)\.java$'
            AndroidTests = @("${android}Review128Test", "${android}Recheck128Test.batch*") },
        @{ Pattern = ('^android/app/src/main/java/org/feiqlight/android/' +
                '(core/LanIncoming|core/LanDiscovery|ServiceConnectionHost|TransferCoordinator)\.java$')
            AndroidTests = @("${android}CollaborationTest.incomingAckWaitsForSqliteAndOriginalPacketSurvivesRetry")
            Interop = $true },
        @{ Pattern = ('^android/app/src/main/java/org/feiqlight/android/' +
                '(core/(LanDiscovery|LanNode|LanReleaseQueue|LanSecureSession)|ReceiveScheduler|ServiceConnectionHost|TransferCoordinator)\.java$')
            AndroidTests = @("${android}TransferMilestoneTest.earlySingleCancelKeepsSiblingInvitationAndHistory",
                "${android}core.NetworkRecoveryTest.trustedCancellationArrivesBeforeRediscovery"); Interop = $true },
        @{ Pattern = ('^android/app/src/main/java/org/feiqlight/android/' +
                '(SharedFiles|SharedFolderSettings|ToolsPairings|GuestToolsHost)\.java$')
            AndroidTests = @("${android}SharedFilesTest") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/ReceivedStorage\.java$'
            AndroidTests = @("${android}DownloadStorageTest", "${android}FileFeaturesTest.missingSavedFilesDiscardOnlyStaleLocations") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/ReceiveScheduler\.java$'
            AndroidTests = @("${android}TransferMilestoneTest.connectionAndServiceInterruptionKeepRealPartials") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(AutoRetryCoordinator|ReceiveScheduler)\.java$'
            AndroidTests = @("${android}TransferMilestoneTest.disablingAutomaticReceiveKeepsWaitingButManualAndReenableStillWork",
                "${android}TransferMilestoneTest.manualTakeoverSurvivesRetrySwitchAndOfflineAutomaticHeadDoesNotBlock",
                "${android}TransferMilestoneTest.disablingRetryDropsOnlyAutomaticWaitingAndKeepsManualReceives") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(ReceivedFilesManager|ChatStore)\.java$'
            AndroidTests = @("${android}ReceiveRejectionTest.failedHistoryDeletionPreservesPartialUntilRetryCommits",
                "${android}FileFeaturesTest.deletePartialsAllHistory") },
        @{ Pattern = ('^android/app/src/main/java/org/feiqlight/android/' +
                '(IncomingOfferCompletion|ReceivedFilesManager|ReceiveScheduler|ChatPageResolver|ChatCardUi|' +
                'ChatMessageActionsUi|TransferTasksUi|CommitPublish)\.java$')
            AndroidTests = @("${android}ReceiveRejectionTest",
                "${android}TransferMilestoneTest.earlySingleCancelKeepsSiblingInvitationAndHistory",
                "${android}FileFeaturesTest.cancelKeepsSavedHistory") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/core/IncomingBatchState\.java$'
            AndroidTests = @("${android}core.IncomingBatchVectorTest", "${android}ReceiveRejectionTest") },
        @{ Pattern = '^android/app/build\.gradle$'; AndroidTests = @("${android}core.IncomingBatchVectorTest") },
        @{ Pattern = '^android/app/src/androidTest/java/org/feiqlight/android/(OfflineChatInstrumentation|SendPreparationDeviceScenario)\.java$'
            DeviceTests = @('offline-chat') },
        @{ Pattern = '^android/app/src/main/(AndroidManifest\.xml|java/org/feiqlight/android/QrScanActivity\.java)$'
            AndroidTests = @("${android}QrScanActivityTest") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(ReceivedDirectoryUi|ReceivedStorage|ActivityResultsUi)\.java$'
            AndroidTests = @("${android}SettingsValidationTest", "${android}DownloadStorageTest",
                "${android}FileFeaturesTest") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/GuestTransfer\.java$'
            AndroidTests = @("${android}GuestLifetimeTest", "${android}GuestRecoveryTest",
                "${android}GuestArchiveTest.singleGuestDownloadEncodesTheFilenameWithoutChangingItsName") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/PhoneRemote(Access|Service)\.java$'
            AndroidTests = @("${android}PhoneRemoteTest.remotePortUsesActiveConnectionAndRejectsDisconnectedService",
                "${android}PhoneRemoteTest.clipboardRoutesRequireAuthorizationRejectReadAndValidateText") },
        @{ Pattern = ('^android/app/src/main/java/org/feiqlight/android/' +
                '(DocumentPicker|FileActionsUi|AppearanceSettingsUi|GuestConfigurationUi|GuestSharingUi|HistoryStorageUi|QrScanActivity)\.java$')
            AndroidTests = @("${android}Recheck128Test.deniedFilePickerAndInstallSettingsKeepActivityUsable",
                "${android}UiTest.fileOpeningUsesMimeReadGrantChooserAndExplicitApkPermission") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(BackgroundSettingsUi|SettingsUi)\.java$'
            AndroidTests = @("${android}SettingsValidationTest",
                "${android}Recheck128Test.systemSettingsFallbacksKeepBothEntryPointsSafe") },
        @{ Pattern = ('^android/app/src/main/java/org/feiqlight/android/' +
                '(core/(LanConnectionPool|LanDiscovery|LanSecureSession|Protocol|SecureIdentity)|LanNetwork)\.java$')
            AndroidTests = @("${android}core.ConnectionCleanupTest", "${android}SendPreparationRecoveryTest")
            Interop = $true },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/core/SecureIdentity\.java$'
            AndroidTests = @(
                "${android}SecureFeaturesTest.conscryptClientPresentsSelfSignedCertWhenServerSendsTrustedIssuers") },
        @{ Pattern = '^tests/(Review128Tests\.cs|review128\.ps1)$'; WindowsReview = @('*') },
        @{ Pattern = '^tests/(Recheck128Tests\.cs|recheck128\.ps1)$'; WindowsRecheck = @('*') },
        @{ Pattern = '^tests/(ConnectionStatusTests\.cs|connection-status\.ps1)$'; WindowsConnection = @('*') },
        @{ Pattern = '^tests/(SendPreparationRecoveryTests(\.History)?\.cs|send-preparation-recovery\.ps1)$'
            WindowsSend = @('*') },
        @{ Pattern = '^tests/(IncomingBatchVectorTests\.cs|incoming-batch-vectors\.json)$'
            WindowsSend = @('跨端共用入站批次')
            AndroidTests = @("${android}core.IncomingBatchVectorTest",
                "${android}HistoryArchiveTest.backupAndRecoveryContractMatchesWindows") },
        @{ Pattern = '^(build\.ps1|tests/(ProtocolVectorTests\.cs|protocol-guest\.ps1|package-smoke\.ps1|incoming-batch-vectors\.json))$'
            ProtocolVectors = $true },
        @{ Pattern = ('^(src/(ChatForm(\.Receive)?|IncomingCancellationStore)\.cs|' +
                'tests/(transfer-features\.ps1|TransferFeatureTests(\.(Receive|TransferActions))?\.cs))$')
            WindowsTransfer = @('receive-menus', 'active-actions') },
        @{ Pattern = '^tests/TransferFeatureTests(\.(LocalFiles|Receive))?\.cs$'; WindowsTransfer = @('local-files') },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/ChatStore\.java$'
            AndroidTests = @("${android}HistoryArchiveTest.encryptedSelectionImportIsAtomicDeduplicatedAndPreservesDeletion") },
        @{ Pattern = '^tests/review128-browser\.cjs$'
            Browser = @('interaction', 'terminal-errors', 'terminal-lifecycle') },
        @{ Pattern = '^(tools/verify\.ps1|tools/verification-plan\.ps1|tests/verification-plan\.ps1)$'
            PlanCheck = $true },
        @{ Pattern = '^src/ChatForm\.HistoryLoad\.cs$'; WindowsPerformance = @('P1') },
        @{ Pattern = '^src/ReceiveCoordinator\.cs$'
            WindowsPerformance = @('P2'); WindowsTransfer = @('active-actions') },
        @{ Pattern = '^src/TransferFailureFeedback\.cs$'; WindowsPerformance = @('U1', 'UI') },
        @{ Pattern = '^src/TransferWindow\.(Batch|FailedRetry)\.cs$'
            WindowsPerformance = @('U2'); WindowsTransfer = @('sources', 'active-actions') },
        @{ Pattern = '^src/HistoryCleanup\.cs$'
            WindowsPerformance = @('U3'); WindowsTransfer = @('local-files') },
        @{ Pattern = '^src/HistoryCleanupDialog(\.Picker)?\.cs$'; WindowsPerformance = @('U3', 'UI') },
        @{ Pattern = '^src/Widgets\.cs$'; WindowsPerformance = @('UI'); WindowsTransfer = @('sources') },
        @{ Pattern = '^src/(SettingsDialog\.About|UpdatePrompt|UpdateDialog(\.Notes)?)\.cs$'
            WindowsPerformance = @('U4', 'UI'); WindowsReview = @('持久化更新记录') },
        @{ Pattern = '^tests/AutomaticUpdateTests\.cs$'
            WindowsReview = @('持久化更新记录'); WindowsPerformance = @('U4') },
        @{ Pattern = '^tests/performance-experience\.ps1$'; WindowsPerformance = @('*'); PlanCheck = $true },
        @{ Pattern = '^tests/PerformanceExperienceTests\.cs$'; WindowsPerformance = @('*') },
        @{ Pattern = '^tests/PerformanceExperienceTests\.Update\.cs$'; WindowsPerformance = @('U4') },
        @{ Pattern = '^tests/(ChatRegressionTests(\.Runner)?\.cs|chat-regression\.ps1)$'
            WindowsChat = @('手动推送剪贴板期间退出程序不抛出 ObjectDisposedException') },
        @{ Pattern = '^tests/PerformanceExperienceTests\.CleanupUi\.cs$'; WindowsPerformance = @('P1', 'U3', 'UI') },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/ChatRow\.java$'
            AndroidTests = @("${android}PerformanceExperienceTest.p3CoalescesDuplicateProgressAndRefreshesOnlyVisibleCardsAndTerminal",
                "${android}SettingsMessageTest.transferSpeedUpdatesCardAndClearsOnCompletionWithoutScrolling") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(HistoryQueryCoordinator|ChatPageResolver|ChatService)[.]java$'
            AndroidTests = @("${android}UiTest.sentImagePreviewPersistsAndMissingCacheKeepsFileActions") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/HistoryQueryCoordinator\.java$'
            AndroidTests = @("${android}HistoryArchiveTest", "${android}PerformanceExperienceTest") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/TransferFailureFeedback\.java$'
            AndroidTests = @("${android}PerformanceExperienceTest.u1ClassifiesAllFiveFailuresRedactsSecretsAndClearsOnNetworkReset",
                "${android}PerformanceExperienceTest.p3CoalescesDuplicateProgressAndRefreshesOnlyVisibleCardsAndTerminal") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(TransferBatchActions|FailedRetrySheetUi)\.java$'
            AndroidTests = @("${android}PerformanceExperienceTest.u2BatchFilterProtectsSavedRefusedWaitingAndOtherPeers",
                "${android}TaskSourceTest") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/HistoryCleanup\.java$'
            AndroidTests = @("${android}HistoryCleanupTest",
                "${android}PerformanceExperienceTest.u3FilteredCleanupPreviewCancelAndSeparateConfirmationsProtectOriginalsAndBusy",
                "${android}ReceiveRejectionTest.failedHistoryDeletionPreservesPartialUntilRetryCommits") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/HistoryCleanupUi\.java$'
            AndroidTests = @("${android}PerformanceExperienceTest.nativeUiRendersDiagnosticsAboutAndCleanupInLightAndDark") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/Update(Checks|Ui)\.java$'
            AndroidTests = @("${android}AutomaticUpdateTest",
                "${android}PerformanceExperienceTest.u4ShowsCheckTimeAndPreservesLastSuccessOnFailureAndUnreadNotNotified",
                "${android}PerformanceExperienceTest.nativeUiRendersDiagnosticsAboutAndCleanupInLightAndDark") },
        @{ Pattern = '^tests/android-targeted\.ps1$'
            AndroidTests = @("${android}core.ConnectionCleanupTest"); PlanCheck = $true },
        @{ Pattern = '^assets/i18n/en\.txt$'
            WindowsPerformance = @('UI')
            AndroidTests = @("${android}UiSettingsFlowTest.languageSettingPersistsRerendersEnglishWithoutOverflowAndRestoresChinese") },
        @{ Pattern = '^src/(I18n|Program|ConfirmDialog\.Connection|ConnectionCodeDialog|ConversationList|ChatForm\.ClipboardSync|EmojiPicker|GuestTextWindow|HistoryCleanupDialog(\.Picker)?|HistoryDialog|MessageActionPopup|Motion|SettingsDialog\.(Navigation|Appearance)|ThemedControls|ToolsWindow(\.Layout)?|TransferSourceStrip)\.cs$'
            WindowsPerformance = @('UI') },
        @{ Pattern = '^(tests/UiSmokeTests[.]SettingsTabs[.]cs|src/I18n[.]cs|assets/i18n/en[.]txt)$'
            WindowsPerformance = @('UI')
            WindowsUiSmoke = @('设置标签页：独立内容、跨页保留、错误定位及保存取消') },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/(I18n|MainActivityViews|ClipboardSettingsUi|ConversationAdapter|ConversationBrowser|ConnectionPrompt|FeiQTileService|GlobalSearchPanel|HistorySearchUi|MessageActionPopup|PhoneRemoteActivity|RemoteActivity|ScrollBottomButton)\.java$'
            AndroidTests = @("${android}UiSettingsFlowTest.languageSettingPersistsRerendersEnglishWithoutOverflowAndRestoresChinese") },
        @{ Pattern = '^android/app/src/main/java/org/feiqlight/android/FastScrollRail\.java$'
            AndroidTests = @("${android}FastScrollRailTest") },
        @{ Pattern = '^src/AttachmentQueueStrip(\..+)?\.cs$'
            WindowsUiSmoke = @('图片粘贴：快捷键与右键、真实 PNG 传输、移除清理及已发保留')
            WindowsUiInteraction = $true
            WindowsSend = @('草稿混合预览') },
        @{ Pattern = '^tests/UiSmokeTests\.cs$'; WindowsUiSmoke = @('*') },
        @{ Pattern = '^tests/ui-smoke\.ps1$'
            WindowsUiSmoke = @('图片粘贴：快捷键与右键、真实 PNG 传输、移除清理及已发保留')
            PlanCheck = $true },
        @{ Pattern = '^src/ToolsPairings\.cs$'
            WindowsShare = $true; WindowsTools = @('移除过期远控') },
        @{ Pattern = '^tests/GuestTextTests\.cs$'; WindowsTransfer = @('guest-text') },
        @{ Pattern = '^tests/(UiInteractionTests\.cs|ui-interaction\.ps1)$|^src/(MainForm\.Shell|HistoryDialog)\.cs$'
            WindowsUiInteraction = $true },
        @{ Pattern = '^tests/(SharingUiTests\.cs|sharing-ui\.ps1)$|^src/ToolsWindow(\.Layout)?\.cs$'
            WindowsSharingUi = $true },
        @{ Pattern = '^tests/(GroupBWindowTests\.cs|group-b-ui\.ps1)$'
            WindowsGroupBUi = $true }
    )
    $plan = [ordered]@{
        Files = @($Files | Sort-Object -Unique)
        WindowsReview = @(); WindowsRecheck = @(); WindowsSend = @(); WindowsConnection = @(); WindowsPerformance = @()
        AndroidTests = @(); Browser = @(); WindowsChat = @(); DeviceTests = @()
        WindowsUiSmoke = @(); WindowsUiInteraction = $false; WindowsSharingUi = $false; WindowsGroupBUi = $false
        Interop = $false; WindowsShare = $false; WindowsTools = @(); DesktopInput = $false
        GuestQueue = $false; GuestBrowser = $false; WindowsGuest = $false
        WindowsFileSync = $false; WindowsMedia = $false; WindowsClipboard = $false
        WindowsWholeOfferCancel = $false
        PlanCheck = $false; ProtocolVectors = $false; WindowsTransfer = @(); Unmapped = @(); Documentation = @(); Reasons = @()
    }
    $listKeys = @('WindowsReview', 'WindowsRecheck', 'WindowsSend', 'WindowsConnection', 'WindowsPerformance',
        'WindowsTools', 'WindowsTransfer', 'AndroidTests', 'Browser', 'WindowsChat', 'DeviceTests', 'WindowsUiSmoke')
    foreach ($file in $plan.Files) {
        if ($file -match '\.md$|^LICENSE$|^\.agents/|^\.gitignore$') {
            $plan.Documentation += $file
            continue
        }
        $matched = $false
        if ($file -match '^android/app/src/test/java/(.+Test)\.java$') {
            $plan.AndroidTests += $Matches[1].Replace('/', '.')
            $matched = $true
        }
        foreach ($rule in $rules) {
            if ($file -notmatch $rule.Pattern) { continue }
            $matched = $true
            foreach ($key in $listKeys) {
                if ($rule.ContainsKey($key)) { $plan[$key] += $rule[$key] }
            }
            if ($rule.Interop) { $plan.Interop = $true }
            if ($rule.WindowsShare) { $plan.WindowsShare = $true }
            if ($rule.WindowsFileSync) { $plan.WindowsFileSync = $true }
            if ($rule.WindowsWholeOfferCancel) { $plan.WindowsWholeOfferCancel = $true }
            if ($rule.WindowsMedia) { $plan.WindowsMedia = $true }
            if ($rule.WindowsClipboard) { $plan.WindowsClipboard = $true }
            if ($rule.DesktopInput) { $plan.DesktopInput = $true }
            if ($rule.PlanCheck) { $plan.PlanCheck = $true }
            if ($rule.ProtocolVectors) { $plan.ProtocolVectors = $true }
            if ($rule.WindowsGuest) { $plan.WindowsGuest = $true }
            if ($rule.GuestQueue) { $plan.GuestQueue = $true }
            if ($rule.GuestBrowser) { $plan.GuestBrowser = $true }
            if ($rule.WindowsUiInteraction) { $plan.WindowsUiInteraction = $true }
            if ($rule.WindowsSharingUi) { $plan.WindowsSharingUi = $true }
            if ($rule.WindowsGroupBUi) { $plan.WindowsGroupBUi = $true }
            $plan.Reasons += [pscustomobject]@{ file = $file; rule = $rule.Pattern }
        }
        if (!$matched) { $plan.Unmapped += $file }
    }
    foreach ($key in $listKeys) {
        $plan[$key] = @($plan[$key] | Sort-Object -Unique)
        if ($plan[$key] -contains '*') { $plan[$key] = @('*') }
    }
    # 整类已被选择时，不再追加它的方法过滤器；Gradle 只启动一次。
    $plan.AndroidTests = @($plan.AndroidTests | Where-Object {
        $candidate = $_
        !@($plan.AndroidTests | Where-Object { $candidate.StartsWith($_ + '.') }).Count
    })
    return [pscustomobject]$plan
}
