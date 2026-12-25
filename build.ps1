param([switch]$Test, [ValidateNotNullOrEmpty()][string]$OutputDirectory, [string]$TemporaryDirectory, [switch]$Publish)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
. "$root/tools/build-output.ps1"
$out=Get-BuildOutputDirectory $root $OutputDirectory $Publish.IsPresent
$tempRoot=Resolve-BuildDirectory (Join-Path $root 'build/tmp')
$temporary=if($TemporaryDirectory){Resolve-BuildDirectory $TemporaryDirectory}else{$tempRoot}
if($TemporaryDirectory -and !$temporary.StartsWith($tempRoot+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){throw '临时目录必须位于项目 build/tmp 内'}
New-Item -ItemType Directory -Force -Path $temporary | Out-Null
$env:TEMP=$temporary; $env:TMP=$temporary; $env:TMPDIR=$temporary
$compiler = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
if (!(Test-Path -LiteralPath $compiler)) { throw '未找到系统 .NET Framework C# 编译器。请安装 .NET Framework 4.8。' }
New-Item -ItemType Directory -Force -Path $out | Out-Null
. "$root/tools/windows-package.ps1"
$previousPackage=Get-WindowsPackage -Directory (Join-Path $root 'dist')
$previous=if($previousPackage){$previousPackage.Path}else{$null}
$candidate = Join-Path $temporary ('windows-candidate-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $candidate | Out-Null
$testOut = if($TemporaryDirectory){Join-Path $temporary 'bin'}else{Join-Path $root 'build'}
New-Item -ItemType Directory -Force -Path $testOut | Out-Null
# 测试以程序集目录创建资料，长工作区名再叠加历史文件摘要会超过 .NET Framework 路径上限。
if($IsWindows -and $TemporaryDirectory){
    if(!('FeiQBuildShortPath' -as [type])){
        Add-Type -TypeDefinition 'using System.Text; using System.Runtime.InteropServices; public static class FeiQBuildShortPath { [DllImport("kernel32.dll", CharSet=CharSet.Unicode)] public static extern uint GetShortPathName(string path, StringBuilder result, uint size); }'
    }
    $shortBuffer=[Text.StringBuilder]::new(1024)
    $shortLength=[FeiQBuildShortPath]::GetShortPathName($testOut,$shortBuffer,1024)
    if($shortLength -gt 0 -and $shortLength -lt 1024){$testOut=$shortBuffer.ToString()}
}
$sources = @(Get-ChildItem -LiteralPath (Join-Path $root 'src') -Filter '*.cs' | ForEach-Object FullName)
$common = @('/nologo','/utf8output','/optimize+','/warn:4','/warnaserror+','/platform:anycpu','/r:System.dll','/r:System.Core.dll','/r:System.Drawing.dll','/r:System.Windows.Forms.dll','/r:System.Web.Extensions.dll')
$iconSources = @('I18n.cs','Theme.cs','ThemedControls.cs','FirstFrameForm.cs','MouseWheelHoverRouter.cs','ModernWindow.cs',
    'MessageText.cs','Motion.cs','EmojiAvatars.cs') | ForEach-Object { Join-Path (Join-Path $root 'src') $_ }
& $compiler @common '/target:exe' "/out:$testOut\MakeIcon.exe" @iconSources "$root\tools\MakeIcon.cs"
if ($LASTEXITCODE -ne 0) { throw '图标生成工具编译失败' }
& "$testOut\MakeIcon.exe" "$testOut\app.ico"
if ($LASTEXITCODE -ne 0) { throw '图标生成失败' }
. "$root/tools/webp-resources.ps1"
$common += Get-WebpResources $root
$common += @("/resource:$root\src\emoji-atlas.png,FeiqLight.EmojiAtlas.png","/resource:$root\src\emoji-atlas.txt,FeiqLight.EmojiAtlas.txt","/resource:$root\docs\Twemoji-LICENSE-GRAPHICS.txt,FeiqLight.Twemoji-LICENSE-GRAPHICS.txt")
$common += @("/resource:$root\assets\avatars\atlas.png,FeiqLight.Avatars.png","/resource:$root\assets\avatars\catalog.txt,FeiqLight.Avatars.txt")
$common += "/resource:$root\assets\i18n\en.txt,FeiqLight.I18n.en.txt"
foreach ($asset in @('index.html','app.css','app.js','terminal.js','remote-input.js','guest.html','guest.css','guest.js','qrcodegen.js')) { $common += "/resource:$root\assets\tools\$asset,FeiqLight.Tools.$asset" }
& $compiler @common '/target:winexe' "/win32icon:$testOut\app.ico" "/win32manifest:$root\src\app.manifest" "/out:$candidate\飞Q.exe" @sources
if ($LASTEXITCODE -ne 0) { throw '应用编译失败' }
$version=[Diagnostics.FileVersionInfo]::GetVersionInfo("$candidate/飞Q.exe").ProductVersion
if($version -notmatch '^\d+\.\d+\.\d+$'){throw 'Windows 安装包版本格式无效'}
$fileName='FeiQ.exe'
# 先验证旧成品写出的目录、开关和配对，再替换交付文件。
if ($previous) {
    $extra=@()
    if($TemporaryDirectory){
        $baseline=Join-Path $temporary 'previous.exe'
        Copy-Item -LiteralPath $previous -Destination $baseline
        $previous=$baseline
        $extra=@('-TemporaryDirectory',(Join-Path $temporary 'up'))
    }
    & pwsh -NoProfile -File "$root/tests/upgrade-settings.ps1" -ExecutablePath "$candidate/飞Q.exe" -PreviousExecutablePath $previous @extra
    if($LASTEXITCODE){throw 'Windows 配置升级验证失败'}
} else { Write-Warning '未找到 dist 中的旧 EXE，本次无法验证跨版本配置保留。' }
if ($Test) {
    New-Item -ItemType Directory -Force -Path $testOut | Out-Null
    $tests = @('SelfTests.cs','UiSmokeTests.cs','UiSmokeTests.SettingsTabs.cs','UiSmokeTests.ClipboardHistory.cs',
        'ProtocolVectorTests.cs',
        'IncomingBatchVectorTests.cs','TlsFilePeer.cs','StoreZipTests.cs') | ForEach-Object { Join-Path "$root/tests" $_ }
    & $compiler @common '/r:System.IO.Compression.dll' '/target:exe' '/main:FeiqLight.Tests.SelfTests' `
        "/win32manifest:$root\src\app.manifest" "/out:$testOut\FeiqLight.Tests.exe" @sources @tests
    if ($LASTEXITCODE -ne 0) { throw '测试编译失败' }
    $previousTestDataRoot=$env:FEIQ_TEST_DATA_ROOT
    try {
        $env:FEIQ_TEST_DATA_ROOT=$temporary
        & "$testOut\FeiqLight.Tests.exe"
        if ($LASTEXITCODE -ne 0) { throw '测试未通过' }
    } finally {$env:FEIQ_TEST_DATA_ROOT=$previousTestDataRoot}
    $extra=if($TemporaryDirectory){@('-TemporaryDirectory',(Join-Path $temporary 'shared'))}else{@()}
    & pwsh -NoProfile -File "$root/tests/shared-remote.ps1" @extra
    if($LASTEXITCODE){throw '共享与远控测试失败'}
}
$destination=Join-Path $out $fileName
$archivePrevious=if($Publish -and $previousPackage){Get-Item -LiteralPath $previousPackage.Path}
Install-BuildPackage -Source "$candidate/飞Q.exe" -Destination $destination -Previous $archivePrevious -Project $root
Remove-Item -LiteralPath "$candidate/飞Q.exe"
Remove-Item -LiteralPath $candidate
Get-Item -LiteralPath (Join-Path $out $fileName) | Select-Object FullName,Length
