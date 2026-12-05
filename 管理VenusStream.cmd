@echo off
setlocal EnableExtensions DisableDelayedExpansion
chcp 65001 >nul
set "VENUS_MANAGE_SCRIPT=%~f0"
powershell.exe -NoLogo -NoProfile -STA -Command "try { $source = [IO.File]::ReadAllText($env:VENUS_MANAGE_SCRIPT, [Text.Encoding]::UTF8); $parts = $source -split '\r?\n:VENUS_POWERSHELL\r?\n', 2; if ($parts.Count -ne 2) { throw '管理脚本内容不完整。' }; & ([scriptblock]::Create($parts[1])) } catch { [Console]::Error.WriteLine($_.Exception.Message); exit 1 }"
if errorlevel 1 (
    echo.
    echo 请按任意键关闭窗口。
    pause >nul
    exit /b 1
)
exit /b 0
:VENUS_POWERSHELL
$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $env:VENUS_MANAGE_SCRIPT
$portableSettings = Join-Path $project 'portable\settings.ps1'
$portable = $null
if (Test-Path -LiteralPath $portableSettings -PathType Leaf) {
    . ([scriptblock]::Create([IO.File]::ReadAllText($portableSettings, [Text.Encoding]::UTF8)))
    $portable = Get-VenusPortableSettings $project
    Assert-VenusPortableRunning $portable
}
$port = if ($portable) { $portable.webPort } else { 8090 }
$base = "http://127.0.0.1:$port"
$session = New-Object Microsoft.PowerShell.Commands.WebRequestSession
if ($portable) { $session.Proxy = [Net.GlobalProxySelection]::GetEmptyWebProxy() }
$csrf = @{}

function Invoke-Manage([string]$Path, [string]$Method = 'GET', $Data = $null) {
    $arguments = @{ Uri = "$base$Path"; Method = $Method; WebSession = $session; Headers = $csrf; TimeoutSec = 10; UseBasicParsing = $true }
    if ($null -ne $Data) {
        $arguments.ContentType = 'application/json; charset=UTF-8'
        $arguments.Body = [Text.Encoding]::UTF8.GetBytes(($Data | ConvertTo-Json -Compress))
    }
    Invoke-RestMethod @arguments
}

function Login {
    $state = Invoke-Manage '/api/auth/session'
    $csrf['X-CSRF-TOKEN'] = $state.csrf
    if (-not $state.configured) { Write-Host '首次启动，请创建电脑端管理员账户。' }
    $name = Read-Host '电脑端管理员用户名'
    $secret = Read-Host '电脑端管理员密码（创建时至少 10 个字符）' -AsSecureString
    $password = [Net.NetworkCredential]::new('', $secret).Password
    try {
        if (-not $state.configured) { Invoke-Manage '/api/auth/setup' 'POST' @{ username = $name; password = $password } | Out-Null }
        $form = 'username={0}&password={1}' -f [Uri]::EscapeDataString($name), [Uri]::EscapeDataString($password)
        $arguments = @{ Uri = "$base/api/auth/login"; Method = 'POST'; Body = $form; WebSession = $session
            ContentType = 'application/x-www-form-urlencoded; charset=UTF-8'; Headers = $csrf; TimeoutSec = 10; UseBasicParsing = $true }
        Invoke-RestMethod @arguments | Out-Null
    } finally {
        $secret.Dispose()
        $password = $null
        $form = $null
    }
    $state = Invoke-Manage '/api/auth/session'
    if (!$state.username) { throw '未登录。' }
    $csrf['X-CSRF-TOKEN'] = $state.csrf
}

