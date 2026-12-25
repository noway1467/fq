param([string]$TemporaryDirectory = '')
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
. "$PSScriptRoot/test-workspace.ps1"
$out=if($TemporaryDirectory){Resolve-TestTemporaryDirectory $TemporaryDirectory}else{Join-Path $root 'build/tmp/group-b-ui'}
New-Item -ItemType Directory -Force -Path $out | Out-Null
$env:TEMP=$out; $env:TMP=$out; $env:TMPDIR=$out
$sources=@(Get-ChildItem -LiteralPath "$root/src" -Filter '*.cs' | ForEach-Object FullName)
$flags=@('/nologo','/utf8output','/warn:4','/warnaserror+','/target:exe','/main:FeiqLight.Tests.GroupBWindowTests','/r:System.dll','/r:System.Core.dll','/r:System.Drawing.dll','/r:System.Windows.Forms.dll','/r:System.Web.Extensions.dll',"/win32manifest:$root/src/app.manifest","/out:$out/GroupBWindowTests.exe")
$flags+=@("/resource:$root/src/emoji-atlas.png,FeiqLight.EmojiAtlas.png","/resource:$root/src/emoji-atlas.txt,FeiqLight.EmojiAtlas.txt","/resource:$root/assets/avatars/atlas.png,FeiqLight.Avatars.png","/resource:$root/assets/avatars/catalog.txt,FeiqLight.Avatars.txt")
& "$env:WINDIR/Microsoft.NET/Framework64/v4.0.30319/csc.exe" @flags @sources (Join-Path $PSScriptRoot 'LoopbackPorts.cs') (Join-Path $PSScriptRoot 'GroupBWindowTests.cs')
if($LASTEXITCODE){throw '组 B 窗口测试编译失败'}
& "$out/GroupBWindowTests.exe" (Join-Path $out ([Guid]::NewGuid().ToString('N').Substring(0,8)))
exit $LASTEXITCODE
