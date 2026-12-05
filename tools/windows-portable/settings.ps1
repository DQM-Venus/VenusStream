function Get-VenusPortableSettings([string]$root) {
    $tools = Join-Path $root 'portable'
    $data = Join-Path $root 'data'
    $file = Join-Path $root '便携设置.json'
    $config = if (Test-Path -LiteralPath $file -PathType Leaf) {
        [IO.File]::ReadAllText($file, [Text.Encoding]::UTF8) | ConvertFrom-Json -ErrorAction Stop
    }
    $webPort = if ($null -ne $config.webPort) { $config.webPort } else { 8090 }
    $appPort = if ($null -ne $config.appPort) { $config.appPort } else { 8091 }
    if ($webPort -isnot [ValueType] -or $appPort -isnot [ValueType] -or
        "$webPort" -notmatch '^\d+$' -or "$appPort" -notmatch '^\d+$' -or
        $webPort -lt 1 -or $webPort -gt 65535 -or $appPort -lt 1 -or $appPort -gt 65535 -or $webPort -eq $appPort) {
        throw '便携设置中的网页端口和 App 端口必须是两个不同的整数，范围为 1 至 65535。'
    }
    $rootFile = Join-Path $data 'media-root.txt'
    $mediaRoot = if (Test-Path -LiteralPath $rootFile -PathType Leaf) {
        [IO.File]::ReadAllText($rootFile, [Text.Encoding]::UTF8)
    } else { '媒体库' }
    if (-not [IO.Path]::IsPathRooted($mediaRoot)) { $mediaRoot = Join-Path $root $mediaRoot }
    $mediaRoot = [IO.Path]::GetFullPath($mediaRoot)
    [PSCustomObject]@{
        root = $root
        data = $data
        rootFile = $rootFile
        mediaRoot = $mediaRoot
        jar = Join-Path $root 'venus-stream-server\target\venus-stream-server-0.2.0.jar'
        java = Join-Path $tools 'java\bin\java.exe'
        javaw = Join-Path $tools 'java\bin\javaw.exe'
        ffmpeg = Join-Path $tools 'ffmpeg\bin\ffmpeg.exe'
        ffprobe = Join-Path $tools 'ffmpeg\bin\ffprobe.exe'
        webPort = [int]$webPort
        appPort = [int]$appPort
    }
}

function Write-VenusPortableMediaRoot($portable, [string]$path) {
    $prefix = $portable.root.TrimEnd('\', '/') + '\'
    if ($path.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)) {
        $path = $path.Substring($prefix.Length)
    }
    $temporary = Join-Path $portable.data ('media-root-' + [Guid]::NewGuid().ToString('N') + '.tmp')
    try {
        [IO.File]::WriteAllText($temporary, $path, [Text.UTF8Encoding]::new($false))
        if ([IO.File]::Exists($portable.rootFile)) {
            [IO.File]::Replace($temporary, $portable.rootFile, [NullString]::Value)
        } else {
            [IO.File]::Move($temporary, $portable.rootFile)
        }
    } finally {
        if ([IO.File]::Exists($temporary)) { [IO.File]::Delete($temporary) }
    }
}

function Assert-VenusPortableRunning($portable) {
    $listeners = @(Get-NetTCPConnection -LocalPort $portable.webPort -State Listen -ErrorAction SilentlyContinue |
        Select-Object -ExpandProperty OwningProcess -Unique)
    $pattern = '(?i)(?:^|\s)-jar\s+(?:"{0}"|{0})(?=\s|$)' -f [regex]::Escape($portable.jar)
    foreach ($processId in $listeners) {
        $owner = Get-CimInstance Win32_Process -Filter ('ProcessId = ' + $processId)
        if ($owner -and $owner.CommandLine -match $pattern) { return }
    }
    throw '请先使用本目录里的启动脚本运行 VenusStream 便携版。'
}
