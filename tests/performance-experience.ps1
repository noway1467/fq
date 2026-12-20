param(
    [string]$TemporaryDirectory = '',
    [string]$OutputDirectory = '',
    [string]$TestFilter = ''
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($TemporaryDirectory)) {
    $TemporaryDirectory = Join-Path $root 'build/tmp/gp/wpe'
}
if ([string]::IsNullOrWhiteSpace($OutputDirectory)) {
    $OutputDirectory = Join-Path $root 'build/verify-r12/gemini'
}
$TemporaryDirectory = [System.IO.Path]::GetFullPath($TemporaryDirectory)
$OutputDirectory = [System.IO.Path]::GetFullPath($OutputDirectory)
New-Item -ItemType Directory -Force -Path $TemporaryDirectory, $OutputDirectory | Out-Null
$env:TEMP = $TemporaryDirectory
$env:TMP = $TemporaryDirectory
$env:TMPDIR = $TemporaryDirectory

$compiler = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
$sources = @(Get-ChildItem -LiteralPath (Join-Path $root 'src') -Filter '*.cs' | ForEach-Object { $_.FullName })
$resources = @(
    "/resource:$root\src\emoji-atlas.png,FeiqLight.EmojiAtlas.png",
    "/resource:$root\src\emoji-atlas.txt,FeiqLight.EmojiAtlas.txt",
    "/resource:$root\docs\Twemoji-LICENSE-GRAPHICS.txt,FeiqLight.Twemoji-LICENSE-GRAPHICS.txt",
    "/resource:$root\assets\avatars\atlas.png,FeiqLight.Avatars.png",
    "/resource:$root\assets\avatars\catalog.txt,FeiqLight.Avatars.txt"
)
foreach ($asset in @('index.html','app.css','app.js','terminal.js','remote-input.js','guest.html','guest.css','guest.js','qrcodegen.js')) {
    $resources += "/resource:$root\assets\tools\$asset,FeiqLight.Tools.$asset"
}

$exe = Join-Path $TemporaryDirectory 'PerformanceExperienceTests.exe'
$argsList = @(
    '/nologo', '/utf8output', '/warn:4', '/warnaserror+', '/target:exe',
    '/main:FeiqLight.PerformanceExperienceTests',
    "/out:$exe",
    '/r:System.dll', '/r:System.Core.dll', '/r:System.Drawing.dll',
    '/r:System.Web.Extensions.dll', '/r:System.Windows.Forms.dll', '/r:System.IO.Compression.dll'
) + $resources + $sources + @(
    (Join-Path $PSScriptRoot 'LoopbackPorts.cs'),
    (Join-Path $PSScriptRoot 'PerformanceExperienceTests.CleanupUi.cs'),
    (Join-Path $PSScriptRoot 'PerformanceExperienceTests.Update.cs'),
    (Join-Path $PSScriptRoot 'PerformanceExperienceTests.cs')
)

& $compiler @argsList
if ($LASTEXITCODE -ne 0) { throw 'Windows P/U 测试编译失败' }

$logPath = Join-Path $OutputDirectory 'windows-pu.log'
$runData = Join-Path $TemporaryDirectory 'run-data'
New-Item -ItemType Directory -Force -Path $runData | Out-Null
& $exe $runData $TestFilter 2>&1 | Tee-Object -FilePath $logPath
if ($LASTEXITCODE -ne 0) { throw 'Windows P/U 测试失败' }