function Show-Pairing {
    $addresses = @(Get-NetIPAddress -AddressFamily IPv4 -AddressState Preferred -ErrorAction SilentlyContinue |
        Where-Object { $_.IPAddress -match '^(10\.|172\.(1[6-9]|2\d|3[01])\.|192\.168\.)' } |
        Sort-Object InterfaceAlias)
    if (!$addresses.Count) { throw '电脑还没有局域网 IPv4 地址，请先连接 Wi-Fi 或网线。' }
    [int]$index = 1
    if ($addresses.Count -gt 1) {
        for ($i = 0; $i -lt $addresses.Count; $i++) {
            Write-Host ('{0}. {1}  {2}' -f ($i + 1), $addresses[$i].IPAddress, $addresses[$i].InterfaceAlias)
        }
        if (![int]::TryParse((Read-Host '选择与手机或平板同网的地址编号'), [ref]$index) -or
            $index -lt 1 -or $index -gt $addresses.Count) { return }
    }
    $offer = Invoke-Manage '/api/app/admin/pairing' 'POST' @{ address = $addresses[$index - 1].IPAddress }
    Add-Type -AssemblyName System.Windows.Forms
    Add-Type -AssemblyName System.Drawing
    $bytes = [Convert]::FromBase64String($offer.qrPng)
    $stream = [IO.MemoryStream]::new($bytes)
    $bitmap = [Drawing.Image]::FromStream($stream)
    $dialog = New-Object Windows.Forms.Form
    try {
        $dialog.Text = 'VenusStream 设备配对'
        $dialog.StartPosition = 'CenterScreen'
        $dialog.ClientSize = [Drawing.Size]::new(420, 470)
        $dialog.FormBorderStyle = 'FixedDialog'
        $dialog.MaximizeBox = $false
        $label = New-Object Windows.Forms.Label
        $label.Text = '在手机或平板的 VenusStream App 中扫码，有效期 5 分钟。'
        $label.TextAlign = 'MiddleCenter'
        $label.SetBounds(10, 10, 400, 36)
        $picture = New-Object Windows.Forms.PictureBox
        $picture.Image = $bitmap
        $picture.SizeMode = 'Zoom'
        $picture.SetBounds(30, 43, 360, 360)
        $copy = New-Object Windows.Forms.Button
        $copy.Text = '复制配对链接'
        $copy.SetBounds(120, 417, 180, 34)
        $copy.Add_Click({ [Windows.Forms.Clipboard]::SetText($offer.link); $copy.Text = '已复制' }.GetNewClosure())
        $dialog.Controls.Add($label)
        $dialog.Controls.Add($picture)
        $dialog.Controls.Add($copy)
        [void]$dialog.ShowDialog()
    } finally {
        $dialog.Dispose()
        $bitmap.Dispose()
        $stream.Dispose()
    }
}

function Show-Devices {
    $devices = @(Invoke-Manage '/api/app/admin/devices')
    if (!$devices.Count) { Write-Host '暂无已绑定的设备。'; return }
    for ($i = 0; $i -lt $devices.Count; $i++) {
        $date = [DateTimeOffset]::FromUnixTimeMilliseconds($devices[$i].createdAt).ToLocalTime().ToString('yyyy-MM-dd HH:mm')
        Write-Host ('{0}. {1}  {2}' -f ($i + 1), $devices[$i].name, $date)
    }
    [int]$index = 0
    $choice = Read-Host '输入要解绑的设备编号，直接回车返回'
    if (![int]::TryParse($choice, [ref]$index) -or $index -lt 1 -or $index -gt $devices.Count) { return }
    $device = $devices[$index - 1]
    if ((Read-Host "解除设备 $($device.name) 的绑定？输入 Y 确认") -eq 'Y') {
        Invoke-Manage "/api/app/admin/devices/$($device.id)" 'DELETE' | Out-Null
        Write-Host '设备已解绑。'
    }
}

try {
    Login
} catch {
    Write-Host '无法登录电脑端。请先启动新版 VenusStream，并核对管理员账户。' -ForegroundColor Red
    exit 1
}

while ($true) {
    Write-Host ''
    Write-Host 'VenusStream 电脑端管理'
    Write-Host '1  生成设备配对二维码'
    Write-Host '2  查看或解绑设备'
    Write-Host '3  重新扫描媒体目录'
    Write-Host '4  备份媒体库记录'
    Write-Host '5  打开媒体目录'
    Write-Host '0  退出'
    try {
        switch (Read-Host '请选择') {
            1 { Show-Pairing }
            2 { Show-Devices }
            3 { Invoke-Manage '/api/library/scan' 'POST' @{} | Out-Null; Write-Host '已提交扫描。' }
            4 { Invoke-Manage '/api/maintenance/backups' 'POST' @{} | Out-Null; Write-Host '数据库备份已创建。' }
            5 {
                if ($portable) { $folder = $portable.mediaRoot }
                else {
                    $folder = [Environment]::GetEnvironmentVariable('VENUS_MEDIA_ROOT', 'User')
                    if (!$folder) { $folder = $env:VENUS_MEDIA_ROOT }
                }
                if (!$folder -or !(Test-Path -LiteralPath $folder -PathType Container)) { throw '没有找到已配置的媒体目录。' }
                Invoke-Item -LiteralPath $folder
            }
            0 { exit 0 }
        }
    } catch {
        $detail = $_.ErrorDetails.Message
        if ($detail) {
            try { $detail = ($detail | ConvertFrom-Json).detail } catch { $detail = $null }
        }
        if (!$detail) { $detail = '操作失败。请确认服务已启动并已更新到支持原生 App 的版本。' }
        Write-Host $detail -ForegroundColor Red
    }
}
