#requires -Version 7.0
param(
    [ValidateSet('Changed','Fast','Full','Release')][string]$Mode = 'Fast',
    [string]$BaseRef = 'HEAD',
    [switch]$PlanOnly
)
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
. "$root/tools/windows-package.ps1"
. "$root/tools/verification-plan.ps1"
if ($PlanOnly -and $Mode -ne 'Changed') { throw '-PlanOnly 仅用于 Changed 模式' }
$plan = $null
if ($Mode -eq 'Changed') {
    $plan = Get-VerificationPlan (Get-VerificationChangedFiles $root $BaseRef)
    if ($PlanOnly) {
        $plan | ConvertTo-Json -Depth 5
        if ($plan.Unmapped.Count) { exit 2 }
        exit 0
    }
}
$id=[Guid]::NewGuid().ToString('N').Substring(0,6)
$tmpBase=[IO.Path]::GetFullPath("$root/build/tmp")
$work=Join-Path $tmpBase "v$id"
$android=Join-Path $tmpBase "a$id"
$packages=Join-Path $tmpBase "packages-$id"
$report=Join-Path $root ('build/verify/'+(Get-Date -Format 'yyyyMMdd-HHmmss')+"-$Mode-$id")
New-Item -ItemType Directory -Path $work,$report | Out-Null
$owned=@($work)
$env:TEMP=$work;$env:TMP=$work;$env:TMPDIR=$work;$env:JAVA_TOOL_OPTIONS='-Djava.io.tmpdir="'+$work+'"'
$results=[Collections.Generic.List[object]]::new()
$pwsh=(Get-Process -Id $PID).Path
$desktop=$IsWindows -and [Environment]::UserInteractive -and (Get-Process -Id $PID).SessionId -ne 0
$compiler=if($IsWindows){Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319/csc.exe'}else{''}
$jdk=if($env:JAVA_HOME){$env:JAVA_HOME}else{'C:/Program Files/Java/jdk-17'}
$noCompiler=if(!$compiler -or !(Test-Path -LiteralPath $compiler)){'缺少 Windows .NET Framework 编译器'}
$noJava=if(!(Test-Path -LiteralPath "$jdk/bin/javac.exe")){'缺少 JDK 17 或更高版本'}
$noDesktop=if(!$desktop){'缺少交互式 Windows 桌面'}

function Add-Result($name, $state, $detail, $log, $command) {
    $results.Add([pscustomobject]@{check=$name; status=$state; detail=$detail; log=$log; command=$command})
    Write-Host "$state $name $detail"
}
function Invoke-Check($name, $program, [string[]]$arguments, $blocked) {
    $log = Join-Path $report "$name.log"
    $command = @($program) + $arguments
    if ($blocked) {
        Add-Result $name 'BLOCKED' $blocked $null $command
        return
    }
    $watch = [Diagnostics.Stopwatch]::StartNew()
    try {
        & $program @arguments 2>&1 | Tee-Object -FilePath $log | Out-Host
        $code = $LASTEXITCODE
        if ($code -eq 0) { Add-Result $name 'PASS' '' $log $command }
        elseif (Select-String -LiteralPath $log -Pattern 'BLOCKED:' -Quiet) {
            Add-Result $name 'BLOCKED' "退出码 $code，见日志中的 BLOCKED 原因" $log $command
        } else { Add-Result $name 'FAIL' "退出码 $code" $log $command }
    } catch { Add-Result $name 'FAIL' $_.Exception.Message $log $command }
    finally {
        $results[$results.Count - 1] | Add-Member -NotePropertyName elapsedSeconds -NotePropertyValue (
            [Math]::Round($watch.Elapsed.TotalSeconds, 2))
    }
}
function Invoke-Script($name,$file,[string[]]$options,$blocked){
    Invoke-Check $name $pwsh (@('-NoProfile','-File',"$root/$file")+$options) $blocked
}

function Invoke-GuestBrowser([string]$server) {
    $env:FQ_GUEST_TEST_EXE = $server
    $env:FQ_BROWSER_TEMP = "$work/browser"
    $env:FQ_VALIDATION_DIR = "$report/browser"
    $browserReason = $null
    if (!(Test-Path -LiteralPath $server)) { $browserReason = '缺少本轮访客测试入口' }
    elseif (!(Get-Command node -ErrorAction SilentlyContinue)) { $browserReason = '缺少 Node.js' }
    else {
        $browserPath = & node -p "process.env.EDGE_PATH || require('playwright').chromium.executablePath()" 2>$null
        if ($LASTEXITCODE -ne 0 -or !$browserPath -or !(Test-Path -LiteralPath $browserPath)) {
            $browserReason = '缺少已有 Playwright 或 Chromium/Edge；未下载浏览器'
        }
    }
    Invoke-Check 'guest-browser' 'node' @("$root/tests/guest-folder-browser.cjs") $browserReason
}

function Invoke-SelectedRegressions($selection) {
    if ($selection.WindowsClipboard) {
        Invoke-Script 'clipboard-sync' 'tests/clipboard-sync.ps1' @(
            '-TemporaryDirectory', "$work/clipboard", '-OutputDirectory', "$report/clipboard"
        ) ($noCompiler ?? $noDesktop)
    }
    if ($selection.WindowsUiSmoke.Count) {
        $smokeOptions = @('-TemporaryDirectory', "$work/ui-smoke", '-OutputDirectory', "$report/ui-smoke")
        if ($selection.WindowsUiSmoke -notcontains '*') {
            $smokeOptions += @('-TestFilter', ($selection.WindowsUiSmoke -join '|'))
        }
        Invoke-Script 'ui-smoke' 'tests/ui-smoke.ps1' $smokeOptions ($noCompiler ?? $noDesktop)
    }
    if ($selection.WindowsUiInteraction) {
        Invoke-Script 'ui-interaction' 'tests/ui-interaction.ps1' @(
            '-TemporaryDirectory', "$work/ui-interaction", '-OutputDirectory', "$report/ui-interaction"
        ) ($noCompiler ?? $noDesktop)
    }
    if ($selection.WindowsSharingUi) {
        Invoke-Script 'sharing-ui' 'tests/sharing-ui.ps1' @(
            '-TemporaryDirectory', "$work/sharing-ui", '-OutputDirectory', "$report/sharing-ui"
        ) ($noCompiler ?? $noDesktop)
    }
    if ($selection.WindowsGroupBUi) {
        Invoke-Script 'group-b-ui' 'tests/group-b-ui.ps1' @(
            '-TemporaryDirectory', "$work/group-b-ui"
        ) ($noCompiler ?? $noDesktop)
    }
    if ($selection.WindowsGuest) {
        Invoke-Script 'guest-lifetime' 'tests/protocol-guest.ps1' @(
            '-TemporaryDirectory', "$work/p", '-OutputDirectory', "$report/protocol"
        ) ($noCompiler ?? $noDesktop)
    } elseif ($selection.ProtocolVectors) {
        Invoke-Script 'protocol-vectors' 'tests/protocol-guest.ps1' @(
            '-VectorsOnly', '-TemporaryDirectory', "$work/p", '-OutputDirectory', "$report/protocol"
        ) $noCompiler
    }
    if ($selection.WindowsMedia) {
        Invoke-Script 'media-preview' 'tests/media-preview.ps1' @(
            '-TemporaryDirectory', "$work/media", '-OutputDirectory', "$report/media"
        ) ($noCompiler ?? $noDesktop)
    }
    if ($selection.WindowsFileSync) {
        Invoke-Script 'windows-file-sync' 'tests/small-file-transfer.ps1' @(
            '-Case', 'sync', '-WindowsOnly', '-TemporaryDirectory', "$work/fs"
        ) $noCompiler
        Invoke-Script 'windows-file-phase2' 'tests/small-file-transfer.ps1' @(
            '-Case', 'phase2', '-WindowsOnly', '-TemporaryDirectory', "$work/fs-phase2"
        ) $noCompiler
    }
    if ($selection.WindowsWholeOfferCancel) {
        Invoke-Script 'whole-offer-cancel' 'tests/whole-offer-cancel.ps1' @(
            '-TemporaryDirectory', "$work/whole-offer-cancel"
        ) $noCompiler
    }
    foreach ($case in $selection.WindowsTransfer) {
        Invoke-Script $case 'tests/transfer-features.ps1' @(
            '-Case', $case, '-TemporaryDirectory', "$work/t", '-OutputDirectory', "$report/$case"
        ) ($noCompiler ?? $noDesktop)
    }
    $chatIndex = 0
    foreach ($case in $selection.WindowsChat) {
        $chatIndex++
        $name = "windows-chat-$chatIndex"
        $options = @('-TemporaryDirectory', "$work/$name", '-ValidationDirectory', "$report/$name")
        if ($case -ne '*') { $options += @('-Case', $case) }
        Invoke-Script $name 'tests/chat-regression.ps1' $options ($noCompiler ?? $noDesktop)
    }
    foreach ($entry in @(
        @('WindowsReview', 'review128', 'TestFilter'),
        @('WindowsRecheck', 'recheck128', 'Case'),
        @('WindowsSend', 'send-preparation-recovery', 'TestFilter'),
        @('WindowsConnection', 'connection-status', 'TestFilter'),
        @('WindowsPerformance', 'performance-experience', 'TestFilter')
    )) {
        $filters = @($selection.($entry[0]) | Where-Object { $_ })
        if (!$filters.Count) { continue }
        $name = $entry[1]
        $options = @('-TemporaryDirectory', "$work/$name")
        if ($name -ne 'review128') { $options += @('-OutputDirectory', "$report/$name") }
        if ($filters -notcontains '*') {
            $options += '-' + $entry[2]
            $options += $filters -join '|'
        }
        Invoke-Script $name "tests/$name.ps1" $options ($noCompiler ?? $noDesktop)
    }
    $toolsFilters = @($selection.WindowsTools | Where-Object { $_ })
    if ($selection.WindowsShare) { $toolsFilters += @('6 位数字连接码', '多目录：追加', '远控重连仍需', '源变化即时断流') }
    if ($toolsFilters.Count) {
        Invoke-Script 'shared-reconnect' 'tests/shared-remote.ps1' @(
            '-TestFilter', ($toolsFilters -join '|'), '-TemporaryDirectory', "$work/share"
        ) $noCompiler
    }
    if ($selection.DesktopInput) {
        $desktopOptions = @('-Desktop', '-TemporaryDirectory', "$work/desktop")
        Invoke-Script 'desktop-input' 'tests/shared-remote.ps1' $desktopOptions ($noCompiler ?? $noDesktop)
    }
    if ($selection.AndroidTests.Count) {
        Invoke-Script 'android-targeted' 'tests/android-targeted.ps1' @(
            '-TestFilter', ($selection.AndroidTests -join '|'),
            '-TemporaryDirectory', "$work/a", '-OutputDirectory', "$report/android-targeted"
        ) $noJava
    }
    if ($selection.GuestQueue) {
        $missingNode = if (!(Get-Command node -ErrorAction SilentlyContinue)) { '缺少 Node.js' }
        Invoke-Check 'guest-queue' 'node' @("$root/tests/guest-queue.cjs") $missingNode
    }
    foreach ($deviceCase in $selection.DeviceTests) {
        Add-Result "android-device-$deviceCase" 'BLOCKED' (
            '需要已授权的隔离 Android 设备；按 docs/开发与验证.md 的设备验证入口执行并保存结果') $null
    }
    if ($selection.GuestBrowser) {
        Invoke-GuestBrowser "$work/t/TransferFeatureTests.exe"
    }
    if ($selection.Browser.Count) {
        $browserReason = $null
        if (!(Get-Command node -ErrorAction SilentlyContinue)) { $browserReason = '缺少 Node.js' }
        else {
            $browserPath = & node -p "process.env.EDGE_PATH || require('playwright').chromium.executablePath()" 2>$null
            if ($LASTEXITCODE -ne 0 -or !$browserPath -or !(Test-Path -LiteralPath $browserPath)) {
                $browserReason = '缺少已有 Playwright 或浏览器；可设置 NODE_PATH、EDGE_PATH 后重试'
            }
        }
        $env:FQ_BROWSER_TEMP = "$work/browser-regression"
        $env:FQ_VALIDATION_DIR = "$report/browser-regression"
        Invoke-Check 'browser-regression' 'node' @(
            "$root/tests/review128-browser.cjs", ($selection.Browser -join ',')
        ) $browserReason
    }
    if ($selection.PlanCheck) {
        Invoke-Script 'verification-plan' 'tests/verification-plan.ps1' @('-TemporaryDirectory', "$work/plan") $null
    }
}

Push-Location -LiteralPath $root
try {
    if ($Mode -eq 'Changed') {
        $plan | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath "$report/plan.json" -Encoding utf8NoBOM
        if ($plan.Unmapped.Count) {
            Add-Result 'unmapped-changes' 'BLOCKED' (
                '以下改动尚未登记验证入口，请按工程文档选测并补充映射：' + ($plan.Unmapped -join ', ')) $null
        }
        Invoke-SelectedRegressions $plan
        if ($plan.Interop) {
            Invoke-Script 'interop-tls' 'tests/android-interop.ps1' @(
                '-TemporaryDirectory', "$work/i", '-OutputDirectory', "$report/interop"
            ) ($noCompiler ?? $noJava)
        }
        if (!$results.Count) {
            Add-Result 'change-scope' 'NOT_REQUIRED' '无代码改动；未执行程序测试，文档仍需核对链接和命令' $null
        }
    } else {
    $options=@('-TemporaryDirectory',"$work/p",'-OutputDirectory',"$report/protocol")
    if($Mode -eq 'Fast'){$options+='-VectorsOnly'}
    Invoke-Script 'protocol' 'tests/protocol-guest.ps1' $options ($noCompiler ?? $(if($Mode -ne 'Fast'){$noDesktop}))
    Invoke-Script 'interop-tls' 'tests/android-interop.ps1' @('-TemporaryDirectory',"$work/i",'-OutputDirectory',"$work/i") ($noCompiler ?? $noJava)
    if($Mode -ne 'Fast'){
        New-Item -ItemType Directory -Path $packages,$android | Out-Null
        $owned+=$android
        Invoke-Script 'windows-build' 'build.ps1' @('-Test','-TemporaryDirectory',"$work/w",'-OutputDirectory',$packages) ($noCompiler ?? $noDesktop)
        $noAndroid=$noJava
        if(!$noAndroid -and !$env:ANDROID_HOME -and !(Test-Path -LiteralPath "$root/android/local.properties")){$noAndroid='未配置 Android SDK'}
        if(!$noAndroid -and !(Test-Path -LiteralPath "$root/build/maven-repo")){$noAndroid='缺少本地 Robolectric 依赖缓存'}
        Invoke-Script 'android-build' 'build-android.ps1' @('-Test','-Isolated','-Offline','-TemporaryDirectory',$android,'-OutputDirectory',$packages,'-TestOutputDirectory',"$report/android") $noAndroid
        if(Test-Path -LiteralPath "$android/b/test-results/testDebugUnitTest"){Copy-Item -LiteralPath "$android/b/test-results/testDebugUnitTest" -Destination "$report/junit" -Recurse}
        if(Test-Path -LiteralPath "$android/b/reports"){Copy-Item -LiteralPath "$android/b/reports" -Destination "$report/android-reports" -Recurse}
        Invoke-Script 'security-contracts' 'tests/security-audit.ps1' @('-ContractsOnly','-TemporaryDirectory',"$work/security",'-OutputDirectory',"$work/security/data") ($noCompiler ?? $noJava)
        foreach($entry in @('partial-interop','reverse-interop')){Invoke-Script $entry "tests/$entry.ps1" @('-TemporaryDirectory',"$work/$entry") ($noCompiler ?? $noJava)}
        Invoke-Script 'secure-upgrade' 'tests/secure-upgrade.ps1' @('-TemporaryDirectory',"$work/su") ($noCompiler ?? $noJava)
        foreach($entry in @('connection-status','transfer-features')){Invoke-Script $entry "tests/$entry.ps1" @('-TemporaryDirectory',"$work/$entry",'-OutputDirectory',"$report/$entry") ($noCompiler ?? $noDesktop)}
        Invoke-Script 'commit-audit' 'tests/commit-audit.ps1' @('-TemporaryDirectory',"$work/ca") ($noCompiler ?? $noDesktop)
        # Android 已在 testDebugUnitTest 中覆盖这些类，只补默认入口遗漏的 Windows 和网页回归。
        Invoke-SelectedRegressions ([pscustomobject]@{
            WindowsReview = @('*'); WindowsRecheck = @('*'); WindowsSend = @('*')
            AndroidTests = @(); Browser = @('interaction', 'terminal-errors', 'terminal-lifecycle')
            PlanCheck = $true
        })
    }
    if($Mode -eq 'Release'){
        if(!(Get-WindowsPackage -Directory (Join-Path $root 'dist')) -or !@(Get-ChildItem -LiteralPath "$root/dist" -Filter '*.apk' -File -ErrorAction SilentlyContinue).Count){
            Add-Result 'upgrade-baseline' 'BLOCKED' '缺少旧交付包，不能确认覆盖升级' $null
        }
        $windowsPackage=Get-WindowsPackage -Directory $packages;$exe=if($windowsPackage){$windowsPackage.Path}else{$null};$apk=@(Get-ChildItem -LiteralPath $packages -Filter '*.apk' -File)
        if(!$exe -or $apk.Count -ne 1){Add-Result 'candidate-digests' 'BLOCKED' '未取得本轮双端候选包' $null}
        else{
            $manifest=Join-Path $report 'sha256.txt'
            Get-FileHash -LiteralPath $exe,$apk[0].FullName | ForEach-Object {"$($_.Hash)  $([IO.Path]::GetFileName($_.Path))"} | Set-Content -LiteralPath $manifest -Encoding utf8NoBOM
            Add-Result 'candidate-digests' 'PASS' '仅核对候选包，不发布' $manifest
        }
        Invoke-GuestBrowser "$work/transfer-features/TransferFeatureTests.exe"
    }
    }
} catch {
    Add-Result 'verification-runner' 'FAIL' $_.Exception.Message $null
} finally {
    Pop-Location
    $summary=[ordered]@{
        mode=$Mode; baseRef=if($Mode -eq 'Changed'){$BaseRef}; plan=$plan; results=@($results)
        candidateDirectory=if($Mode -in @('Full','Release')){$packages}
        manual=@('独立主动安全审计（未计入协议契约结果）','Android 物理设备验收')
    }
    $summary | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath "$report/summary.json" -Encoding utf8NoBOM
    Write-Host "验证汇总：$report/summary.json"
    foreach($directory in $owned){
        $actual=(Get-Item -LiteralPath $directory).FullName
        if ([IO.Path]::GetDirectoryName($actual) -ne $tmpBase -or
            [IO.Path]::GetFileName($actual) -notin @("v$id", "a$id") -or
            ((Get-Item -LiteralPath $actual).Attributes -band [IO.FileAttributes]::ReparsePoint)) {
            throw "拒绝清理意外目录：$actual"
        }
        $occupants = @(Get-CimInstance Win32_Process | Where-Object {
            $_.ExecutablePath -and $_.ExecutablePath.StartsWith($actual + '\', [StringComparison]::OrdinalIgnoreCase)
        })
        if ($occupants.Count) {
            Write-Warning "保留仍有本轮进程占用的临时目录：$actual；PID=$($occupants.ProcessId -join ',')"
            continue
        }
        Write-Host "已核对本轮用途、绝对路径和进程，移入回收站：$actual"
        try {
            [Microsoft.VisualBasic.FileIO.FileSystem]::DeleteDirectory($actual,
                [Microsoft.VisualBasic.FileIO.UIOption]::OnlyErrorDialogs,
                [Microsoft.VisualBasic.FileIO.RecycleOption]::SendToRecycleBin,
                [Microsoft.VisualBasic.FileIO.UICancelOption]::ThrowException)
        } catch { Write-Warning "清理未完成，保留 ${actual}：$($_.Exception.Message)" }
    }
}
if($results.status -contains 'FAIL'){exit 1};if($results.status -contains 'BLOCKED'){exit 2};exit 0
