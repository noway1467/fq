param([string]$JavaHome=$env:JAVA_HOME)
$ErrorActionPreference='Stop'
[Console]::OutputEncoding=[Text.Encoding]::UTF8
$project=Split-Path -Parent $PSScriptRoot
$temporary=Join-Path $project 'build/tmp/qr-codec'
$output=Join-Path $project 'build/verify-m1m5/m2-side/qr-codec'
New-Item -ItemType Directory -Force -Path $temporary,$output | Out-Null
$oldTemp=$env:TEMP; $oldTmp=$env:TMP; $oldTmpDir=$env:TMPDIR; $oldJavaOptions=$env:JAVA_TOOL_OPTIONS
try {
    $env:TEMP=$temporary; $env:TMP=$temporary; $env:TMPDIR=$temporary
    $env:JAVA_TOOL_OPTIONS='-Dfile.encoding=UTF-8 -Djava.io.tmpdir="'+$temporary+'"'
    if(!$JavaHome -or !(Test-Path -LiteralPath (Join-Path $JavaHome 'bin/javac.exe'))) { throw '请通过 JAVA_HOME 或 -JavaHome 指定现有 JDK。' }
    $compiler=Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319/csc.exe'
    $exe=Join-Path $temporary 'QrCodecTests.exe'
    $sources=@('src/QrEncoder.cs','src/QrDecoder.cs','src/ZXingQr.cs','tests/QrCodecTests.cs') | ForEach-Object { Join-Path $project $_ }
    & $compiler /nologo /utf8output /optimize+ /warn:4 /warnaserror+ /target:exe /r:System.Drawing.dll "/out:$exe" @sources
    if($LASTEXITCODE){throw 'Windows QR 编译失败'}
    & $exe run $output
    if($LASTEXITCODE){throw 'Windows QR 定向测试失败'}
    $javaSources=@(Get-ChildItem -LiteralPath (Join-Path $project 'android/app/src/main/java/com/google/zxing') -Recurse -Filter '*.java' -File | ForEach-Object FullName)
    $javaSources+=@('android/app/src/main/java/org/feiqlight/android/core/QrEncoder.java','android/app/src/main/java/org/feiqlight/android/core/QrDecoder.java','tests/QrCodecInterop.java') | ForEach-Object { Join-Path $project $_ }
    $argFile=Join-Path $temporary 'javac.args'
    $arguments=@('-encoding','UTF-8','-d',('"'+$temporary.Replace('\','/')+'"'))+@($javaSources | ForEach-Object { '"'+$_.Replace('\','/')+'"' })
    [IO.File]::WriteAllLines($argFile,$arguments,[Text.UTF8Encoding]::new($false))
    & (Join-Path $JavaHome 'bin/javac.exe') "@$argFile"
    if($LASTEXITCODE){throw 'Java QR 编译失败'}
    & (Join-Path $JavaHome 'bin/java.exe') -cp $temporary QrCodecInterop $output
    if($LASTEXITCODE){throw 'Windows → Java QR 互操作失败'}
    & $exe read-java $output
    if($LASTEXITCODE){throw 'Java → Windows QR 互操作失败'}
} finally {
    $env:TEMP=$oldTemp; $env:TMP=$oldTmp; $env:TMPDIR=$oldTmpDir; $env:JAVA_TOOL_OPTIONS=$oldJavaOptions
}
