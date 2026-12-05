@echo off
setlocal EnableExtensions DisableDelayedExpansion
chcp 65001 >nul
set "VENUS_ROOT_PICKER=%~f0"
set "VENUS_SELECTED_ROOT=%~1"
powershell.exe -NoLogo -NoProfile -STA -Command "$source = [IO.File]::ReadAllText($env:VENUS_ROOT_PICKER, [Text.Encoding]::UTF8); $parts = $source -split '\r?\n:VENUS_POWERSHELL\r?\n', 2; if ($parts.Count -ne 2) { exit 1 }; & ([scriptblock]::Create($parts[1]))"
set "VENUS_RESULT=%ERRORLEVEL%"
echo.
echo 请按任意键关闭窗口。
pause >nul
exit /b %VENUS_RESULT%
:VENUS_POWERSHELL
$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $env:VENUS_ROOT_PICKER
$appData = Join-Path $env:LOCALAPPDATA 'VenusStream'
$lock = [Threading.Mutex]::new($false, 'Local\VenusStreamLibrarySelector')
$ownsLock = $false
try {
    try { $ownsLock = $lock.WaitOne(0) } catch [Threading.AbandonedMutexException] { $ownsLock = $true }
    if (!$ownsLock) { throw '另一个窗口正在选择资源库目录。' }
    $portableSettings = Join-Path $project 'portable\settings.ps1'
    if (Test-Path -LiteralPath $portableSettings -PathType Leaf) {
        . ([scriptblock]::Create([IO.File]::ReadAllText($portableSettings, [Text.Encoding]::UTF8)))
        $portable = Get-VenusPortableSettings $project
        $previous = $portable.mediaRoot
        $data = $portable.data
    } else {
        $previous = [Environment]::GetEnvironmentVariable('VENUS_MEDIA_ROOT', 'User')
        if (!$previous) { $previous = $env:VENUS_MEDIA_ROOT }
        $setting = [Environment]::GetEnvironmentVariable('VENUS_DATA_DIR', 'User')
        if (!$setting) { $setting = $env:VENUS_DATA_DIR }
        if (!$setting) { $setting = 'data' }
        $data = [IO.Path]::GetFullPath($(if ([IO.Path]::IsPathRooted($setting)) { $setting } else { Join-Path $appData $setting }))
    }
    $pendingFile = Join-Path $data 'pending-library-root.json'

    $selected = $env:VENUS_SELECTED_ROOT
    if (!$selected) {
        Add-Type -AssemblyName System.Windows.Forms
        $dialog = New-Object Windows.Forms.FolderBrowserDialog
        try {
            $dialog.Description = '选择 VenusStream 资源库根目录'
            $dialog.ShowNewFolderButton = $false
            if ($previous -and (Test-Path -LiteralPath $previous -PathType Container)) { $dialog.SelectedPath = $previous }
            if ($dialog.ShowDialog() -ne [Windows.Forms.DialogResult]::OK) { exit 0 }
            $selected = $dialog.SelectedPath
        } finally { $dialog.Dispose() }
    }
    $folder = Get-Item -LiteralPath $selected
    if (!$folder.PSIsContainer -or $folder.PSProvider.Name -ne 'FileSystem') { throw '请选择文件系统中的目录。' }
    $selected = $folder.FullName
    $selectedPrefix = $selected.TrimEnd('\', '/') + '\'
    $dataPrefix = $data.TrimEnd('\', '/') + '\'
    if ($dataPrefix.StartsWith($selectedPrefix, [StringComparison]::OrdinalIgnoreCase) -or
        $selectedPrefix.StartsWith($dataPrefix, [StringComparison]::OrdinalIgnoreCase)) {
        throw '资源库目录与服务数据目录需要分开。'
    }

    $hasPending = Test-Path -LiteralPath $pendingFile -PathType Leaf
    if (!$hasPending -and $previous -and (Test-Path -LiteralPath $previous -PathType Container) -and
        (Get-Item -LiteralPath $previous).FullName.TrimEnd('\', '/') -eq $selected.TrimEnd('\', '/')) {
        Write-Host '所选目录已是当前资源库。'
        exit 0
    }

    $jar = Join-Path $project 'venus-stream-server\target\venus-stream-server-0.2.0.next.jar'
    if (!(Test-Path -LiteralPath $jar -PathType Leaf)) {
        $jar = Join-Path $project 'venus-stream-server\target\venus-stream-server-0.2.0.jar'
    }
    if (!(Test-Path -LiteralPath $jar -PathType Leaf)) { throw '请先构建 VenusStream 服务端发布包。' }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [IO.Compression.ZipFile]::OpenRead($jar)
    try {
        if (!$zip.GetEntry('BOOT-INF/classes/com/venus/stream/media/LibraryRootChange.class')) {
            throw '当前服务端发布包版本较旧，请重新构建后再切换资源库。'
        }
    } finally { $zip.Dispose() }

    if ($previous) { Write-Host "当前资源库为 $previous" }
    if ($hasPending) { Write-Host '上次切换尚未完成，本次选择将替换待执行的切换。' }
    Write-Host "新资源库为 $selected"
    Write-Host '切换前会备份媒体库记录。'
    $action = (Read-Host '直接回车清空浏览记录、进度和收藏。输入 K 保留，输入 C 取消').Trim()
    if ($action -eq 'C') { exit 0 }
    if ($action -ne '' -and $action -ne 'K') { throw '请输入 K 或 C，或直接按回车。' }

    & (Join-Path $project '结束VenusStream.cmd')
    if ($LASTEXITCODE -ne 0) { throw '未能结束 VenusStream。' }

    [IO.Directory]::CreateDirectory($data) | Out-Null
    $request = @{ id = [Guid]::NewGuid().ToString(); root = $selected; previous = $previous; clearRecords = ($action -eq '') }
    if ($hasPending) { $request.previous = $null }
    $temp = Join-Path $data ('root-change-' + $request.id + '.tmp')
    try {
        $json = ConvertTo-Json -InputObject $request -Compress
        [IO.File]::WriteAllText($temp, $json, [Text.UTF8Encoding]::new($false))
        if (Test-Path -LiteralPath $pendingFile -PathType Leaf) {
            [IO.File]::Replace($temp, $pendingFile, [NullString]::Value)
        } else {
            [IO.File]::Move($temp, $pendingFile)
        }
    } finally {
        if ([IO.File]::Exists($temp)) { [IO.File]::Delete($temp) }
    }

    & (Join-Path $project '启动VenusStream.cmd')
    if ($LASTEXITCODE -ne 0) { throw '切换请求已保存。再次启动 VenusStream 会继续处理。' }
    exit 0
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
} finally {
    if ($ownsLock) { $lock.ReleaseMutex() }
    $lock.Dispose()
}
