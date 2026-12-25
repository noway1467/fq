param(
    [Parameter(Mandatory)][string]$TemporaryDirectory,
    [Parameter(Mandatory)][string]$OutputDirectory,
    [string]$TestFilter = ''
)
$ErrorActionPreference = 'Stop'
$project = Split-Path $PSScriptRoot -Parent
. "$PSScriptRoot/test-workspace.ps1"
$temporary = Resolve-TestTemporaryDirectory $TemporaryDirectory
$logs = [IO.Path]::GetFullPath($OutputDirectory)
if (!$logs.StartsWith([IO.Path]::GetFullPath("$project/build/"), [StringComparison]::OrdinalIgnoreCase)) {
    throw '验证日志必须位于项目 build 内'
}
New-Item -ItemType Directory -Force -Path $temporary,$logs | Out-Null
$env:TEMP = $temporary
$env:TMP = $temporary
$env:TMPDIR = $temporary
$env:FEIQ_TEST_DATA_ROOT = $temporary
$sources = @(Get-ChildItem -LiteralPath (Join-Path $project 'src') -Filter '*.cs' | ForEach-Object FullName)
$tests = @('SelfTests.cs','UiSmokeTests.cs','UiSmokeTests.SettingsTabs.cs','UiSmokeTests.ClipboardHistory.cs',
    'ProtocolVectorTests.cs','IncomingBatchVectorTests.cs','TlsFilePeer.cs','StoreZipTests.cs') |
    ForEach-Object { Join-Path (Join-Path $project 'tests') $_ }
$arguments = @('/nologo','/utf8output','/warn:4','/warnaserror+','/target:exe',
    '/main:FeiqLight.Tests.SelfTests','/r:System.dll','/r:System.Core.dll','/r:System.Drawing.dll',
    '/r:System.Windows.Forms.dll','/r:System.Web.Extensions.dll','/r:System.IO.Compression.dll',
    "/win32manifest:$project/src/app.manifest","/out:$temporary/FeiqLight.Tests.exe")
$webAssets = @('index.html','app.css','app.js','terminal.js','remote-input.js',
    'guest.html','guest.css','guest.js','qrcodegen.js')
foreach ($asset in $webAssets) {
    $arguments += "/resource:$project/assets/tools/$asset,FeiqLight.Tools.$asset"
}
$arguments += @("/resource:$project/src/emoji-atlas.png,FeiqLight.EmojiAtlas.png",
    "/resource:$project/src/emoji-atlas.txt,FeiqLight.EmojiAtlas.txt",
    "/resource:$project/assets/i18n/en.txt,FeiqLight.I18n.en.txt",
    "/resource:$project/assets/avatars/atlas.png,FeiqLight.Avatars.png",
    "/resource:$project/assets/avatars/catalog.txt,FeiqLight.Avatars.txt")
. "$project/tools/webp-resources.ps1"
$arguments += Get-WebpResources $project
& "$env:WINDIR/Microsoft.NET/Framework64/v4.0.30319/csc.exe" @arguments @sources @tests
if ($LASTEXITCODE -ne 0) { throw 'UI 烟测编译失败' }
$selected = @()
if (![string]::IsNullOrWhiteSpace($TestFilter) -and $TestFilter -ne '*') {
    $selected = @($TestFilter -split '\|' | Where-Object { ![string]::IsNullOrWhiteSpace($_) })
}
& "$temporary/FeiqLight.Tests.exe" @selected | Tee-Object -FilePath "$logs/results.log"
if ($LASTEXITCODE -ne 0) { throw 'UI 烟测失败' }
