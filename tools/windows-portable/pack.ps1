param(
    [Parameter(Mandatory)] [string]$ServerJar,
    [Parameter(Mandatory)] [string]$JavaDirectory,
    [Parameter(Mandatory)] [string]$FfmpegDirectory,
    [Parameter(Mandatory)] [string]$OutputZip
)

$ErrorActionPreference = 'Stop'
$project = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..')).Path
$jar = (Resolve-Path -LiteralPath $ServerJar).Path
$java = (Resolve-Path -LiteralPath $JavaDirectory).Path
$ffmpeg = (Resolve-Path -LiteralPath $FfmpegDirectory).Path
$output = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputZip)
if ([IO.Path]::GetExtension($output) -ine '.zip' -or (Test-Path -LiteralPath $output)) {
    throw '请选择一个尚未存在的 ZIP 输出文件。'
}
foreach ($file in (Join-Path $java 'bin\java.exe'), (Join-Path $java 'bin\javaw.exe'), (Join-Path $java 'bin\keytool.exe'),
    (Join-Path $java 'release'), (Join-Path $ffmpeg 'bin\ffmpeg.exe'), (Join-Path $ffmpeg 'bin\ffprobe.exe'),
    (Join-Path $ffmpeg 'LICENSE'), (Join-Path $ffmpeg 'README.txt')) {
    if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "缺少便携运行时所需文件 $file" }
}
$runtime = [IO.File]::ReadAllText((Join-Path $java 'release'), [Text.Encoding]::UTF8)
if ($runtime -notmatch '(?m)^JAVA_VERSION="21(?:\.|")' -or $runtime -notmatch '(?m)^OS_ARCH="(?:x86_64|amd64)"') {
    throw '需要 Windows x64 版 Java 21 运行时。'
}

Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive = [IO.Compression.ZipFile]::OpenRead($jar)
try {
    foreach ($entry in 'org/springframework/boot/loader/launch/JarLauncher.class',
        'BOOT-INF/classes/static/index.html', 'BOOT-INF/classes/static/assets/app-debug.apk') {
        if (!$archive.GetEntry($entry)) { throw '需要包含网页和安卓安装包的服务端发布 JAR。' }
    }
} finally { $archive.Dispose() }

$parent = [IO.Path]::GetDirectoryName($output)
[IO.Directory]::CreateDirectory($parent) | Out-Null
$stage = [IO.Directory]::CreateDirectory((Join-Path $parent ('.venus-portable-' + [Guid]::NewGuid().ToString('N')))).FullName
$zip = Join-Path $stage 'archive.tmp'
try {
    $root = Join-Path $stage 'VenusStream'
    $server = Join-Path $root 'venus-stream-server\target'
    $tools = Join-Path $root 'portable'
    $ffmpegTarget = Join-Path $tools 'ffmpeg'
    $ffmpegBin = Join-Path $ffmpegTarget 'bin'
    foreach ($directory in $server, $ffmpegBin, (Join-Path $root '媒体库')) {
        [IO.Directory]::CreateDirectory($directory) | Out-Null
    }
    $utf8 = [Text.UTF8Encoding]::new($false)
    $crlf = [string][char]13 + [char]10
    foreach ($name in '启动VenusStream.cmd', '结束VenusStream.cmd', '管理VenusStream.cmd', '切换VenusStream资源库.cmd',
        '恢复VenusStream.cmd') {
        # Windows 命令处理器需要 CRLF，源文件的检出方式不影响成品。
        $script = [IO.File]::ReadAllText((Join-Path $project $name), [Text.Encoding]::UTF8)
        [IO.File]::WriteAllText((Join-Path $root $name), ($script -replace '\r?\n', $crlf), $utf8)
    }
    Copy-Item -LiteralPath $jar -Destination (Join-Path $server 'venus-stream-server-0.2.0.jar')
    Copy-Item -LiteralPath $java -Destination (Join-Path $tools 'java') -Recurse
    Copy-Item -LiteralPath (Join-Path $ffmpeg 'bin\ffmpeg.exe'), (Join-Path $ffmpeg 'bin\ffprobe.exe') -Destination $ffmpegBin
    Copy-Item -LiteralPath (Join-Path $ffmpeg 'LICENSE'), (Join-Path $ffmpeg 'README.txt') -Destination $ffmpegTarget
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'settings.ps1') -Destination $tools
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot '使用说明.txt') -Destination $root
    [IO.File]::WriteAllText((Join-Path $root '便携设置.json'), "{`r`n  `"webPort`": 8090,`r`n  `"appPort`": 8091`r`n}`r`n",
        [Text.UTF8Encoding]::new($false))
    [IO.Compression.ZipFile]::CreateFromDirectory($root, $zip, [IO.Compression.CompressionLevel]::Optimal, $true)
    [IO.File]::Move($zip, $output)
    Get-Item -LiteralPath $output
} finally {
    $resolved = (Resolve-Path -LiteralPath $stage).Path
    if ([IO.Path]::GetDirectoryName($resolved) -eq $parent -and
        [IO.Path]::GetFileName($resolved) -match '^\.venus-portable-[a-f0-9]{32}$') {
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
}
