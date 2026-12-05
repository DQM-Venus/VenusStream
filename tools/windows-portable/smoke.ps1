#requires -Version 7.0
param(
    [Parameter(Mandatory)] [string]$Zip,
    [Parameter(Mandatory)] [string]$AndroidApk
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$zipPath = (Resolve-Path -LiteralPath $Zip).Path
$apkHash = (Get-FileHash -LiteralPath $AndroidApk).Hash
$parent = (Resolve-Path -LiteralPath ([IO.Path]::GetTempPath())).Path
$work = [IO.Directory]::CreateDirectory((Join-Path $parent ('venus-smoke-' + [Guid]::NewGuid().ToString('N')))).FullName
$old = Join-Path $work '原版 验收\VenusStream'
$new = Join-Path $work '新版 验收\VenusStream'
$savedPath = $env:Path
$savedJavaHome = $env:JAVA_HOME
$webSocket = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
$appSocket = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
try {
    $webSocket.Start()
    $appSocket.Start()
    $webPort = $webSocket.LocalEndpoint.Port
    $appPort = $appSocket.LocalEndpoint.Port
} finally {
    $webSocket.Stop()
    $appSocket.Stop()
}
$url = "http://127.0.0.1:$webPort"
$password = [Guid]::NewGuid().ToString('N')

function Invoke-PortableCmd([string]$folder, [string]$name, [string[]]$arguments = @()) {
    & (Join-Path $folder $name) @arguments
    if ($LASTEXITCODE) { throw "运行 $name 失败，退出码 $LASTEXITCODE。" }
}

function Start-Portable([string]$folder) {
    Invoke-PortableCmd $folder '启动VenusStream.cmd' @('--headless')
    $owners = foreach ($port in $webPort, $appPort) {
        Get-NetTCPConnection -LocalPort $port -State Listen | Select-Object -ExpandProperty OwningProcess -Unique
    }
    if (@($owners).Count -ne 2 -or $owners[0] -ne $owners[1]) { throw '服务未在预期的两个端口监听。' }
    $process = Get-CimInstance Win32_Process -Filter "ProcessId = $($owners[0])"
    if ($process.ExecutablePath -ine (Join-Path $folder 'portable\java\bin\javaw.exe')) {
        throw '服务未使用包内 Java。'
    }
}

function Open-Session([switch]$Create) {
    $status = Invoke-RestMethod -Uri "$url/api/auth/session" -NoProxy -SessionVariable session
    if (!$status.local -or !$status.csrf) { throw '本机管理接口未就绪。' }
    $headers = @{ 'X-CSRF-TOKEN' = $status.csrf }
    $credentials = @{ username = 'venus-smoke'; password = $password }
    $request = @{ NoProxy = $true; WebSession = $session; Headers = $headers; Method = 'Post' }
    if ($Create) {
        if ($status.configured) { throw '新便携包包含已有账户。' }
        Invoke-RestMethod -Uri "$url/api/auth/setup" @request -ContentType 'application/json' -Body (ConvertTo-Json $credentials) | Out-Null
    }
    Invoke-RestMethod -Uri "$url/api/auth/login" @request -ContentType 'application/x-www-form-urlencoded' -Body $credentials | Out-Null
    $status = Invoke-RestMethod -Uri "$url/api/auth/session" -NoProxy -WebSession $session
    if ($status.username -ne $credentials.username) { throw '未能登录便携版账户。' }
    @{ WebSession = $session; Headers = @{ 'X-CSRF-TOKEN' = $status.csrf }; NoProxy = $true }
}

function Get-TestVideo($request) {
    for ($attempt = 0; $attempt -lt 25; $attempt++) {
        $rows = (Invoke-RestMethod -Uri "$url/api/catalog?size=20" @request).items
        if ($rows.Count -eq 1) { return $rows[0] }
        Start-Sleep -Milliseconds 300
    }
    throw '媒体库未发现验收视频。'
}

function Restore-Portable([string]$folder, [string]$snapshot) {
    $command = Join-Path $folder '恢复VenusStream.cmd'
    $startInfo = [Diagnostics.ProcessStartInfo]::new($env:ComSpec)
    $startInfo.Arguments = '/d /c ""{0}" "{1}""' -f $command, $snapshot
    $startInfo.UseShellExecute = $false
    $startInfo.RedirectStandardInput = $true
    $startInfo.RedirectStandardOutput = $true
    $startInfo.StandardOutputEncoding = [Text.Encoding]::UTF8
    $process = [Diagnostics.Process]::Start($startInfo)
    try {
        $capture = $process.StandardOutput.ReadToEndAsync()
        $process.StandardInput.WriteLine('RESTORE')
        $process.StandardInput.Close()
        if (!$process.WaitForExit(30000)) {
            $process.Kill($true)
            throw '恢复脚本验收超时。'
        }
        $output = $capture.GetAwaiter().GetResult()
        Write-Host $output.TrimEnd()
        if ($process.ExitCode) { throw "恢复脚本退出码 $($process.ExitCode)。" }
        if (!$output.Contains('数据库已恢复')) { throw '恢复成功提示未按 UTF-8 输出。' }
    } finally { $process.Dispose() }
}

try {
    Expand-Archive -LiteralPath $zipPath -DestinationPath (Split-Path -Parent $old)
    Expand-Archive -LiteralPath $zipPath -DestinationPath (Split-Path -Parent $new)
    if ((Test-Path -LiteralPath (Join-Path $old 'data')) -or
        !(Test-Path -LiteralPath (Join-Path $new '恢复VenusStream.cmd') -PathType Leaf)) {
        throw '便携包须从空数据目录启动，并带有恢复脚本。'
    }
    $config = @{ webPort = $webPort; appPort = $appPort } | ConvertTo-Json
    $config | Set-Content -LiteralPath (Join-Path $old '便携设置.json') -Encoding utf8NoBOM
    $env:Path = "$env:SystemRoot\System32;$env:SystemRoot;$env:SystemRoot\System32\WindowsPowerShell\v1.0"
    $env:JAVA_HOME = Join-Path $work '空环境'
    if (Get-Command javaw.exe, ffmpeg.exe -ErrorAction SilentlyContinue) { throw '隔离的 PATH 仍包含运行依赖。' }
    $video = Join-Path $old '媒体库\原画 验收.mp4'
    & (Join-Path $old 'portable\ffmpeg\bin\ffmpeg.exe') -nostdin -loglevel error -f lavfi -i 'color=s=160x90:r=24' -t 2 -c:v libx264 $video
    if ($LASTEXITCODE) { throw '包内 FFmpeg 未能生成测试视频。' }
    Start-Portable $old
    $request = Open-Session -Create
    $html = Invoke-WebRequest -Uri "$url/" -NoProxy
    if ($html.Headers.'Content-Type' -notmatch 'text/html') { throw '服务端 JAR 未提供网页。' }
    $download = Join-Path $work '内置.apk'
    Invoke-WebRequest -Uri "$url/assets/app-debug.apk" -NoProxy -OutFile $download
    if ((Get-FileHash -LiteralPath $download).Hash -ne $apkHash) { throw '服务包嵌入的 APK 与构建产物不一致。' }
    $entry = Get-TestVideo $request
    $detail = Invoke-RestMethod -Uri "$url/api/media/$($entry.id)" @request
    if ($detail.probeStatus -ne 'ready' -or $detail.metadata.durationSeconds -lt 1) { throw '包内 FFprobe 未能读取视频。' }
    $favorite = "$url/api/me/favorites/$($entry.id)"
    Invoke-RestMethod -Uri $favorite @request -Method Put -ContentType 'application/json' -Body '{}' | Out-Null
    $backup = Invoke-RestMethod -Uri "$url/api/maintenance/backups" @request -Method Post -ContentType 'application/json' -Body '{}'
    Invoke-RestMethod -Uri $favorite @request -Method Delete | Out-Null
    Invoke-PortableCmd $old '结束VenusStream.cmd'

    # 按说明并排迁移，旧目录及其文件保留用于回退。
    Copy-Item -LiteralPath (Join-Path $old 'data') -Destination $new -Recurse
    Copy-Item -LiteralPath (Join-Path $old '便携设置.json') -Destination $new
    Copy-Item -LiteralPath $video -Destination (Join-Path $new '媒体库')
    $identity = 'data\app-identity.p12'
    Start-Portable $new
    if ((Get-FileHash -LiteralPath (Join-Path $old $identity)).Hash -ne
        (Get-FileHash -LiteralPath (Join-Path $new $identity)).Hash) { throw '迁移未保留设备配对证书。' }

    $request = Open-Session
    $updated = Get-TestVideo $request
    if ($updated.id -ne $entry.id -or $updated.favorite -ne $false) { throw '迁移未保留原媒体 ID 和账户记录。' }
    Invoke-PortableCmd $new '结束VenusStream.cmd'

    $snapshot = Join-Path (Join-Path $new 'data\backups') $backup.name
    if (!(Test-Path -LiteralPath $snapshot -PathType Leaf)) { throw '没有找到本机生成的数据库快照。' }
    Restore-Portable $new $snapshot
    Start-Portable $new
    $request = Open-Session
    $restored = Get-TestVideo $request
    if ($restored.id -ne $entry.id -or $restored.favorite -ne $true) { throw '恢复未还原媒体收藏。' }
    Invoke-PortableCmd $new '结束VenusStream.cmd'
    if (Get-NetTCPConnection -LocalPort $webPort,$appPort -State Listen -ErrorAction SilentlyContinue) {
        throw '结束脚本未释放验收端口。'
    }
    Write-Host '便携 ZIP 启停、内置 APK、媒体探测、并排升级与备份恢复通过。'
} catch {
    foreach ($folder in $old, $new) {
        $log = Join-Path $folder 'data\venusstream-0.2.0.log'
        if (Test-Path -LiteralPath $log) { Get-Content -LiteralPath $log -Tail 20 | Write-Host }
    }
    throw
} finally {
    # 仅结束本次解压路径中的服务，避免停止宿主机上现有实例。
    foreach ($folder in $old, $new) {
        $listener = Get-NetTCPConnection -LocalPort $webPort -State Listen -ErrorAction SilentlyContinue |
            Select-Object -First 1
        if ($listener) {
            $process = Get-CimInstance Win32_Process -Filter "ProcessId = $($listener.OwningProcess)"
            if ($process.ExecutablePath -ieq (Join-Path $folder 'portable\java\bin\javaw.exe')) {
                & (Join-Path $folder '结束VenusStream.cmd')
            }
        }
    }
    $env:Path = $savedPath
    $env:JAVA_HOME = $savedJavaHome
    $resolved = (Resolve-Path -LiteralPath $work).Path
    if ([IO.Path]::GetDirectoryName($resolved) -eq $parent -and
        [IO.Path]::GetFileName($resolved) -match '^venus-smoke-[a-f0-9]{32}$') {
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
}
