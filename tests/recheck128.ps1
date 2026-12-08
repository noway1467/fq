param(
    [Parameter(Mandatory)][string]$TemporaryDirectory,
    [Parameter(Mandatory)][string]$OutputDirectory,
    [string]$Case = ''
)
$ErrorActionPreference = 'Stop'
$project = Split-Path $PSScriptRoot -Parent
. "$PSScriptRoot/test-workspace.ps1"
$temporary = Resolve-TestTemporaryDirectory $TemporaryDirectory
$output = [IO.Path]::GetFullPath($OutputDirectory)
if (!$output.StartsWith([IO.Path]::GetFullPath("$project/build/") , [StringComparison]::OrdinalIgnoreCase)) {
    throw '验证输出必须位于项目 build 内'
}
New-Item -ItemType Directory -Force -Path $temporary,$output | Out-Null
$env:TEMP = $temporary
$env:TMP = $temporary
$env:TMPDIR = $temporary
$sources = @(Get-ChildItem -LiteralPath "$project/src" -Filter '*.cs' | ForEach-Object FullName)
$arguments = @('/nologo','/utf8output','/warn:4','/warnaserror+','/target:exe',
    '/main:Recheck128Tests','/r:System.dll','/r:System.Core.dll','/r:System.Drawing.dll',
    '/r:System.Windows.Forms.dll','/r:System.Web.Extensions.dll',"/out:$temporary/Recheck128Tests.exe")
$arguments += @("/resource:$project/src/emoji-atlas.png,FeiqLight.EmojiAtlas.png",
    "/resource:$project/src/emoji-atlas.txt,FeiqLight.EmojiAtlas.txt",
    "/resource:$project/assets/avatars/atlas.png,FeiqLight.Avatars.png",
    "/resource:$project/assets/avatars/catalog.txt,FeiqLight.Avatars.txt")
& "$env:WINDIR/Microsoft.NET/Framework64/v4.0.30319/csc.exe" @arguments @sources (Join-Path $project 'tests/Recheck128Tests.cs')
if ($LASTEXITCODE) { throw '复审128定向回归编译失败' }
& "$temporary/Recheck128Tests.exe" "$temporary/data" $output $Case
if ($LASTEXITCODE) { throw '复审128定向回归失败' }
