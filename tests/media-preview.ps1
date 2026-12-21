param([string]$TemporaryDirectory, [string]$OutputDirectory)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.Encoding]::UTF8
$root = Split-Path -Parent $PSScriptRoot
. (Join-Path $PSScriptRoot 'test-workspace.ps1')
$temporary = if ($TemporaryDirectory) { Resolve-TestTemporaryDirectory $TemporaryDirectory }
    else { Join-Path $root ('build/tmp/media-' + [Guid]::NewGuid().ToString('N').Substring(0, 8)) }
$output = if ($OutputDirectory) { [IO.Path]::GetFullPath($OutputDirectory) } else { $temporary }
$buildRoot = [IO.Path]::GetFullPath((Join-Path $root 'build')) + [IO.Path]::DirectorySeparatorChar
if (!$output.StartsWith($buildRoot, [StringComparison]::OrdinalIgnoreCase)) { throw '输出必须位于项目 build 内' }
New-Item -ItemType Directory -Force -Path $temporary, $output | Out-Null
$env:TEMP = $temporary
$env:TMP = $temporary
$env:TMPDIR = $temporary
$compiler = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319/csc.exe'
$sources = @(Get-ChildItem -LiteralPath (Join-Path $root 'src') -Filter '*.cs' -File | ForEach-Object FullName)
$common = @('/nologo', '/utf8output', '/optimize+', '/warn:4', '/warnaserror+', '/target:exe',
    '/main:FeiqLight.Tests.MediaPreviewRegressionTests', '/r:System.dll', '/r:System.Core.dll',
    '/r:System.Drawing.dll', '/r:System.Windows.Forms.dll', '/r:System.Web.Extensions.dll')
$common += "/win32manifest:$(Join-Path $root 'src/app.manifest')"
. "$root/tools/webp-resources.ps1"
$common += Get-WebpResources $root
foreach ($resource in @(
    @('src/emoji-atlas.png', 'FeiqLight.EmojiAtlas.png'),
    @('src/emoji-atlas.txt', 'FeiqLight.EmojiAtlas.txt'),
    @('docs/Twemoji-LICENSE-GRAPHICS.txt', 'FeiqLight.Twemoji-LICENSE-GRAPHICS.txt'),
    @('assets/avatars/atlas.png', 'FeiqLight.Avatars.png'),
    @('assets/avatars/catalog.txt', 'FeiqLight.Avatars.txt'))) {
    $common += '/resource:' + (Join-Path $root $resource[0]) + ',' + $resource[1]
}
foreach ($asset in @('index.html','app.css','app.js','terminal.js','remote-input.js','guest.html','guest.css','guest.js','qrcodegen.js')) {
    $common += '/resource:' + (Join-Path $root "assets/tools/$asset") + ',FeiqLight.Tools.' + $asset
}
$executable = Join-Path $temporary 'MediaPreviewRegressionTests.exe'
& $compiler @common "/out:$executable" @sources (Join-Path $PSScriptRoot 'MediaPreviewRegressionTests.cs') `
    (Join-Path $PSScriptRoot 'LoopbackPorts.cs')
if ($LASTEXITCODE -ne 0) { throw '媒体与设置回归编译失败' }
& $executable 2>&1 | Tee-Object -FilePath (Join-Path $output 'media-settings.log')
exit $LASTEXITCODE
