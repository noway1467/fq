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
    # 候选先复制到同目录；旧包移入回收站后提交，项目内不累积历史安装包。
    $oldFiles=@($Previous | Where-Object { $_ })
    if($oldFiles.Count){
        $dist=Resolve-BuildDirectory (Join-Path $Project 'dist')
        if($out -ne $dist){throw '旧包只能来自项目 dist。'}
        foreach($file in $oldFiles){
            if((Resolve-BuildDirectory $file.DirectoryName) -ne $dist -or $file.LinkTarget){throw '旧包路径越界。'}
            Write-Output ('已核对待回收旧包 '+$file.FullName)
            $occupants=@(Get-CimInstance Win32_Process | Where-Object { $_.ExecutablePath -eq $file.FullName })
            if($occupants.Count){throw ('旧包仍在运行，保留候选；PID='+($occupants.ProcessId -join ','))}
        }
    }
    $stage=Join-Path $out ([Guid]::NewGuid().ToString('N')+'.tmp')
    try {
        [IO.File]::Copy($Source,$stage)
        foreach($file in $oldFiles){
            [Microsoft.VisualBasic.FileIO.FileSystem]::DeleteFile($file.FullName,
                [Microsoft.VisualBasic.FileIO.UIOption]::OnlyErrorDialogs,
                [Microsoft.VisualBasic.FileIO.RecycleOption]::SendToRecycleBin,
                [Microsoft.VisualBasic.FileIO.UICancelOption]::ThrowException)
        }
        [IO.File]::Move($stage,$Destination,$true)
    } finally {
        if([IO.File]::Exists($stage)){[IO.File]::Delete($stage)}
    }
}
