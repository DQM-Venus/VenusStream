@echo off
setlocal EnableExtensions DisableDelayedExpansion
chcp 65001 >nul
set "VENUS_LAUNCH_SCRIPT=%~f0"
powershell.exe -NoLogo -NoProfile -Command "$source = [IO.File]::ReadAllText($env:VENUS_LAUNCH_SCRIPT, [Text.Encoding]::UTF8); $parts = $source -split '\r?\n:VENUS_POWERSHELL\r?\n', 2; if ($parts.Count -ne 2) { exit 1 }; & ([scriptblock]::Create($parts[1]))"
if errorlevel 1 (
    echo.
    echo 请按任意键关闭窗口。
    pause >nul
    exit /b 1
)
exit /b 0
:VENUS_POWERSHELL
$ErrorActionPreference = 'Stop'
$port = 8090
$appPort = 8091
$url = "http://127.0.0.1:$port/"
$project = Split-Path -Parent $env:VENUS_LAUNCH_SCRIPT
$jar = Join-Path $project 'venus-stream-server\target\venus-stream-server-0.2.0.jar'
$pendingJar = Join-Path (Split-Path -Parent $jar) 'venus-stream-server-0.2.0.next.jar'
$appData = Join-Path $env:LOCALAPPDATA 'VenusStream'
$log = Join-Path $appData 'venusstream-0.2.0.log'

function Get-VenusProcess {
    $listener = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue |
        Where-Object { $_.LocalAddress -in '127.0.0.1', '0.0.0.0', '::1', '::' } |
        Select-Object -First 1
    if (-not $listener) { return $null }

    $owner = Get-CimInstance Win32_Process -Filter ('ProcessId = ' + $listener.OwningProcess)
    $pattern = '(?i)(?:^|\s)-jar\s+(?:"{0}"|{0})(?=\s|$)' -f [regex]::Escape($jar)
    if (-not $owner -or $owner.CommandLine -notmatch $pattern) {
        throw "端口 $port 已被其他程序或另一个 VenusStream 版本占用。请关闭占用程序后再试。"
    }
    return $owner
}

function Enable-PrivateLanFirewall([string]$program, [int]$listenPort) {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = [Security.Principal.WindowsPrincipal]::new($identity)
    if (!$program -or !$principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { return }

    $ruleName = "VenusStream-Lan-$listenPort"
    try {
        $rule = Get-NetFirewallRule -Name $ruleName -ErrorAction SilentlyContinue
        if (!$rule) {
            New-NetFirewallRule -Name $ruleName -DisplayName 'VenusStream 局域网' -Direction Inbound `
                -Action Allow -Profile Private -InterfaceType Wired,Wireless -Program $program `
                -Protocol TCP -LocalPort $listenPort -RemoteAddress LocalSubnet4 -EdgeTraversalPolicy Block | Out-Null
        } elseif (($rule | Get-NetFirewallApplicationFilter).Program -ne $program) {
            Set-NetFirewallRule -Name $ruleName -Program $program | Out-Null
        }
    } catch {
        Write-Warning "无法配置 VenusStream 防火墙规则。请检查专用网络的 TCP $listenPort 入站设置。"
    }
}

function Show-LanAddresses {
    $interfaces = @(Get-NetAdapter -Physical -ErrorAction SilentlyContinue |
        Where-Object Status -eq 'Up' | Select-Object -ExpandProperty ifIndex)
    if (!$interfaces.Count) { return }
    Get-NetIPAddress -InterfaceIndex $interfaces -AddressFamily IPv4 -AddressState Preferred -ErrorAction SilentlyContinue |
        Where-Object { $_.IPAddress -match '^(10\.|172\.(1[6-9]|2\d|3[01])\.|192\.168\.)' } |
        ForEach-Object { Write-Host ('同一局域网访问 http://{0}:{1}/' -f $_.IPAddress, $port) }
}

try {
    $running = Get-VenusProcess
    if (Test-Path -LiteralPath $pendingJar -PathType Leaf) {
        if ($running) {
            throw '新版已准备好。请先双击结束VenusStream.cmd，再双击启动文件。'
        }
        if (Test-Path -LiteralPath $jar -PathType Leaf) {
            [IO.File]::Replace($pendingJar, $jar, [NullString]::Value)
        } else {
            [IO.File]::Move($pendingJar, $jar)
        }
    }
    if (-not (Test-Path -LiteralPath $jar -PathType Leaf)) {
        throw "找不到 VenusStream 发布包：$jar"
    }

    $webRetired = $env:VENUS_WEB_RETIRED -eq 'true' -or [Environment]::GetEnvironmentVariable('VENUS_WEB_RETIRED', 'User') -eq 'true'
    if (-not $running) {
        $javaw = $null
        if ($env:JAVA_HOME) {
            $candidate = Join-Path $env:JAVA_HOME 'bin\javaw.exe'
            if (Test-Path -LiteralPath $candidate -PathType Leaf) { $javaw = $candidate }
        }
        if (-not $javaw) {
            $java = Get-Command javaw.exe -CommandType Application -ErrorAction SilentlyContinue |
                Select-Object -First 1
            if ($java) { $javaw = $java.Source }
        }
        if (-not $javaw) {
            throw '找不到 Java。请安装 JDK 21，并设置 JAVA_HOME 或将其 bin 目录加入 PATH。'
        }

        # 重新读取当前 Windows 用户保存的设置，兼容早于配置启动的资源管理器。
        foreach ($name in 'VENUS_MEDIA_ROOT', 'VENUS_DATA_DIR', 'VENUS_FFPROBE', 'VENUS_FFMPEG') {
            $value = [Environment]::GetEnvironmentVariable($name, 'User')
            if ($value) { [Environment]::SetEnvironmentVariable($name, $value, 'Process') }
        }

        [IO.Directory]::CreateDirectory($appData) | Out-Null
        $address = if ($webRetired) { '127.0.0.1' } else { '0.0.0.0' }
        $arguments = @('-jar', ('"' + $jar + '"'), "--server.address=$address", "--server.port=$port",
            '--server.ssl.enabled=false', '--venus.lan-http=true', "--venus.app-https-port=$appPort",
            "--venus.web-retired=$($webRetired.ToString().ToLowerInvariant())", ('"--logging.file.name=' + $log + '"'))
        Start-Process -FilePath $javaw -ArgumentList $arguments -WorkingDirectory $appData -WindowStyle Hidden
        Write-Host '正在启动 VenusStream，请稍候。'
    }

    $ready = $false
    $timer = [Diagnostics.Stopwatch]::StartNew()
    while ($timer.Elapsed.TotalSeconds -lt 25) {
        try {
            $session = Invoke-RestMethod -Uri ($url + 'api/auth/session') -TimeoutSec 1
            if ($session.local -eq $true -and $session.csrf) {
                $ready = $true
                break
            }
        } catch {
            # 服务尚未就绪时，稍后继续检查。
        }
        Start-Sleep -Milliseconds 400
    }
    $running = Get-VenusProcess
    if (-not $ready -or -not $running) {
        throw "VenusStream 启动超时。请查看日志：$log"
    }

    Enable-PrivateLanFirewall $running.ExecutablePath $appPort
    if (-not $webRetired) {
        Enable-PrivateLanFirewall $running.ExecutablePath $port
        Show-LanAddresses
        Start-Process -FilePath $url
    }
    exit 0
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
}
