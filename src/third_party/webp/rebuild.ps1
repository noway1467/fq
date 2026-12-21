#requires -Version 7.0
# 用已下载的 Google libwebp 1.6.0 源码包重建内嵌资源，常规构建直接使用仓库内的 DLL。
param([Parameter(Mandatory)][string]$Archive, [Parameter(Mandatory)][string]$VcTools,
    [Parameter(Mandatory)][string]$WindowsKits, [Parameter(Mandatory)][string]$SdkVersion)
$ErrorActionPreference = 'Stop'
$archivePath = (Resolve-Path -LiteralPath $Archive).Path
if ((Get-FileHash -LiteralPath $archivePath).Hash -ne 'e4ab7009bf0629fd11982d4c2aa83964cf244cffba7347ecd39019a9e38c4564') {
    throw '源码包与 libwebp 1.6.0 的 SHA-256 不符'
}
$work = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../../../build/tmp/webp-native'))
New-Item -ItemType Directory -Force -Path $work | Out-Null
$env:TEMP = $env:TMP = $env:TMPDIR = $work
& tar.exe -xf $archivePath -C $work libwebp-1.6.0/src libwebp-1.6.0/sharpyuv libwebp-1.6.0/Makefile.vc
if ($LASTEXITCODE) { throw '解压 libwebp 失败' }
$source = Join-Path $work 'libwebp-1.6.0'
$make = Get-Content -LiteralPath "$source/Makefile.vc" -Raw
$files = @("$PSScriptRoot/preview.c", "$source/src/demux/demux.c")
foreach ($group in 'DEC_OBJS','DSP_DEC_OBJS','UTILS_DEC_OBJS') {
    $block = [regex]::Match($make, "(?ms)^$group = .+?\r?\n\r?\n").Value
    foreach ($match in [regex]::Matches($block, '\\(\w+\\\w+)\.obj')) {
        $files += Join-Path "$source/src" ($match.Groups[1].Value + '.c')
    }
}
foreach ($arch in 'x64','x86') {
    $out = Join-Path $work $arch
    New-Item -ItemType Directory -Force -Path $out | Out-Null
    $env:INCLUDE = "$VcTools/include;$WindowsKits/Include/$SdkVersion/ucrt;$WindowsKits/Include/$SdkVersion/um;" +
        "$WindowsKits/Include/$SdkVersion/shared"
    $env:LIB = "$VcTools/lib/$arch;$WindowsKits/Lib/$SdkVersion/ucrt/$arch;$WindowsKits/Lib/$SdkVersion/um/$arch"
    Push-Location -LiteralPath $out
    try {
        & "$VcTools/bin/Host$arch/$arch/cl.exe" /nologo /utf-8 /O2 /MT /LD /Gy /DNDEBUG "/I$source" @files `
            /link /OPT:REF /OPT:ICF /Brepro "/out:$out/preview-$arch.dll"
        if ($LASTEXITCODE) { throw "构建 $arch 解码器失败" }
    } finally { Pop-Location }
}
foreach ($arch in 'x64','x86') {
    Copy-Item -LiteralPath "$work/$arch/preview-$arch.dll" -Destination $PSScriptRoot
}
