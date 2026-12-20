param([Parameter(Mandatory)][string]$TemporaryDirectory,[Parameter(Mandatory)][string]$OutputDirectory,[string]$TestFilter)
$ErrorActionPreference = 'Stop'
$project = Split-Path $PSScriptRoot -Parent
. "$PSScriptRoot/test-workspace.ps1"
$temporary = Resolve-TestTemporaryDirectory $TemporaryDirectory
$records = [IO.Path]::GetFullPath($OutputDirectory)
if (!$records.StartsWith([IO.Path]::GetFullPath("$project/build/") ,[StringComparison]::OrdinalIgnoreCase)) {
    throw '验证输出必须在项目 build 内'
}
New-Item -ItemType Directory -Force -Path $temporary,$records | Out-Null
$env:TEMP = $temporary
$env:TMP = $temporary
$env:TMPDIR = $temporary
$data = Join-Path $temporary ('data-' + [Guid]::NewGuid().ToString('N').Substring(0, 8))
$binary = Join-Path $temporary 'SendPreparationRecoveryTests.exe'
$sources = @(Get-ChildItem -LiteralPath "$project/src" -Filter '*.cs' | ForEach-Object FullName)
$arguments = @('/nologo','/utf8output','/warn:4','/warnaserror+','/target:exe',
    '/main:SendPreparationRecoveryTests','/r:System.dll','/r:System.Core.dll','/r:System.Drawing.dll',
    '/r:System.Windows.Forms.dll','/r:System.Web.Extensions.dll',"/out:$binary","/win32manifest:$project/src/app.manifest")
foreach ($asset in @(@('src/emoji-atlas.png','FeiqLight.EmojiAtlas.png'),
    @('src/emoji-atlas.txt','FeiqLight.EmojiAtlas.txt'),@('assets/avatars/atlas.png','FeiqLight.Avatars.png'),
    @('assets/avatars/catalog.txt','FeiqLight.Avatars.txt'),
    @('docs/Twemoji-LICENSE-GRAPHICS.txt','FeiqLight.Twemoji-LICENSE-GRAPHICS.txt'))) {
    $arguments += '/resource:' + (Join-Path $project $asset[0]) + ',' + $asset[1]
}
& "$env:WINDIR/Microsoft.NET/Framework64/v4.0.30319/csc.exe" @arguments @sources `
    (Join-Path $PSScriptRoot 'SendPreparationRecoveryTests.cs') (Join-Path $PSScriptRoot 'SendPreparationRecoveryTests.History.cs') `
    (Join-Path $PSScriptRoot 'SendPreparationRecoveryTests.Rejections.cs') `
    (Join-Path $PSScriptRoot 'SendPreparationRecoveryTests.DraftCommit.cs') `
    (Join-Path $PSScriptRoot 'SendPreparationRecoveryTests.Preview.cs') `
    (Join-Path $PSScriptRoot 'IncomingBatchVectorTests.cs') (Join-Path $PSScriptRoot 'LoopbackPorts.cs')
if ($LASTEXITCODE) { throw '发送准备回归编译失败' }
& $binary $data $records $TestFilter
if ($LASTEXITCODE) { throw '发送准备回归失败' }
