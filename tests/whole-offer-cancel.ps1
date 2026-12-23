param([Parameter(Mandatory)][string]$TemporaryDirectory)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.Encoding]::UTF8
$root = Split-Path -Parent $PSScriptRoot
$temporary = [IO.Path]::GetFullPath($TemporaryDirectory)
$prefix = [IO.Path]::GetFullPath((Join-Path $root 'build/tmp')).TrimEnd('\', '/') + [IO.Path]::DirectorySeparatorChar
if (!$temporary.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)) {
    throw '回归资料必须位于当前项目 build/tmp 内。'
}
New-Item -ItemType Directory -Force -Path $temporary | Out-Null
$env:TEMP = $temporary
$env:TMP = $temporary
$env:TMPDIR = $temporary
$sources = @(
    'Protocol.cs', 'Models.cs', 'ChatRecord.cs', 'LocalStore.cs', 'LocalStore.History.cs',
    'LocalStore.AttachmentIndex.cs','LocalStore.ReceivedRecovery.cs','LocalStore.Rejections.cs','FileStamp.cs','StorageProbe.cs',
    'IncomingCancellationStore.cs', 'HistoryCompaction.cs',
    'HistoryBackup.cs', 'HistoryStorage.cs', 'ReceiveCoordinator.cs', 'MessageText.cs',
    'RequestInput.cs', 'SecureIdentity.cs', 'LanNetwork.cs', 'SendBatch.cs'
) | ForEach-Object { Join-Path "$root/src" $_ }
$sources += @(Get-ChildItem -LiteralPath "$root/src" -Filter 'LanService*.cs' -File | ForEach-Object FullName)
$program = Join-Path $temporary 'WholeOfferCancelTests.exe'
& "$env:WINDIR/Microsoft.NET/Framework64/v4.0.30319/csc.exe" /nologo /utf8output /optimize+ /warn:4 /warnaserror+ `
    /target:exe /r:System.dll /r:System.Core.dll /r:System.Drawing.dll /r:System.Windows.Forms.dll `
    /r:System.Web.Extensions.dll "/out:$program" @sources (Join-Path $PSScriptRoot 'LoopbackPorts.cs') `
    (Join-Path $PSScriptRoot 'WholeOfferCancelTests.cs')
if ($LASTEXITCODE -ne 0) { throw '整批取消回归编译失败。' }
& $program (Join-Path $temporary ([Guid]::NewGuid().ToString('N').Substring(0, 8)))
if ($LASTEXITCODE -ne 0) { throw '整批取消回归失败。' }
