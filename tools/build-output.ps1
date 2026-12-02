# 返回现有目录的长路径，逐级解析目录联接。输出目录本身可以尚未创建。
function Resolve-BuildDirectory([string]$Path) {
    $full=[IO.Path]::TrimEndingDirectorySeparator([IO.Path]::GetFullPath($Path))
    $parent=[IO.Directory]::GetParent($full)
    if(!$parent){return $full}
    $resolved=Join-Path (Resolve-BuildDirectory $parent.FullName) ([IO.Path]::GetFileName($full))
    $entry=[IO.DirectoryInfo]::new($resolved)
    if($entry.LinkTarget){return Resolve-BuildDirectory ($entry.ResolveLinkTarget($true).FullName)}
    if($entry.Exists -and $entry.Name.Contains('~')){
        $match=$entry.Parent.GetDirectories($entry.Name) | Select-Object -First 1
        if($match){return $match.FullName}
    }
    return $resolved
}

function Get-BuildOutputDirectory([string]$Project,[string]$OutputDirectory,[bool]$Publish) {
    if($Publish -and $OutputDirectory){throw '-Publish 与 -OutputDirectory 互斥，请只指定一项。'}
    $dist=Resolve-BuildDirectory (Join-Path $Project 'dist')
    if($Publish){return $dist}
    $path=if($OutputDirectory){$OutputDirectory}else{Join-Path $Project 'build/out'}
    $output=Resolve-BuildDirectory $path
    if($output -eq $dist -or $output.StartsWith($dist+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){
        throw '更新 dist 必须显式指定 -Publish。'
    }
    return $output
}

function Install-BuildPackage([string]$Source,[string]$Destination,[IO.FileInfo[]]$Previous,[string]$Project) {
    $out=[IO.Path]::GetDirectoryName($Destination)
    [IO.Directory]::CreateDirectory($out) | Out-Null
    # 先归档旧字节，再以同目录重命名提交候选。复制失败时旧交付包仍然可用。
    $oldFiles=@($Previous | Where-Object { $_ })
    if($oldFiles.Count){
        $dist=Resolve-BuildDirectory (Join-Path $Project 'dist')
        if($out -ne $dist){throw '旧包只能从项目 dist 归档。'}
        $archive=Join-Path $Project ('build/archives/'+[IO.Path]::GetFileNameWithoutExtension($Destination)+'-'+[Guid]::NewGuid().ToString('N'))
        [IO.Directory]::CreateDirectory($archive) | Out-Null
        foreach($file in $oldFiles){
            if((Resolve-BuildDirectory $file.DirectoryName) -ne $dist -or $file.LinkTarget){throw '旧包归档路径越界。'}
            $copy=Join-Path $archive $file.Name
            Copy-Item -LiteralPath $file.FullName -Destination $copy -ErrorAction Stop
            if((Get-FileHash -LiteralPath $copy).Hash -ne (Get-FileHash -LiteralPath $file.FullName).Hash){throw '旧包归档校验失败。'}
            Write-Output ('已核对旧包归档 '+$copy)
        }
    }
    $stage=Join-Path $out ([Guid]::NewGuid().ToString('N')+'.tmp')
    try {
        [IO.File]::Copy($Source,$stage)
        [IO.File]::Move($stage,$Destination,$true)
    } finally {
        if([IO.File]::Exists($stage)){[IO.File]::Delete($stage)}
    }
    foreach($file in $oldFiles){
        if($file.FullName -ne $Destination){Remove-Item -LiteralPath $file.FullName}
    }
}
