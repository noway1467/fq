#requires -Version 7.0
param(
    [Parameter(Mandatory)][string]$TestFilter,
    [Parameter(Mandatory)][string]$TemporaryDirectory,
    [Parameter(Mandatory)][string]$OutputDirectory
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
. "$PSScriptRoot/test-workspace.ps1"
$temporary = Resolve-TestTemporaryDirectory $TemporaryDirectory
$output = [IO.Path]::GetFullPath($OutputDirectory)
$buildRoot = [IO.Path]::GetFullPath("$root/build") + [IO.Path]::DirectorySeparatorChar
if (!$output.StartsWith($buildRoot, [StringComparison]::OrdinalIgnoreCase)) { throw '测试输出必须位于项目 build 内' }
$filters = @($TestFilter.Split('|', [StringSplitOptions]::RemoveEmptyEntries) | Sort-Object -Unique)
if (!$filters.Count) { throw '至少指定一个 Android 测试类或方法' }
$java = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { 'C:/Program Files/Java/jdk-17' }
if (!(Test-Path -LiteralPath "$java/bin/javac.exe")) { throw 'BLOCKED: 缺少项目所需 JDK' }
New-Item -ItemType Directory -Force -Path $temporary,$output | Out-Null
$env:TEMP = $temporary
$env:TMP = $temporary
$env:TMPDIR = $temporary
if ($IsWindows) {
    Add-Type -TypeDefinition @'
using System.Text;
using System.Runtime.InteropServices;
public static class FeiqTargetedPath {
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
    public static extern uint GetShortPathName(string path, StringBuilder result, uint size);
}
'@
    $buffer = [Text.StringBuilder]::new(1024)
    $length = [FeiqTargetedPath]::GetShortPathName($temporary, $buffer, 1024)
    if ($length -gt 0 -and $length -lt 1024) { $temporary = $buffer.ToString() }
}
$env:JAVA_HOME = $java
$env:GRADLE_USER_HOME = "$root/build/gradle-home"
$env:ANDROID_USER_HOME = "$root/build/android-home"
$env:JAVA_TOOL_OPTIONS = '-Djava.io.tmpdir="' + $temporary + '" -Dfeiq.previewDir="' + $output + '"'
# 保留项目既有增量编译和依赖缓存，只执行选中的宿主测试，不生成安装包。
$arguments = @('-p', "$root/android", '--offline', '--no-daemon', 'testDebugUnitTest')
foreach ($filter in $filters) { $arguments += @('--tests', $filter) }
& "$root/android/gradlew.bat" @arguments
$code = $LASTEXITCODE
$xmlRoot = "$root/android/app/build/test-results/testDebugUnitTest"
$suites = @()
if (Test-Path -LiteralPath $xmlRoot) {
    foreach ($file in Get-ChildItem -LiteralPath $xmlRoot -Filter 'TEST-*.xml' -File) {
        [xml]$xml = Get-Content -LiteralPath $file.FullName -Raw -Encoding UTF8
        $suite = $xml.testsuite
        if (!@($filters | Where-Object { $suite.name -like $_ -or $_.StartsWith($suite.name + '.') }).Count) { continue }
        Copy-Item -LiteralPath $file.FullName -Destination $output
        $suites += $suite
    }
}
if ($code -ne 0) { throw "Android 定向测试失败，退出码 $code；保留原始 XML" }
$count = ($suites | Measure-Object -Property tests -Sum).Sum
$failures = ($suites | Measure-Object -Property failures -Sum).Sum
$errors = ($suites | Measure-Object -Property errors -Sum).Sum
$skipped = ($suites | Measure-Object -Property skipped -Sum).Sum
if (!$count -or $count -eq $skipped -or $failures -or $errors) {
    throw 'Android 测试没有有效通过结果，检查筛选及 XML'
}
$names = @($suites | ForEach-Object {
    $class = $_.name
    $_.testcase | ForEach-Object { "$class.$($_.name)" }
})
foreach ($filter in $filters) {
    if (!@($names | Where-Object { $_ -like $filter -or $_ -like "$filter.*" }).Count) {
        throw "测试筛选未匹配任何用例：$filter"
    }
}
Write-Output "RESULT tests=$count failures=$failures errors=$errors skipped=$skipped（缓存命中见任务日志）"
