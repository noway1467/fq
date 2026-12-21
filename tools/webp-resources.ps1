function Get-WebpResources([string]$Project) {
    foreach ($name in 'preview-x64.dll','preview-x86.dll','COPYING','PATENTS') {
        '/resource:' + (Join-Path $Project "src/third_party/webp/$name") + ",FeiqLight.$name"
    }
}
