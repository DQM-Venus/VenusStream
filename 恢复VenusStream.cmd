@echo off
setlocal EnableExtensions DisableDelayedExpansion
chcp 65001 >nul
set "VENUS_RESTORE_SCRIPT=%~f0"
set "VENUS_RESTORE_FILE=%~1"
powershell.exe -NoLogo -NoProfile -STA -Command "$source = [IO.File]::ReadAllText($env:VENUS_RESTORE_SCRIPT, [Text.Encoding]::UTF8); $parts = $source -split '\r?\n:VENUS_POWERSHELL\r?\n', 2; if ($parts.Count -ne 2) { exit 1 }; & ([scriptblock]::Create($parts[1]))"
set "VENUS_RESTORE_STATUS=%ERRORLEVEL%"
echo.
echo 请按任意键关闭窗口。
pause >nul
exit /b %VENUS_RESTORE_STATUS%
:VENUS_POWERSHELL
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.Encoding]::UTF8
try {
    $project = Split-Path -Parent $env:VENUS_RESTORE_SCRIPT
    $settings = Join-Path $project 'portable\settings.ps1'
    if (Test-Path -LiteralPath $settings -PathType Leaf) {
        . ([scriptblock]::Create([IO.File]::ReadAllText($settings, [Text.Encoding]::UTF8)))
        $portable = Get-VenusPortableSettings $project
        $jar = $portable.jar
        $data = $portable.data
        $java = $portable.java
    } else {
        $jar = Join-Path $project 'venus-stream-server\target\venus-stream-server-0.2.0.jar'
        $appData = Join-Path $env:LOCALAPPDATA 'VenusStream'
        $configured = [Environment]::GetEnvironmentVariable('VENUS_DATA_DIR', 'User')
        if (-not $configured) { $configured = $env:VENUS_DATA_DIR }
        $data = if ($configured) { $configured } else { 'data' }
        $data = [IO.Path]::GetFullPath($(if ([IO.Path]::IsPathRooted($data)) { $data } else { Join-Path $appData $data }))
        $java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' }
        if (!$java -or !(Test-Path -LiteralPath $java -PathType Leaf)) {
            $java = (Get-Command java.exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1).Source
        }
    }
    if (-not (Test-Path -LiteralPath $jar -PathType Leaf)) { throw '找不到 VenusStream 发布包。' }
    if (!$java -or !(Test-Path -LiteralPath $java -PathType Leaf)) { throw '找不到 Java 运行时，请检查服务包是否完整。' }
    $source = $env:VENUS_RESTORE_FILE
    if (-not $source) {
        Add-Type -AssemblyName System.Windows.Forms
        $picker = New-Object System.Windows.Forms.OpenFileDialog
        try {
            $picker.Filter = 'VenusStream 备份 (*.sqlite)|*.sqlite'
            $picker.InitialDirectory = Join-Path $data 'backups'
            if ($picker.ShowDialog() -ne [Windows.Forms.DialogResult]::OK) { exit 0 }
            $source = $picker.FileName
        } finally { $picker.Dispose() }
    }
    $source = (Get-Item -LiteralPath $source).FullName
    Write-Host "所选备份 $source"
    Write-Host "目标数据目录 $data"
    if ((Read-Host '请先双击结束脚本。输入 RESTORE 确认恢复') -cne 'RESTORE') { exit 0 }
    & $java '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' -jar $jar --restore-db $data $source
    exit $LASTEXITCODE
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
}
