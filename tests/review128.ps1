param([Parameter(Mandatory)][string]$TemporaryDirectory, [string]$TestFilter = '')
$ErrorActionPreference = 'Stop'
$project = Split-Path $PSScriptRoot -Parent
. "$PSScriptRoot/test-workspace.ps1"
$temporary = Resolve-TestTemporaryDirectory $TemporaryDirectory
New-Item -ItemType Directory -Force -Path $temporary | Out-Null
$env:TEMP = $temporary
$env:TMP = $temporary
$env:TMPDIR = $temporary
$sources = @(Get-ChildItem -LiteralPath "$project/src" -Filter '*.cs' | ForEach-Object FullName)
$arguments = @('/nologo','/utf8output','/warn:4','/warnaserror+','/target:exe',
    '/main:Review128Tests','/r:System.dll','/r:System.Core.dll','/r:System.Drawing.dll',
    '/r:System.Windows.Forms.dll','/r:System.Web.Extensions.dll',"/out:$temporary/Review128Tests.exe")
& "$env:WINDIR/Microsoft.NET/Framework64/v4.0.30319/csc.exe" @arguments @sources (Join-Path $project 'tests/Review128Tests.cs')
if ($LASTEXITCODE) { throw '审查128定向回归编译失败' }
& "$temporary/Review128Tests.exe" "$temporary/data" $TestFilter
if ($LASTEXITCODE) { throw '审查128定向回归失败' }
