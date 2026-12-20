param(
    [string]$Label='fixed',
    [switch]$MeasureOnly,
    [string]$TemporaryDirectory,
    [string]$ValidationDirectory,
    [ValidateSet('test','stability','related')][string]$Case='test',
    [string]$TestFilter=''
)
$ErrorActionPreference='Stop'
if ($TestFilter -and ($Case -ne 'stability' -or $MeasureOnly)) {
    throw 'TestFilter 仅用于 stability 单项补测。'
}
$projectRoot=Split-Path -Parent $PSScriptRoot
$temporary=if($TemporaryDirectory){[IO.Path]::GetFullPath($TemporaryDirectory)}else{Join-Path $projectRoot 'build/tmp/resize-performance-20261117'}
$validation=if($ValidationDirectory){[IO.Path]::GetFullPath($ValidationDirectory)}else{Join-Path $projectRoot 'build/resize-performance-validation-20261117'}
if(!$temporary.StartsWith([IO.Path]::GetFullPath((Join-Path $projectRoot 'build/tmp')).TrimEnd('\','/')+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){throw '临时目录必须位于项目 build/tmp 内'}
if(!$validation.StartsWith([IO.Path]::GetFullPath((Join-Path $projectRoot 'build')).TrimEnd('\','/')+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){throw '验证输出必须位于项目 build 内'}
$testData=if($TemporaryDirectory){Join-Path $temporary ('data-'+[Guid]::NewGuid().ToString('N'))}else{Join-Path $projectRoot ('build/test-data/resize-performance-'+[Guid]::NewGuid().ToString('N'))}
New-Item -ItemType Directory -Force -Path $temporary,$validation,$testData | Out-Null
$env:TEMP=$temporary; $env:TMP=$temporary; $env:TMPDIR=$temporary
$binary=Join-Path $temporary 'ResizePerformanceTests.exe'
$sources=@(Get-ChildItem -LiteralPath (Join-Path $projectRoot 'src') -Filter '*.cs' | ForEach-Object FullName)
$arguments=@('/nologo','/utf8output','/optimize+','/warn:4','/warnaserror+','/target:exe','/main:FeiqLight.Tests.ResizePerformanceTests','/r:System.dll','/r:System.Core.dll','/r:System.Drawing.dll','/r:System.Windows.Forms.dll','/r:System.Web.Extensions.dll',"/out:$binary",('/win32manifest:'+(Join-Path $projectRoot 'src/app.manifest')))
foreach($asset in @(@('src/emoji-atlas.png','FeiqLight.EmojiAtlas.png'),@('src/emoji-atlas.txt','FeiqLight.EmojiAtlas.txt'),@('assets/avatars/atlas.png','FeiqLight.Avatars.png'),@('assets/avatars/catalog.txt','FeiqLight.Avatars.txt'),@('docs/Twemoji-LICENSE-GRAPHICS.txt','FeiqLight.Twemoji-LICENSE-GRAPHICS.txt'))) {$arguments+='/resource:'+(Join-Path $projectRoot $asset[0])+','+$asset[1]}
foreach($asset in @('index.html','app.css','app.js','terminal.js','remote-input.js')) {$arguments+='/resource:'+(Join-Path $projectRoot "assets/tools/$asset")+",FeiqLight.Tools.$asset"}
& "$env:WINDIR/Microsoft.NET/Framework64/v4.0.30319/csc.exe" @arguments @sources (Join-Path $PSScriptRoot 'ResizePerformanceTests.cs')
if($LASTEXITCODE -ne 0){throw '缩放性能回归编译失败'}
$mode = if ($MeasureOnly) { 'measure' } else { $Case }
& $binary $testData $validation $Label $mode $TestFilter |
    Tee-Object -FilePath (Join-Path $validation "$Label.log")
$result=$LASTEXITCODE
Write-Output "隔离测试资料：$testData"
if($result -ne 0){throw "缩放性能回归失败：$validation/$Label.log"}
