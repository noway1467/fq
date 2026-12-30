#requires -Version 7.0
param([Parameter(Mandatory)][string]$TemporaryDirectory)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
. "$PSScriptRoot/test-workspace.ps1"
. "$root/tools/verification-plan.ps1"
$temporary = Resolve-TestTemporaryDirectory $TemporaryDirectory
New-Item -ItemType Directory -Force -Path $temporary | Out-Null
$env:TEMP = $temporary
$env:TMP = $temporary
$env:TMPDIR = $temporary
$passed = 0
function Check([bool]$Condition, [string]$Message) {
    if (!$Condition) { throw $Message }
}
function Case([string]$Name, [scriptblock]$Body) {
    & $Body
    $script:passed++
    Write-Output "PASS $Name"
}
Case '文档改动不触发程序测试，未知代码明确列为未覆盖' {
    $plan = Get-VerificationPlan @('docs/开发与验证.md', '.gitignore', 'src/NewFeature.cs')
    Check ($plan.Documentation.Count -eq 2 -and $plan.Unmapped -contains 'src/NewFeature.cs') '丢失未覆盖文件'
    Check (!$plan.WindowsSend.Count -and !$plan.AndroidTests.Count -and !$plan.Interop) '自动扩成无关测试'
    $receive = Get-VerificationPlan @('src/ChatForm.Receive.cs')
    Check ($receive.WindowsSend.Count -eq 1 -and $receive.WindowsSend -contains '附件取消回执') '接收改动未选中对应的回执回归'
}
Case 'Windows 草稿和队列共用入口去重，不拉起 Android 或浏览器' {
    $plan = Get-VerificationPlan @('src/ChatForm.cs', 'src/ChatForm.Send.cs', 'tests/Recheck128Tests.cs')
    Check ($plan.WindowsSend.Count -eq 1 -and $plan.WindowsRecheck -contains '*') '未合并同一套测试'
    Check (!$plan.AndroidTests.Count -and !$plan.Browser.Count -and !$plan.Interop) '单端修改误触发其他层'
}
Case 'Windows 草稿提交和准备卡片分别选择定向回归' {
    $commit = Get-VerificationPlan @('tests/SendPreparationRecoveryTests.DraftCommit.cs')
    Check (!$commit.Unmapped.Count -and ($commit.WindowsSend -join ',') -eq '草稿提交') '草稿提交回归遗漏或范围扩大'
    $cards = Get-VerificationPlan @('src/BubbleHistory.Preparations.cs')
    Check (!$cards.Unmapped.Count -and $cards.WindowsSend.Count -eq 4) '准备卡片回归遗漏或范围扩大'
    foreach ($filter in @('自动拖入和转发草稿', '离线切网自动恢复', '重启后丢弃附件草稿', '草稿混合预览')) {
        Check ($cards.WindowsSend -contains $filter) "准备卡片遗漏回归：$filter"
    }
    $preview = Get-VerificationPlan @('tests/SendPreparationRecoveryTests.Preview.cs')
    Check (!$preview.Unmapped.Count -and ($preview.WindowsSend -join ',') -eq '草稿混合预览') '草稿预览回归遗漏或范围扩大'
}
Case '拒收持久化及重启补发登记双端定向入口' {
    $windows = Get-VerificationPlan @('src/LocalStore.Rejections.cs', 'src/MainForm.Rejections.cs',
        'src/LanService.Releases.cs', 'tests/SendPreparationRecoveryTests.Rejections.cs')
    Check (!$windows.Unmapped.Count -and $windows.WindowsSend.Count -eq 5 -and $windows.Interop) 'Windows 拒收入口遗漏'
    Check ($windows.WindowsSend -contains '拒收确认期间切网') '遗漏切网后拒收确认的在线状态回归'
    $sync = Get-VerificationPlan @('tests/SmallFileTransferTests.cs')
    Check ($sync.WindowsFileSync -and !$sync.Unmapped.Count) '遗漏小文件同步回归'
    $whole = Get-VerificationPlan @('tests/WholeOfferCancelTests.cs')
    Check ($whole.WindowsWholeOfferCancel -and !$whole.Unmapped.Count) '遗漏 Windows 整批取消回归'
    $offers = Get-VerificationPlan @('android/app/src/main/java/org/feiqlight/android/core/StoredOffers.java')
    Check ($offers.AndroidTests -contains 'org.feiqlight.android.core.WholeOfferCancelTest') '遗漏 Android 邀请恢复回归'
    $retry = Get-VerificationPlan @('android/app/src/main/java/org/feiqlight/android/OutgoingRetryStore.java')
    Check (!$retry.Unmapped.Count -and ($retry.AndroidTests -match 'p2BoundedRetryPagination')) '遗漏重试分页回归'
    $android = Get-VerificationPlan @('android/app/src/main/java/org/feiqlight/android/RejectionOutbox.java')
    Check (!$android.Unmapped.Count -and $android.AndroidTests.Count -eq 3) 'Android 拒收入口遗漏'
}
Case '共用终端和页面只选一次浏览器回归' {
    $plan = Get-VerificationPlan @('assets/tools/terminal.js', 'assets/tools/app.js', 'assets/tools/remote-input.js')
    Check ($plan.Browser.Count -eq 3 -and !$plan.WindowsSend.Count -and !$plan.AndroidTests.Count) '网页选择不准确'
    $guest = Get-VerificationPlan @('assets/tools/guest.css', 'assets/tools/guest.js', 'tests/guest-folder-browser.cjs')
    Check ($guest.GuestQueue -and $guest.GuestBrowser -and !$guest.Unmapped.Count -and
        ($guest.WindowsTransfer -join ',') -eq 'guest-text') '访客页面缺少队列或真实浏览器服务入口'
}
Case '连接状态与退出回归有登记入口，同一套筛选只执行一次' {
    $plan = Get-VerificationPlan @('src/LanService.cs', 'src/LanService.Transport.cs')
    Check ($plan.WindowsConnection.Count -eq 2 -and $plan.WindowsConnection -contains '退出' -and
        $plan.WindowsConnection -contains '慢刷新') '遗漏退出或慢刷新回归'
    $plan = Get-VerificationPlan @('src/Diagnostics.cs', 'src/LanService.RefreshTiming.cs')
    Check (!$plan.Unmapped.Count -and $plan.WindowsConnection -contains '慢刷新' -and
        $plan.WindowsUiSmoke -match '诊断：默认关闭') '刷新计时或诊断开关未选测'
    $plan = Get-VerificationPlan @('src/LanService.Transport.cs', 'tests/ConnectionStatusTests.cs',
        'tests/connection-status.ps1')
    Check ($plan.WindowsConnection.Count -eq 1 -and $plan.WindowsConnection -contains '*') '连接状态筛选未合并'
    Check (!$plan.Unmapped.Count -and !$plan.AndroidTests.Count) '连接状态入口未登记或误选 Android 测试'
}
Case 'Android 远控保留超时及正常输入，整类包含的方法不重复选' {
    $plan = Get-VerificationPlan @('android/app/src/main/java/org/feiqlight/android/RemoteInputService.java',
        'android/app/src/test/java/org/feiqlight/android/Recheck128Test.java')
    Check ($plan.AndroidTests.Count -eq 2) '同一测试类重复选择'
    Check ($plan.AndroidTests -contains 'org.feiqlight.android.RemoteInputDeadlineTest') '遗漏超时回归'
    Check (!$plan.WindowsReview.Count -and !$plan.Browser.Count) '远控服务修改误触发网页套件'
}
Case '扫码页面和方向声明登记预览及布局回归' {
    foreach ($file in @('android/app/src/main/AndroidManifest.xml',
        'android/app/src/main/java/org/feiqlight/android/QrScanActivity.java')) {
        $plan = Get-VerificationPlan @($file)
        Check (!$plan.Unmapped.Count -and $plan.AndroidTests -contains 'org.feiqlight.android.QrScanActivityTest') `
            '遗漏扫码矩阵、横向窗口或权限回归'
    }
}
Case '弹窗拆分和聊天异步验证入口均登记' {
    $plan = Get-VerificationPlan @('src/UpdateDialog.cs', 'src/UpdateDialog.Notes.cs',
        'tests/PerformanceExperienceTests.Update.cs', 'tests/ChatRegressionTests.Runner.cs',
        'tests/chat-regression.ps1')
    Check (!$plan.Unmapped.Count -and $plan.WindowsPerformance -contains 'U4') '遗漏更新弹窗验证'
    Check ($plan.WindowsChat.Count -eq 2 -and
        $plan.WindowsChat -contains '手动推送剪贴板期间退出程序不抛出 ObjectDisposedException' -and
        $plan.WindowsChat -contains '聊天区收起时连续收信与双图入队') '聊天退出或双图入队用例未登记或重复选择'
}
Case '设备夹具变化明确要求设备验证' {
    $plan = Get-VerificationPlan @('android/app/src/androidTest/java/org/feiqlight/android/OfflineChatInstrumentation.java')
    Check (!$plan.Unmapped.Count -and $plan.DeviceTests -contains 'offline-chat') '设备验证入口未登记'
    Check (!$plan.AndroidTests.Count) '用宿主测试冒充设备夹具验收'
}
Case '双端网络改动只安排一次真实互通，保留两端恢复测试' {
    $plan = Get-VerificationPlan @('src/LanService.Transport.cs',
        'android/app/src/main/java/org/feiqlight/android/core/LanConnectionPool.java')
    Check ($plan.Interop -and $plan.WindowsSend.Count -eq 1 -and $plan.AndroidTests.Count -eq 4) '双端覆盖遗漏'
    $shutdown = 'org.feiqlight.android.core.NetworkRecoveryTest.shutdownDuringUdpBindingReleasesPortsBeforeBackgroundCleanup'
    Check ($plan.AndroidTests -contains $shutdown) '遗漏绑定期间关闭监听的回归'
    Check ($plan.AndroidTests -contains 'org.feiqlight.android.core.ConnectionCleanupTest') '遗漏连接清理回归'
    Check ($plan.AndroidTests -contains 'org.feiqlight.android.SendPreparationRecoveryTest') '遗漏发送恢复回归'
    $route = 'org.feiqlight.android.core.NetworkRecoveryTest.rejectedRouteExhaustsPendingTextAttempts'
    Check ($plan.AndroidTests -contains $route) '遗漏拨号前路由拒绝的重试上限'
}
Case '只改 Android 选证实现也要验证 Conscrypt 和双端握手' {
    $plan = Get-VerificationPlan @('android/app/src/main/java/org/feiqlight/android/core/SecureIdentity.java')
    $test = 'org.feiqlight.android.SecureFeaturesTest.conscryptClientPresentsSelfSignedCertWhenServerSendsTrustedIssuers'
    Check ($plan.AndroidTests -contains $test) '遗漏 Conscrypt 客户端选证回归'
    $hasJvmTest = $plan.AndroidTests -contains 'org.feiqlight.android.core.ConnectionCleanupTest'
    Check ($plan.Interop -and $hasJvmTest) '遗漏双端互通或 JVM 选证'
}
Case 'Windows 版本文件触发当前版本与更新检查' {
    $plan = Get-VerificationPlan @('src/AssemblyInfo.cs')
    Check (!$plan.Unmapped.Count -and $plan.WindowsPerformance -contains 'U4') 'Windows 版本文件未登记更新检查'
}
Case '真实 Git 合并暂存、未暂存、新增与删除，不遗漏被工作区还原的暂存内容' {
    $repo = Join-Path $temporary 'git'
    New-Item -ItemType Directory -Path $repo | Out-Null
    & git -C $repo init -q
    if ($LASTEXITCODE) { throw '隔离 Git 仓库初始化失败' }
    foreach ($name in @('staged.cs', 'deleted.cs', 'working.cs')) {
        [IO.File]::WriteAllText("$repo/$name", 'original', [Text.UTF8Encoding]::new($false))
    }
    & git -C $repo add .
    & git -C $repo -c user.name=Verification -c user.email=verification@example.invalid commit -qm baseline
    if ($LASTEXITCODE) { throw '隔离 Git 基线失败' }
    [IO.File]::WriteAllText("$repo/staged.cs", 'staged', [Text.UTF8Encoding]::new($false))
    & git -C $repo add staged.cs
    [IO.File]::WriteAllText("$repo/staged.cs", 'original', [Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText("$repo/working.cs", 'changed', [Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText("$repo/new.cs", 'new', [Text.UTF8Encoding]::new($false))
    Remove-Item -LiteralPath "$repo/deleted.cs"
    $files = @(Get-VerificationChangedFiles $repo)
    Check (($files -join ',') -eq 'deleted.cs,new.cs,staged.cs,working.cs') 'Git 改动集合遗漏或重复'
}
Case '性能与日常体验新协作者和清理弹窗均登记双端定向入口' {
    $win = Get-VerificationPlan @('src/ChatForm.HistoryLoad.cs', 'src/HistoryCleanup.cs', 'src/HistoryCleanupDialog.cs',
        'src/TransferFailureFeedback.cs', 'src/TransferWindow.Batch.cs', 'src/ReceiveCoordinator.cs',
        'src/SettingsDialog.About.cs', 'src/UpdatePrompt.cs')
    Check (!$win.Unmapped.Count -and $win.WindowsPerformance.Count -ge 6) 'Windows P/U 入口漏登记'
    $and = Get-VerificationPlan @('android/app/src/main/java/org/feiqlight/android/HistoryCleanup.java',
        'android/app/src/main/java/org/feiqlight/android/HistoryCleanupUi.java',
        'android/app/src/main/java/org/feiqlight/android/HistoryQueryCoordinator.java',
        'android/app/src/main/java/org/feiqlight/android/TransferBatchActions.java',
        'android/app/src/main/java/org/feiqlight/android/TransferFailureFeedback.java',
        'android/app/src/main/java/org/feiqlight/android/ChatRow.java',
        'android/app/src/main/java/org/feiqlight/android/UpdateChecks.java',
        'android/app/src/main/java/org/feiqlight/android/UpdateUi.java')
    Check (!$and.Unmapped.Count -and $and.AndroidTests.Count -ge 4) 'Android P/U 入口漏登记'
}
Case '剪贴板授权与存储清理映射覆盖已确认回归' {
    $windows = Get-VerificationPlan @('src/LanService.Clipboard.cs', 'tests/UiSmokeTests.ClipboardHistory.cs',
        'tests/clipboard-sync.ps1', 'src/StorageProbe.cs', 'tests/SettingsCleanupTests.cs')
    $covered = !$windows.Unmapped.Count -and $windows.WindowsClipboard -and $windows.Interop
    Check ($covered -and $windows.WindowsTransfer -contains 'settings-cleanup') 'Windows 剪贴板或存储入口漏选'
    $android = Get-VerificationPlan @('android/app/src/main/java/org/feiqlight/android/ClipboardInbox.java',
        'android/app/src/main/java/org/feiqlight/android/ClipboardSync.java')
    $clipboardTest = 'org.feiqlight.android.ClipboardTextRetryTest'
    Check (!$android.Unmapped.Count -and $android.AndroidTests -contains $clipboardTest) 'Android 隐藏联系人授权回归漏选'
}
Case '新增附件条、配对存储与 Windows UI 脚本均登记真实回归入口' {
    $wheel = Get-VerificationPlan @('src/MouseWheelHoverRouter.cs', 'src/SmoothScrollView.cs')
    Check (!$wheel.Unmapped.Count -and $wheel.WindowsTransfer -contains 'scrollbar') '遗漏滚轮跨区路由回归'
    $stages = Get-VerificationPlan @('android/app/src/main/java/org/feiqlight/android/core/TransferStage.java')
    $active = 'org.feiqlight.android.TaskI18nTest.resumedVerificationStaysActiveUntilSave'
    Check (!$stages.Unmapped.Count -and $stages.AndroidTests -contains $active) '遗漏续传校验筛选回归'
    $page = Get-VerificationPlan @('android/app/src/main/java/org/feiqlight/android/TaskPageQuery.java')
    $receive = 'org.feiqlight.android.TransferFeatureTest.taskButtonsReceivePauseCancelRejectOpenAndReReceive'
    Check ($page.AndroidTests -contains $receive) '遗漏接收保存后立即打开文件的回归'
    $language = Get-VerificationPlan @('assets/i18n/en.txt')
    Check ($language.WindowsUiSmoke -contains '设置标签页：独立内容、跨页保留、错误定位及保存取消') '遗漏英文词表实际加载'
    $strip = Get-VerificationPlan @('src/AttachmentQueueStrip.cs', 'src/AttachmentQueueStrip.Thumbnails.cs', 'tests/ui-smoke.ps1')
    Check (!$strip.Unmapped.Count -and $strip.WindowsUiSmoke.Count -eq 1 -and
        $strip.WindowsSend -contains '草稿混合预览' -and $strip.PlanCheck) '附件条或 UI 烟测入口漏登记'
    $smoke = Get-VerificationPlan @('src/AttachmentQueueStrip.cs', 'tests/UiSmokeTests.cs')
    Check (!$smoke.Unmapped.Count -and ($smoke.WindowsUiSmoke -join ',') -eq '*') 'UI 烟测整套筛选未合并'
    $pairings = Get-VerificationPlan @('src/ToolsPairings.cs')
    Check (!$pairings.Unmapped.Count -and $pairings.WindowsShare -and
        $pairings.WindowsTools -contains '移除过期远控') 'ToolsPairings 入口漏登记'
    $uiScripts = Get-VerificationPlan @('tests/GuestTextTests.cs', 'tests/UiInteractionTests.cs',
        'tests/SharingUiTests.cs', 'src/ToolsWindow.Layout.cs', 'tests/GroupBWindowTests.cs')
    Check (!$uiScripts.Unmapped.Count -and $uiScripts.WindowsTransfer -contains 'guest-text' -and
        $uiScripts.WindowsUiInteraction -and $uiScripts.WindowsSharingUi -and
        $uiScripts.WindowsGroupBUi) 'Windows UI 回归脚本入口漏登记'
}
Write-Output "RESULT passed=$passed failed=0"
