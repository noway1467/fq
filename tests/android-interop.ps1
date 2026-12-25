param([string]$JavaHome = $env:JAVA_HOME, [switch]$LargeFiles, [switch]$Secure, [string]$TemporaryDirectory, [string]$OutputDirectory)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$workspaceTemp=if($TemporaryDirectory){[IO.Path]::GetFullPath($TemporaryDirectory)}else{Join-Path $root 'build\tmp'}
if($TemporaryDirectory -and !$workspaceTemp.StartsWith([IO.Path]::GetFullPath((Join-Path $root 'build/tmp')).TrimEnd('\','/')+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){throw '临时目录必须位于项目 build/tmp 内'}
New-Item -ItemType Directory -Force -Path $workspaceTemp | Out-Null
$env:TEMP=$workspaceTemp;$env:TMP=$workspaceTemp;$env:TMPDIR=$workspaceTemp
$env:JAVA_TOOL_OPTIONS='-Djava.io.tmpdir="'+$workspaceTemp+'"'
if (!$JavaHome) { $JavaHome = 'C:\Program Files\Java\jdk-17' }
$javac = Join-Path $JavaHome 'bin\javac.exe'
$java = Join-Path $JavaHome 'bin\java.exe'
if (!(Test-Path -LiteralPath $javac)) { throw '请使用 -JavaHome 指定 JDK 17 或更高版本。' }
$out = Join-Path $workspaceTemp 'bin'
$logs = if($OutputDirectory){[IO.Path]::GetFullPath($OutputDirectory)}else{Join-Path $root 'build\android-interop'}
if(!$out.StartsWith([IO.Path]::GetFullPath((Join-Path $root 'build')).TrimEnd('\','/')+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){throw '测试输出必须位于项目 build 内'}
if(!$logs.StartsWith([IO.Path]::GetFullPath((Join-Path $root 'build')).TrimEnd('\','/')+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){throw '测试日志必须位于项目 build 内'}
New-Item -ItemType Directory -Force -Path $out | Out-Null
New-Item -ItemType Directory -Force -Path $logs | Out-Null
$core = @(Get-ChildItem -LiteralPath "$root\android\app\src\main\java\org\feiqlight\android\core" -Filter '*.java' | ForEach-Object FullName)
& $javac -encoding UTF-8 -sourcepath "$root/android/app/src/main/java" -d $out @core "$PSScriptRoot\AndroidInterop.java"
if ($LASTEXITCODE -ne 0) { throw '安卓通信核心编译失败' }
$csc = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
$service = @(Get-ChildItem -LiteralPath "$root/src" -Filter 'LanService*.cs' -File | ForEach-Object FullName)
$service+=@((Join-Path $root 'src\HistoryBackup.cs'),(Join-Path $root 'src\HistoryStorage.cs'))
$core = @('Protocol.cs','Models.cs','ChatRecord.cs','LocalStore.cs','LocalStore.History.cs',
    'LocalStore.AttachmentIndex.cs','LocalStore.ReceivedRecovery.cs','LocalStore.Rejections.cs','FileStamp.cs','StorageProbe.cs',
    'IncomingCancellationStore.cs','HistoryCompaction.cs',
    'MessageText.cs','RequestInput.cs','PairingCode.cs','SecureIdentity.cs','LanNetwork.cs','SendBatch.cs') |
    ForEach-Object { Join-Path "$root/src" $_ }
& $csc /nologo /utf8output /target:exe /r:System.dll /r:System.Core.dll /r:System.Drawing.dll /r:System.Web.Extensions.dll `
    "/out:$out\InteropHost.exe" @core @service "$PSScriptRoot\AndroidInterop.cs"
if ($LASTEXITCODE -ne 0) { throw '桌面互通测试入口编译失败' }
# 为 .NET Framework 导入历史时生成的子目录和长文件名留出路径长度。
$dataName = 'it-' + [Guid]::NewGuid().ToString('N').Substring(0, 12)
$temp = Join-Path $workspaceTemp $dataName
Add-Type -Path "$PSScriptRoot/LoopbackPorts.cs"
$a=[FeiqLight.Tests.LoopbackPorts]::Chat(); do { $b=[FeiqLight.Tests.LoopbackPorts]::Chat() } while ($a -eq $b)
$process=$null
$size = if ($LargeFiles) { 273L*1024*1024+7 } else { 3L*1024*1024+7 }
New-Item -ItemType Directory -Path $temp | Out-Null
try {
    $process=Start-Process -FilePath "$out\InteropHost.exe" -ArgumentList @($a,('"'+$temp+'"'),$size) -PassThru -WindowStyle Hidden -RedirectStandardOutput "$logs\windows.log" -RedirectStandardError "$logs\windows-errors.log"
    # PowerShell 5.1 必须在进程退出前保留句柄，否则已退出进程的 ExitCode 可能为 null，误判真实互通失败。
    $null=$process.Handle
    $ready=$false
    # 口令包的密钥派生也在就绪前执行，慢机与并行构建时应留足启动时间。
    for ($i = 0; $i -lt 600; $i++) {
        if ((Test-Path -LiteralPath "$logs\windows.log") -and
            ((Get-Content -LiteralPath "$logs\windows.log" -Raw) -match 'READY')) {
            $ready = $true
            break
        }
        if ($process.HasExited) { break }
        Start-Sleep -Milliseconds 50
    }
    if(!$ready) { throw '桌面测试节点未就绪' }
    & $java '-Dfile.encoding=UTF-8' -cp $out AndroidInterop $b $a $temp $size $process.Path |
        Tee-Object -FilePath "$logs/android.log"
    if ($LASTEXITCODE -ne 0) { throw '安卓与 Windows 互通失败' }
    if(!$process.WaitForExit(10000)) { throw '桌面测试节点未退出' }
    Get-Content -LiteralPath "$logs\windows.log"
    if ($process.ExitCode -ne 0) { throw '桌面互通校验失败' }
} finally {
    if ($process -and !$process.HasExited) { Stop-Process -Id $process.Id -Force }
    if($process) { $process.Dispose() }
    $data = Get-Item -LiteralPath $temp
    $resolved = $data.FullName
    if ($data.Parent.FullName -ne $workspaceTemp.TrimEnd('\','/') -or $data.Name -ne $dataName -or
        ($data.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw '拒绝清理意外目录'
    }
    Write-Output "清理已核验的回环测试资料：$resolved"
    Remove-Item -LiteralPath $resolved -Recurse -Force
}
