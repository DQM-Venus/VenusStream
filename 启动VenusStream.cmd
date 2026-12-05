@echo off
setlocal EnableExtensions DisableDelayedExpansion
chcp 65001 >nul
set "VENUS_LAUNCH_SCRIPT=%~f0"
set "VENUS_LAUNCH_MODE=%~1"
powershell.exe -NoLogo -NoProfile -Command "$source = [IO.File]::ReadAllText($env:VENUS_LAUNCH_SCRIPT, [Text.Encoding]::UTF8); $parts = $source -split '\r?\n:VENUS_POWERSHELL\r?\n', 2; if ($parts.Count -ne 2) { exit 1 }; & ([scriptblock]::Create($parts[1]))"
if errorlevel 1 (
    if /I "%VENUS_LAUNCH_MODE%"=="--headless" exit /b 1
    echo.
    echo 请按任意键关闭窗口。
    pause >nul
    exit /b 1
)
exit /b 0
:VENUS_POWERSHELL
$ErrorActionPreference = 'Stop'
$headless = $env:VENUS_LAUNCH_MODE -eq '--headless'
$project = Split-Path -Parent $env:VENUS_LAUNCH_SCRIPT
$portableSettings = Join-Path $project 'portable\settings.ps1'
$portable = $null
if (Test-Path -LiteralPath $portableSettings -PathType Leaf) {
    try {
        . ([scriptblock]::Create([IO.File]::ReadAllText($portableSettings, [Text.Encoding]::UTF8)))
        $portable = Get-VenusPortableSettings $project
    } catch { [Console]::Error.WriteLine($_.Exception.Message); exit 1 }
}
$port = if ($portable) { $portable.webPort } else { 8090 }
$appPort = if ($portable) { $portable.appPort } else { 8091 }
$url = "http://127.0.0.1:$port/"
$jar = if ($portable) { $portable.jar } else { Join-Path $project 'venus-stream-server\target\venus-stream-server-0.2.0.jar' }
$pendingJar = Join-Path (Split-Path -Parent $jar) 'venus-stream-server-0.2.0.next.jar'
$appData = if ($portable) { $portable.data } else { Join-Path $env:LOCALAPPDATA 'VenusStream' }
$log = Join-Path $appData 'venusstream-0.2.0.log'

