@echo off
setlocal EnableExtensions DisableDelayedExpansion
chcp 65001 >nul
set "VENUS_STOP_SCRIPT=%~f0"
powershell.exe -NoLogo -NoProfile -Command "$source = [IO.File]::ReadAllText($env:VENUS_STOP_SCRIPT, [Text.Encoding]::UTF8); $parts = $source -split '\r?\n:VENUS_POWERSHELL\r?\n', 2; if ($parts.Count -ne 2) { exit 1 }; & ([scriptblock]::Create($parts[1]))"
if errorlevel 1 (
    echo.
    echo 请按任意键关闭窗口。
    pause >nul
    exit /b 1
)
exit /b 0
:VENUS_POWERSHELL
$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $env:VENUS_STOP_SCRIPT
$portableSettings = Join-Path $project 'portable\settings.ps1'
$portable = $null
if (Test-Path -LiteralPath $portableSettings -PathType Leaf) {
    try {
        . ([scriptblock]::Create([IO.File]::ReadAllText($portableSettings, [Text.Encoding]::UTF8)))
        $portable = Get-VenusPortableSettings $project
    } catch { [Console]::Error.WriteLine($_.Exception.Message); exit 1 }
}
$port = if ($portable) { $portable.webPort } else { 8090 }
$jar = if ($portable) { $portable.jar } else { Join-Path $project 'venus-stream-server\target\venus-stream-server-0.2.0.jar' }
$pattern = '(?i)(?:^|\s)-jar\s+(?:"{0}"|{0})(?=\s|$)' -f [regex]::Escape($jar)

try {
    $processIds = @(Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue |
        Where-Object { $_.LocalAddress -in '127.0.0.1', '0.0.0.0', '::1', '::' } |
        Select-Object -ExpandProperty OwningProcess -Unique)
    if (!$processIds.Count) {
        Write-Host 'VenusStream 未运行。'
        exit 0
    }

    $stopped = $false
    foreach ($processId in $processIds) {
        $process = Get-Process -Id $processId -ErrorAction SilentlyContinue
        if (!$process -or $process.ProcessName -notin 'java', 'javaw') { continue }
        $owner = Get-CimInstance Win32_Process -Filter ('ProcessId = ' + $processId)
        if (!$owner -or $owner.CommandLine -notmatch $pattern) { continue }

        # 核对同一进程实例，避免在检查期间 PID 被重新分配。
        $null = $process.Handle
        if ([Math]::Abs(($process.StartTime - $owner.CreationDate).TotalMilliseconds) -ge 1) { continue }
        Stop-Process -InputObject $process
        if (!$process.WaitForExit(10000)) {
            throw "等待 VenusStream 进程 $processId 退出超时。"
        }
        $stopped = $true
    }

    if (!$stopped) {
        throw "端口 $port 的监听进程与此工作目录的 VenusStream 不匹配。"
    }
    Write-Host 'VenusStream 已结束。'
    exit 0
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
}
