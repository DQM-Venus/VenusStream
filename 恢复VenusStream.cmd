@echo off
setlocal EnableExtensions DisableDelayedExpansion
chcp 65001 >nul
set "VENUS_RESTORE_SCRIPT=%~f0"
set "VENUS_RESTORE_FILE=%~1"
powershell.exe -NoLogo -NoProfile -Command "$source = [IO.File]::ReadAllText($env:VENUS_RESTORE_SCRIPT, [Text.Encoding]::UTF8); $parts = $source -split '\r?\n:VENUS_POWERSHELL\r?\n', 2; if ($parts.Count -ne 2) { exit 1 }; & ([scriptblock]::Create($parts[1]))"
if errorlevel 1 (
    pause
    exit /b 1
)
pause
exit /b 0
:VENUS_POWERSHELL
$ErrorActionPreference = 'Stop'
try {
    $project = Split-Path -Parent $env:VENUS_RESTORE_SCRIPT
    $jar = Join-Path $project 'venus-stream-server\target\venus-stream-server-0.2.0.jar'
    $appData = Join-Path $env:LOCALAPPDATA 'VenusStream'
    $configured = [Environment]::GetEnvironmentVariable('VENUS_DATA_DIR', 'User')
    if (-not $configured) { $configured = $env:VENUS_DATA_DIR }
    $data = if ($configured) { $configured } else { 'data' }
    $data = [IO.Path]::GetFullPath($(if ([IO.Path]::IsPathRooted($data)) { $data } else { Join-Path $appData $data }))
    if (-not (Test-Path -LiteralPath $jar -PathType Leaf)) { throw '找不到 VenusStream 发布包。' }
    $source = $env:VENUS_RESTORE_FILE
    if (-not $source) {
        Add-Type -AssemblyName System.Windows.Forms
        $picker = New-Object System.Windows.Forms.OpenFileDialog
        $picker.Filter = 'VenusStream 备份 (*.sqlite)|*.sqlite'
        $picker.InitialDirectory = Join-Path $data 'backups'
        if ($picker.ShowDialog() -ne [Windows.Forms.DialogResult]::OK) { exit 0 }
        $source = $picker.FileName
        $picker.Dispose()
    }
    $source = (Resolve-Path -LiteralPath $source).Path
    Write-Host "备份文件：$source"
    if ((Read-Host '请先双击结束脚本。输入 RESTORE 确认恢复') -cne 'RESTORE') { exit 0 }
    $java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' }
    if (-not $java -or -not (Test-Path -LiteralPath $java -PathType Leaf)) {
        $java = (Get-Command java.exe -CommandType Application | Select-Object -First 1).Source
    }
    & $java -jar $jar --restore-db $data $source
    exit $LASTEXITCODE
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
}
