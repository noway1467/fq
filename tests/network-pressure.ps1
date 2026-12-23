param([string]$TemporaryDirectory,[string]$OutputDirectory,[string]$JavaHome='C:/Program Files/Java/jdk-17')
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
$fixtures=Join-Path $root 'tests'
$temporary=if($TemporaryDirectory){[IO.Path]::GetFullPath($TemporaryDirectory)}else{Join-Path $root 'build/tmp/network-pressure'}
$logs=if($OutputDirectory){[IO.Path]::GetFullPath($OutputDirectory)}else{Join-Path $root 'build/network-pressure'}
if(!$temporary.StartsWith([IO.Path]::GetFullPath((Join-Path $root 'build/tmp'))+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){throw '临时目录必须位于项目build/tmp内'}
if(!$logs.StartsWith([IO.Path]::GetFullPath((Join-Path $root 'build'))+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){throw '日志必须位于项目build内'}
$data=Join-Path $temporary ('d-'+[Guid]::NewGuid().ToString('N').Substring(0,8))
New-Item -ItemType Directory -Force -Path $temporary,$logs,$data | Out-Null
$env:TEMP=$temporary;$env:TMP=$temporary;$env:TMPDIR=$temporary;$env:JAVA_TOOL_OPTIONS='-Djava.io.tmpdir="'+$temporary+'"'
$sources = @('Protocol.cs','Models.cs','ChatRecord.cs','LocalStore.cs','LocalStore.History.cs',
    'LocalStore.AttachmentIndex.cs','LocalStore.ReceivedRecovery.cs','LocalStore.Rejections.cs','FileStamp.cs','StorageProbe.cs',
    'IncomingCancellationStore.cs','HistoryCompaction.cs',
    'HistoryBackup.cs','HistoryStorage.cs','MessageText.cs','RequestInput.cs','SecureIdentity.cs','LanNetwork.cs',
    'SendBatch.cs') | ForEach-Object { Join-Path "$root/src" $_ }
$sources+=@(Get-ChildItem -LiteralPath "$root/src" -Filter 'LanService*.cs' | ForEach-Object FullName)
& "$env:WINDIR/Microsoft.NET/Framework64/v4.0.30319/csc.exe" /nologo /utf8output /optimize+ /debug:pdbonly /warn:4 /warnaserror+ /target:exe /r:System.dll /r:System.Core.dll /r:System.Drawing.dll /r:System.Web.Extensions.dll "/out:$temporary/NetworkPressure.exe" @sources (Join-Path $fixtures 'NetworkPressure.cs')
if($LASTEXITCODE){throw 'Windows压力夹具编译失败'}
$core=@(Get-ChildItem -LiteralPath "$root/android/app/src/main/java/org/feiqlight/android/core" -Filter '*.java' | ForEach-Object FullName)
& "$JavaHome/bin/javac.exe" -encoding UTF-8 -sourcepath "$root/android/app/src/main/java" -d $temporary @core (Join-Path $fixtures 'NetworkPressure.java')
if($LASTEXITCODE){throw 'Android压力夹具编译失败'}
Add-Type -Path (Join-Path $fixtures 'LoopbackPorts.cs')
$a=[FeiqLight.Tests.LoopbackPorts]::Chat();do{$b=[FeiqLight.Tests.LoopbackPorts]::Chat()}while($a -eq $b)
$process=Start-Process -FilePath "$temporary/NetworkPressure.exe" -ArgumentList @($a,$b,('"'+$data+'"')) -WindowStyle Hidden -PassThru -RedirectStandardOutput "$logs/windows.log" -RedirectStandardError "$logs/windows-errors.log"
try {
    $handle=$process.Handle
    & "$JavaHome/bin/java.exe" '-Dfile.encoding=UTF-8' -cp $temporary NetworkPressure $b $a $data *> "$logs/android.log"
    $androidExit=$LASTEXITCODE
    if(!$process.WaitForExit(5000)){throw "Windows压力夹具仍在清理：PID $($process.Id)，目录 $data"}
    if($androidExit -ne 0 -or $process.ExitCode -ne 0){throw '真实双端压力回归失败，请检查日志'}
    Get-Content -LiteralPath "$logs/windows.log","$logs/android.log" -Encoding utf8
}finally{$process.Dispose()}