function Assert-VenusReleaseJar([string]$path) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        if ($portable) { throw '便携包缺少服务端文件，请从完整的 ZIP 重新解压。' }
        throw "找不到 VenusStream 发布包：$path"
    }

    $buildHint = '请在 venus-stream-server 目录执行 .\mvnw.cmd verify -Prelease 后重试。'
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    try {
        $archive = [IO.Compression.ZipFile]::OpenRead($path)
    } catch [IO.InvalidDataException] {
        throw "VenusStream 发布包已损坏：$path。$buildHint"
    }
    try {
        if (!$archive.GetEntry('org/springframework/boot/loader/launch/JarLauncher.class') -or
            !$archive.GetEntry('BOOT-INF/classes/com/venus/stream/VenusStreamApplication.class')) {
            throw "该 JAR 缺少 VenusStream 启动入口：$path。$buildHint"
        }
    } finally { $archive.Dispose() }
}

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
    if ($portable) {
        $hasher = [Security.Cryptography.SHA256]::Create()
        try {
            $digest = $hasher.ComputeHash([Text.Encoding]::UTF8.GetBytes($program.ToLowerInvariant()))
            $ruleName += '-Portable-' + [BitConverter]::ToString($digest, 0, 8).Replace('-', '')
        } finally { $hasher.Dispose() }
    }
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
        Assert-VenusReleaseJar $pendingJar
        if (Test-Path -LiteralPath $jar -PathType Leaf) {
            [IO.File]::Replace($pendingJar, $jar, [NullString]::Value)
        } else {
            [IO.File]::Move($pendingJar, $jar)
        }
    } elseif (-not $running) {
        Assert-VenusReleaseJar $jar
    }

    # 重新读取当前 Windows 用户保存的设置，兼容早于配置启动的资源管理器。
    if ($portable) {
        $data = $portable.data
    } else {
        foreach ($name in 'VENUS_MEDIA_ROOT', 'VENUS_DATA_DIR', 'VENUS_FFPROBE', 'VENUS_FFMPEG') {
            $value = [Environment]::GetEnvironmentVariable($name, 'User')
            if ($value) { [Environment]::SetEnvironmentVariable($name, $value, 'Process') }
        }
        $setting = if ($env:VENUS_DATA_DIR) { $env:VENUS_DATA_DIR } else { 'data' }
        $data = [IO.Path]::GetFullPath($(if ([IO.Path]::IsPathRooted($setting)) { $setting } else { Join-Path $appData $setting }))
    }
    $pendingRoot = Join-Path $data 'pending-library-root.json'
    $change = $null
    if (Test-Path -LiteralPath $pendingRoot -PathType Leaf) {
        $change = [IO.File]::ReadAllText($pendingRoot, [Text.Encoding]::UTF8) | ConvertFrom-Json
        $changeId = [Guid]::Empty
        if (![Guid]::TryParseExact($change.id, 'D', [ref]$changeId) -or $change.clearRecords -isnot [bool] -or
            $change.root -isnot [string] -or ![IO.Path]::IsPathRooted($change.root) -or
            !(Test-Path -LiteralPath $change.root -PathType Container)) {
            throw '待切换的资源库目录不可用，请重新选择目录。'
        }
        $requestArgument = "--venus.library-change-id=$changeId"
        if ($running -and $running.CommandLine -notmatch ([regex]::Escape($requestArgument) + '(?=\s|$)')) {
            throw '存在待执行的资源库切换。请先结束 VenusStream，再重新启动。'
        }
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $zip = [IO.Compression.ZipFile]::OpenRead($jar)
        try {
            if (!$zip.GetEntry('BOOT-INF/classes/com/venus/stream/media/LibraryRootChange.class')) {
                throw '当前服务端发布包版本较旧，请重新构建后再切换资源库。'
            }
        } finally { $zip.Dispose() }
        if (-not $portable) { $env:VENUS_MEDIA_ROOT = $change.root }
    }

    $webRetired = !$portable -and ($env:VENUS_WEB_RETIRED -eq 'true' -or
        [Environment]::GetEnvironmentVariable('VENUS_WEB_RETIRED', 'User') -eq 'true')
    $launched = $null
    if (-not $running) {
        if ($portable -and (Get-NetTCPConnection -LocalPort $appPort -State Listen -ErrorAction SilentlyContinue)) {
            throw "App 端口 $appPort 已被占用，请停止旧服务或更改便携设置。"
        }
        $javaw = $null
        if ($portable) {
            foreach ($dependency in $portable.javaw, $portable.ffmpeg, $portable.ffprobe) {
                if (!(Test-Path -LiteralPath $dependency -PathType Leaf)) {
                    throw "便携包缺少运行文件，请完整解压后再试。缺少 $dependency"
                }
            }
            $javaw = $portable.javaw
            $media = if ($change) { $change.root } else { $portable.mediaRoot }
            if (!(Test-Path -LiteralPath $media -PathType Container)) {
                if ([IO.File]::Exists($portable.rootFile)) {
                    throw '原资源库目录不可用。请接回硬盘或双击切换VenusStream资源库.cmd重新选择。'
                }
                [IO.Directory]::CreateDirectory($media) | Out-Null
            }
        } elseif ($env:JAVA_HOME) {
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

        [IO.Directory]::CreateDirectory($appData) | Out-Null
        $address = if ($webRetired) { '127.0.0.1' } else { '0.0.0.0' }
        $arguments = @('-jar', ('"' + $jar + '"'), "--server.address=$address", "--server.port=$port",
            '--server.ssl.enabled=false', '--venus.lan-http=true', "--venus.app-https-port=$appPort",
            "--venus.web-retired=$($webRetired.ToString().ToLowerInvariant())", ('"--logging.file.name=' + $log + '"'))
        if ($portable) {
            $arguments += @(('"--venus.media-root=' + $media.Replace('\', '/') + '"'),
                ('"--venus.data-dir=' + $data.Replace('\', '/') + '"'),
                ('"--venus.ffmpeg=' + $portable.ffmpeg.Replace('\', '/') + '"'),
                ('"--venus.ffprobe=' + $portable.ffprobe.Replace('\', '/') + '"'))
        }
        if ($change) {
            $arguments += @($requestArgument, "--venus.library-change-clear-records=$($change.clearRecords.ToString().ToLowerInvariant())")
            if ($change.previous) {
                $arguments += ('"--venus.previous-library-root=' + $change.previous.Replace('\', '/') + '"')
            }
        }
        $launched = Start-Process -FilePath $javaw -ArgumentList $arguments -WorkingDirectory $appData -WindowStyle Hidden -PassThru
        Write-Host '正在启动 VenusStream，请稍候。'
    }

    $ready = $false
    # 本机就绪检查直接连接回环地址，避免被系统代理转发。
    Add-Type -AssemblyName System.Net.Http
    $handler = [Net.Http.HttpClientHandler]::new()
    $handler.UseProxy = $false
    $handler.AllowAutoRedirect = $false
    $client = [Net.Http.HttpClient]::new($handler)
    $client.Timeout = [TimeSpan]::FromSeconds(2)
    $timer = [Diagnostics.Stopwatch]::StartNew()
    try {
        while ($timer.Elapsed.TotalSeconds -lt 25) {
            if ($launched -and $launched.HasExited) {
                throw "VenusStream 启动进程已退出（退出码 $($launched.ExitCode)）。请查看日志：$log"
            }
            try {
                $body = $client.GetStringAsync($url + 'api/auth/session').GetAwaiter().GetResult()
                $session = ConvertFrom-Json -InputObject $body
                if ($session.local -eq $true -and $session.csrf) {
                    $ready = $true
                    break
                }
            } catch {
                # 服务尚未就绪时，稍后继续检查。
            }
            Start-Sleep -Milliseconds 400
        }
    } finally {
        $client.Dispose()
        if ($launched) { $launched.Dispose() }
    }
    $running = Get-VenusProcess
    if (-not $ready -or -not $running) {
        throw "VenusStream 启动超时。请查看日志：$log"
    }
    if ($change -and $running.CommandLine -match ([regex]::Escape($requestArgument) + '(?=\s|$)') -and
        [IO.File]::Exists($pendingRoot)) {
        $currentChange = [IO.File]::ReadAllText($pendingRoot, [Text.Encoding]::UTF8) | ConvertFrom-Json
        if ($currentChange.id -eq $change.id) {
            if ($portable) { Write-VenusPortableMediaRoot $portable $change.root }
            else { [Environment]::SetEnvironmentVariable('VENUS_MEDIA_ROOT', $change.root, 'User') }
            [IO.File]::Delete($pendingRoot)
            Write-Host "资源库已切换到 $($change.root)，正在重新扫描。"
        }
    }

    if (-not $headless) {
        Enable-PrivateLanFirewall $running.ExecutablePath $appPort
        if (-not $webRetired) {
            Enable-PrivateLanFirewall $running.ExecutablePath $port
            Show-LanAddresses
            Start-Process -FilePath $url
        }
    }
    exit 0
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
}
