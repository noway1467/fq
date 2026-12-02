#requires -Version 7.4
param(
    [string]$ApkPath,
    [string]$Serial,
    [ValidateSet('install','remote-capture','transfer-3x','qr-scan','background')]
    [string]$Scenario='install',
    [string]$OutputDir
)
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
. "$PSScriptRoot/build-output.ps1"
. "$PSScriptRoot/android-package.ps1"
$build=Resolve-BuildDirectory (Join-Path $root 'build')
if(!$OutputDir){$OutputDir=Join-Path $build ('device-verify-'+(Get-Date -Format 'yyyyMMdd-HHmmss-fff'))}
$output=Resolve-BuildDirectory $OutputDir
if(!$output.StartsWith($build+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){
    throw '输出目录必须在本项目 build/ 内。'
}
if(Test-Path -LiteralPath $output){throw '本次取证需要一个新的输出目录，请保留已有记录。'}
$sdk=$env:ANDROID_HOME
if(!$sdk -and (Test-Path -LiteralPath "$root/android/local.properties")){
    $line=Get-Content -LiteralPath "$root/android/local.properties" | Where-Object {$_ -match '^sdk\.dir='} | Select-Object -First 1
    if($line){$sdk=$line.Substring(8).Replace('\:',':').Replace('\\','\')}
}
$adb=if($sdk -and (Test-Path -LiteralPath "$sdk/platform-tools/adb.exe")){"$sdk/platform-tools/adb.exe"}
else{(Get-Command adb -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1).Source}
if(!$adb){Write-Output 'BLOCKED: 未检测到可用 adb 设备（未找到 SDK platform-tools/adb）。';exit 2}

function Invoke-Device([string[]]$Arguments) {
    $result=& $adb -s $Serial @Arguments
    if($LASTEXITCODE){throw ('adb 操作失败 '+(($Arguments | Select-Object -First 2) -join ' '))}
    return $result
}
function Confirm-Observed([string]$Prompt) {
    if((Read-Host "$Prompt 完成并核实后输入 YES") -cne 'YES'){throw '人工验收未确认，场景未通过。'}
}
function New-AdbProcess([string[]]$Arguments) {
    $start=[Diagnostics.ProcessStartInfo]::new($adb)
    $start.UseShellExecute=$false
    $start.CreateNoWindow=$true
    $start.RedirectStandardOutput=$true
    foreach($value in (@('-s',$Serial)+$Arguments)){$start.ArgumentList.Add($value)}
    return [Diagnostics.Process]::Start($start)
}
function Get-DeviceStats([string]$Stage) {
    $memory=Invoke-Device @('shell','dumpsys','meminfo',$package)
    $memory | Set-Content -LiteralPath "$output/memory-$Stage.txt" -Encoding utf8NoBOM
    $frames=Invoke-Device @('shell','dumpsys','gfxinfo',$package,'framestats')
    $frames | Set-Content -LiteralPath "$output/frames-$Stage.txt" -Encoding utf8NoBOM
    # logcat 和流量证据只保留测试应用的记录。
    $traffic=@(Invoke-Device @('shell','dumpsys','netstats','detail') | Select-String -Pattern "(?<!\w)uid=$appUid(?!\d)" | ForEach-Object Line)
    if(!$traffic.Count){$traffic=@('设备未提供该 UID 的流量明细。')}
    $traffic | Set-Content -LiteralPath "$output/traffic-$Stage.txt" -Encoding utf8NoBOM
}

$devices=& $adb devices
if($LASTEXITCODE){throw 'adb 无法枚举设备。'}
$online=@($devices | ForEach-Object {if($_ -match '^(\S+)\s+device\s*$'){ $Matches[1] }} |
    Where-Object {$_ -notlike 'emulator-*' -and (!$Serial -or $_ -ceq $Serial)})
$phones=@(foreach($id in $online){
    $qemu=& $adb -s $id shell getprop ro.kernel.qemu
    if($LASTEXITCODE){throw '无法识别已连接设备。'}
    $bootQemu=& $adb -s $id shell getprop ro.boot.qemu
    if($LASTEXITCODE){throw '无法读取设备启动属性。'}
    if($qemu -notcontains '1' -and $bootQemu -notcontains '1'){$id}
})
if(!$phones.Count){Write-Output 'BLOCKED: 未检测到可用 adb 设备';exit 2}
if($phones.Count -gt 1){Write-Output 'BLOCKED: 已连接多部手机，请用 -Serial 选定一部测试机。';exit 2}
$Serial=$phones[0]
$package='org.feiqlight.android'
$model=(Invoke-Device @('shell','getprop','ro.product.model')) -join ''
$api=(Invoke-Device @('shell','getprop','ro.build.version.sdk')) -join ''
$hint=@{
    'install'='请打开飞Q，在测试会话中核对历史与设置。'
    'remote-capture'='请打开手机被控，自行确认系统录屏与无障碍授权，并在测试对端检查打字、滑动、旋转后的画面。'
    'transfer-3x'='请在测试会话接收三份独立文件，检查同时活动的任务数、每份文件的最终位置和内容。'
    'qr-scan'='请从飞Q的扫码入口自行授权相机，用明暗主题各扫一次测试对端，并检查双方配对结果。'
    'background'='请手动退后台、锁屏、解锁并返回，核对连接与通知的实际表现。'
}
if($Scenario -eq 'install' -and !$ApkPath){throw 'install 场景需要 -ApkPath 指定候选 APK。'}
if($ApkPath -and (!$sdk -or !(Test-Path -LiteralPath $ApkPath -PathType Leaf))){throw '覆盖安装需要有效的 APK 文件及含 Build Tools 35.0.0 的 Android SDK。'}
Confirm-Observed "设备为 $model（API $api），请确认这是只含合成资料的验收机，屏幕与日志可留档。"
$scratch=Join-Path "$build/tmp" ('dv-'+[guid]::NewGuid().ToString('N').Substring(0,8))
[IO.Directory]::CreateDirectory($scratch) | Out-Null
[IO.Directory]::CreateDirectory($output) | Out-Null
$oldTemp=$env:TEMP
$oldTmp=$env:TMP
$oldTmpDir=$env:TMPDIR
$oldJavaOptions=$env:JAVA_TOOL_OPTIONS
$env:TEMP=$scratch
$env:TMP=$scratch
$env:TMPDIR=$scratch
$env:JAVA_TOOL_OPTIONS+=' -Djava.io.tmpdir="'+$scratch+'"'
$record=[ordered]@{scenario=$Scenario;model=$model;api=$api;started=(Get-Date).ToString('o');outcome='待核实';history='未涉及覆盖安装'}
$logProcess=$null
$logStream=$null
$logCopy=$null
try {
    if($ApkPath){
        $candidate=Get-AndroidPackageInfo -Apk $ApkPath -SdkRoot $sdk
        Assert-AndroidUpgrade $null $candidate
        $oldPaths=@(Invoke-Device @('shell','pm','list','packages',$package))
        $upgrade=$oldPaths -contains ('package:'+$package)
        if($upgrade){
            $base=@(Invoke-Device @('shell','pm','path',$package) | Where-Object {$_ -match '^package:/.*?/base\.apk$'})
            if($base.Count -ne 1){throw '无法唯一识别设备上已安装的 base.apk。'}
            $installed=Join-Path $scratch 'installed.apk'
            Invoke-Device @('pull',$base[0].Substring(8),$installed) | Out-Null
            Assert-AndroidUpgrade (Get-AndroidPackageInfo -Apk $installed -SdkRoot $sdk) $candidate
            Confirm-Observed '请在旧版测试会话建立一条可辨识的合成标记，并记住它及一项已有设置。'
        }
        $installedResult=Invoke-Device @('install','-r',(Get-Item -LiteralPath $ApkPath).FullName)
        if($installedResult -notcontains 'Success'){throw 'adb 未报告安装成功。'}
        $pkg=Invoke-Device @('shell','dumpsys','package',$package)
        if(!($pkg -match ('\bversionCode='+$candidate.VersionCode+'\b')) -or !($pkg -match ('\bversionName='+[regex]::Escape($candidate.VersionName)+'\s*$'))){throw '安装后的版本与候选 APK 不一致。'}
        $record.version=$candidate.VersionName
        $record.versionCode=$candidate.VersionCode
        $record.apkSha256=(Get-FileHash -LiteralPath $ApkPath).Hash
        $record.history=if($upgrade){'等待人工核对旧标记'}else{'首次安装，设备上没有升级基线'}
    }
    $listed=(Invoke-Device @('shell','pm','list','packages','-U',$package)) -join ' '
    if($listed -notmatch ('package:'+ [regex]::Escape($package)+'\s+uid:(\d+)')){throw '未找到测试应用的 UID。'}
    $appUid=$Matches[1]
    $stamp=(Invoke-Device @('shell','date','+%m-%d_%H:%M:%S.000')) -replace '_',' '
    # 从本场景起点收集该 UID 输出；清系统 logcat 会抹掉同机其他应用的记录。
    $logProcess=New-AdbProcess @('logcat','--uid',$appUid,'-v','threadtime','-T',"$stamp")
    $logStream=[IO.File]::Create("$output/logcat.txt")
    $logCopy=$logProcess.StandardOutput.BaseStream.CopyToAsync($logStream)
    $activity=Invoke-Device @('shell','am','start','-W','-n',"$package/.MainActivity")
    if(($activity -join ' ') -notmatch 'Status:\s*ok'){throw '飞Q主界面未成功启动。'}
    if($ApkPath -and $upgrade){
        Confirm-Observed '请打开原测试会话，核对刚才的标记及原设置都保留。'
        $record.history='人工核实覆盖安装前后的测试标记与设置'
    }
    Get-DeviceStats 'before'
    Confirm-Observed $hint[$Scenario]
    Get-DeviceStats 'after'
    $png=[IO.File]::Create("$output/screen.png")
    try {
        $shot=New-AdbProcess @('exec-out','screencap','-p')
        try{$shot.StandardOutput.BaseStream.CopyTo($png);$shot.WaitForExit();if($shot.ExitCode -or $png.Length -lt 24){throw '截图采集失败。'}}
        finally{$shot.Dispose()}
    } finally {$png.Dispose()}
    if($logProcess.HasExited){throw 'logcat 已提前结束，请核查设备的日志权限或连接。'}
    $record.outcome='已完成人工核对与采证'
} catch {
    $record.outcome='失败或未完成'
    throw
} finally {
    try {
        if($logProcess){if(!$logProcess.HasExited){$logProcess.Kill()};$logProcess.WaitForExit()}
        if($logCopy){$logCopy.GetAwaiter().GetResult()}
    } finally {
        if($logStream){$logStream.Dispose()}
        if($logProcess){$logProcess.Dispose()}
        $env:TEMP=$oldTemp
        $env:TMP=$oldTmp
        $env:TMPDIR=$oldTmpDir
        $env:JAVA_TOOL_OPTIONS=$oldJavaOptions
        $record.finished=(Get-Date).ToString('o')
        $record | ConvertTo-Json | Set-Content -LiteralPath "$output/result.json" -Encoding utf8NoBOM
        if(Test-Path -LiteralPath "$scratch/installed.apk"){Remove-Item -LiteralPath "$scratch/installed.apk"}
        Remove-Item -LiteralPath $scratch
    }
}
Write-Output ("已保存验收证据 "+$output)
