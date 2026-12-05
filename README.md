# VenusStream

VenusStream 是运行在 Windows 上的私人媒体库。安卓手机和平板使用同一个原生 App，按电脑目录浏览媒体，共享收藏、历史和播放进度。迁移期间也可以继续使用网页。

## 下载与首次配置

在 [GitHub Releases](https://github.com/DQM-Venus/VenusStream/releases) 下载最新版 **安卓 APK**。电脑可下载 [Windows x64 便携 ZIP](https://github.com/DQM-Venus/VenusStream/releases/tag/v1.5.3)，适用于 Windows 10 或 11 x64，已内置 Java 21、FFmpeg 和 FFprobe。

1. 完整解压 ZIP，双击 `启动VenusStream.cmd`，在电脑网页上创建管理员账户。
2. 把文件放入包内的 `媒体库`，也可以双击 `切换VenusStream资源库.cmd` 选择已有目录。
3. 手机或平板与电脑接入同一局域网。双击电脑上的 `管理VenusStream.cmd`，选「生成设备配对二维码」，再用安卓 App 扫码。
4. 双击 `结束VenusStream.cmd` 停止服务。

已有便携版的用户可按[保留数据升级与恢复](docs/Windows便携版.md)迁移账户、设备配对、收藏和进度。

## 从源码启动

开发或自定义构建可按[从源码构建](#从源码构建)生成服务端发布包。

在 Windows 上双击 [启动 VenusStream.cmd](启动VenusStream.cmd)，即可用已保存的配置启动服务并打开本机网页。同一局域网的设备可以通过电脑的局域网 IPv4 地址访问。服务已运行时，脚本直接打开网页。
双击 [结束 VenusStream.cmd](结束VenusStream.cmd) 可关闭本机服务。

双击 [切换 VenusStream 资源库.cmd](切换VenusStream资源库.cmd) 可重新选择资源库根目录。选好目录后按回车，默认清空收藏、播放历史、播放进度和阅读进度。输入 K 保留同一文件可重新关联的记录，输入 C 取消。服务会备份原媒体库记录，重启并扫描新目录。账户和已配对设备可以继续使用，新目录的可写范围需重新选择。

运行需要 Java 21。安装 FFprobe 用于提取影片参数，安装 FFmpeg 用于生成缩略图。两者可放入 PATH，也可分别通过 `venus.ffprobe` 和 `venus.ffmpeg` 指定 Windows 可执行文件。

```powershell
java -jar .\venus-stream-server-0.2.0.jar `
  '--venus.media-root=E:/资料/我的影片' `
  '--venus.data-dir=C:/VenusStreamData' `
  '--venus.ffprobe=C:/工具/ffmpeg/bin/ffprobe.exe' `
  '--venus.ffmpeg=C:/工具/ffmpeg/bin/ffmpeg.exe'
```

如果已有 `VENUS_MEDIA_ROOT`、`VENUS_DATA_DIR`、`VENUS_FFPROBE`、`VENUS_FFMPEG` 用户环境变量，也可以直接双击新版本 JAR。随后在运行服务的电脑上打开 [VenusStream](http://127.0.0.1:8090/) 并创建单账户。

影片库中的文件可以浏览、播放和下载。需要上传或创建文件夹时，在本机登录后进入选定的归档子目录，点击「设为可写文件夹」。上传操作仅在选定目录及其下级生效，重新选定会替换写入范围。

## 浏览、传输与观看

- 目录保留原层级及空目录。顶部面包屑可返回上级。可切换列表和网格，按名称、修改时间、大小或时长排序，也可在任何目录搜索全库。
- 视频缩略图依次使用同名封面、内嵌封面和 FFmpeg 抽帧。影片旁的 JPEG、PNG、WebP 图片可以使用同名、`-thumb` 或 `-poster`。音频和文件夹显示类型图标。
- 「下载原文件」保留文件名和原始内容。上传接受不超过 64 GiB 的 MP4、MKV、MOV、TS、MTS、M2TS、M4V、WebM、AVI、MPG、MPEG 和下文所列音频格式，可暂停和继续。刷新网页后，重新选择同一个文件和目标目录即可尝试续传。发布期间需要容纳上传缓存和校验副本，请为大文件预留相应空间。同名冲突时改名后再选择。
- 网页播放器自动保存进度，跨设备使用「继续观看」。视频在当前目录内按文件名自然排序，可选择上一个或下一个。播完后默认等待八秒再播放下一个，倒计时时可立即播放或取消，也可关闭此浏览器的自动续播。也可在影片详情里手动记录 MX Player 的观看位置或者标为已看。复制给 MX Player 的原画链接有效期为 12 小时。
- 可复用原画的影片默认尝试「原画 · 兼容音轨」。播放器的「播放信息」显示当前处理方式、实际画面规格、排队和缓冲情况、降档原因，并可设置此浏览器的起播档位。选择音轨、切换原画或兼容档位、切换横竖屏均在播放器内。兼容流由 FFmpeg 按需生成，优先使用 NVIDIA 硬件编解码，缓存上限为 8 GiB。
- 服务会跟踪归档目录的变化。已入库的文件在同一 Windows 卷内改名或移位后，识别成功时沿用原收藏和进度。跨盘移动或存在多个匹配时，在本机打开「账户」→「媒体库维护」→「重新关联文件」，选择缺失条目和已入库的目标文件。

## 收听音频

- 支持 WAV（.wav）、MP3（.mp3）、FLAC（.flac）、M4A（.m4a）、AAC（.aac）、Ogg 音频（.ogg、.oga）和 Opus（.opus）。全部按源文件格式串流，浏览器按实际编码解码。M4A 里的 ALAC 可下载原文件后使用本地播放器。
- 音频页提供拖动进度、倍速控制、续听和上一首或下一首。同目录曲目按名称自然排序。离开详情后，可在底部播放器暂停或返回字幕。
- 字幕默认居中跟随，手动滚动后可用「回到当前句」恢复。选择「展开字幕」可进入阅读模式。
- 播放有字幕的音轨后，可从详情或底部播放条打开「字幕小窗」。站内小窗跟随浏览。支持文档画中画的桌面浏览器还可选择「桌面置顶」，主标签页需保持打开。
- 支持 VTT、SRT、ASS 和 LRC。把字幕放在音轨旁，优先识别 `音轨.wav.vtt` 或 `音轨.mp3.vtt`，也可使用 `音轨.vtt`、`音轨.zh-CN.srt` 等名称。播放时高亮字幕，点击一行可跳转。ASS 在音频页以对白和换行呈现，LRC 支持多时间戳和偏移。
- 支持视频画中画的安卓浏览器可在播放音频时直接打开「字幕画中画」，音频继续按原格式播放。浏览器受限时，音频详情会提供站内字幕小窗和安卓字幕伴侣 APK。伴侣使用同一个账户登录，支持系统画中画的 Android 8 及以上设备可在切回浏览器后继续看字幕。

## 安卓手机和平板

1. 双击 [启动VenusStream.cmd](启动VenusStream.cmd)，再双击 [管理VenusStream.cmd](管理VenusStream.cmd)，使用已有电脑端账户登录。首次安装可以在管理工具中创建账户。
2. 安装 [GitHub Releases](https://github.com/DQM-Venus/VenusStream/releases/latest) 中的安卓 APK。让手机或平板与电脑连接同一个局域网。
3. 电脑管理工具选择「生成设备配对二维码」，在 App 中扫码。也可在电脑上复制配对链接，并在 App 中粘贴。二维码五分钟内一次有效。

配对完成后，App 通过 TCP 8091 的 HTTPS 入口自动连接。电脑 IP 变动时，在 App 的「设置」中更新地址。需要取消设备权限时，在电脑管理工具中查看并解绑设备。管理工具也可提交扫描、创建备份和打开媒体目录。用 Windows 文件资源管理器上传、移动或创建目录后，可以等待自动扫描或在管理工具中手动触发。

- 视频画面左侧上下滑调亮度，右侧上下滑调媒体音量。横向滑动调整进度，松手后跳转。左右双击跳转 15 秒，长按临时以 2 倍速播放。播放控制栏可锁定手势、切换画面适应方式和全屏。
- 原画播放 ProRes 时使用内嵌的 LibVLC 软解，其他视频使用 Media3。画质有「原画」「兼容」「流畅」三档，由用户手动选择。
- 「播放设置」中的「播放诊断」显示源视频规格、解码方式、缓冲和掉帧信息。
- 全屏默认跟随重力，可在播放设置中单独选横屏或竖屏，退出全屏恢复系统方向设置。
- 「用本机播放器打开原片」会让系统选择支持的播放器，并通过局域网按需读取原文件。可以拖动进度，也可以在原生解码失败时使用这个入口。
- 音频页在手机上单栏显示字幕和播放控制，在平板宽屏上分栏显示。点字幕行可跳转，手动滚动后点准星图标回到当前句。字幕面板可选 SRT、ASS、VTT、LRC 轨道，也可每次提前或延后 0.25 秒。
- 音频控制区的小窗口图标打开系统字幕画中画，显示器图标打开「桌面歌词」。桌面歌词首次使用时需要在 Android 设置中允许 VenusStream 显示在其他应用上层。歌词条可拖动，点文字返回播放器，点关闭只收起歌词条，音频继续播放。
- Android 1.4 起可在目录里打开 JPG、JPEG、PNG、WebP、GIF、ZIP、CBZ、TXT、MD 和 LOG。升级服务端后重新扫描，文件会显示在原有的目录中。
- 图片支持同目录切图和缩放。CBZ、纯图片 ZIP 和图片型 EPUB 打开漫画阅读器，混合 ZIP 先展示内部目录。漫画可切换阅读方向、长条模式和宽屏双页，文本可调字号、行距、行宽、主题和编码。漫画与文本的进度同步在「继续阅读」。
- EPUB 漫画沿用书内阅读顺序并显示原图。当前覆盖未加密的图片型 EPUB。纯文字排版、矢量页面和加密内容暂未支持。

如果 App 连不上电脑，先检查是否在同一子网。以管理员身份运行启动脚本，会为 TCP 8091 建立 Windows 专用网络的入站规则。

手机和平板实机验收后，可在 Windows 用户环境变量中设置 `VENUS_WEB_RETIRED=true`，结束并重新启动服务。此时网页入口关闭，TCP 8090 只接受电脑本机的管理请求。删除该变量再重启可以恢复网页。

## 迁移期间使用网页

启动脚本默认开放 TCP 8090。平板和电脑连到同一家庭网络后，在平板浏览器打开 `http://电脑的局域网IPv4地址:8090/`。电脑地址可在启动输出或 `ipconfig` 中查看。首次创建账户和设置可写目录需通过电脑上的 [本机入口](http://127.0.0.1:8090/) 完成，平板使用同一个账户登录。

以管理员身份运行启动脚本可创建 Windows 专用网络的入站规则，仅允许本地 IPv4 子网通过有线或无线网卡连接 VenusStream。如果家庭网络在 Windows 中设为公用网络，可为当前网卡和子网单独配置 TCP 8090 入站规则。局域网 HTTP 未加密，适用于受信任的家庭网络。

需要加密连接时，可使用覆盖家用主机域名或 IP 且由设备信任的证书，单独启动 Spring Boot HTTPS。以 PKCS#12 证书为例，在当前 PowerShell 进程提供证书密码 `SERVER_SSL_KEY_STORE_PASSWORD`，并加入以下启动参数。

```powershell
'--server.address=192.168.1.10'
'--server.port=8443'
'--server.ssl.enabled=true'
'--server.ssl.key-store=file:C:/VenusStream/tls/server.p12'
'--server.ssl.key-store-type=PKCS12'
```

将示例地址换成 Windows 主机的实际局域网 IP，Windows 防火墙仅向专用网络的本地子网开放 TCP 8443。平板在浏览器中打开对应的 HTTPS 地址，使用与电脑相同的账户。采用局域网地址绑定时，电脑也从对应的 HTTPS 地址访问。可写范围管理在本机回环入口完成。

## 从源码构建

1. 安装 Android SDK Platform 36 和 Build Tools 35.0.0，在 `venus-stream-android` 执行 `.\gradlew.bat --console=plain :app:assembleDebug`。LibVLC 的许可、对应源码和替换构建方式见 [LibVLC 许可说明](venus-stream-android/app/src/main/assets/licenses/LibVLC.md)。
2. 在 `venus-stream-web` 执行 `npm.cmd ci` 和 `npm.cmd run build`。
3. 在 `venus-stream-server` 执行 `.\mvnw.cmd verify -Prelease`。发布包位于 `venus-stream-server/target/venus-stream-server-0.2.0.jar`，包括网页和安卓安装包。

Windows 便携包的构建、验收和发布产物说明见[便携包构建](docs/Windows便携版.md#便携包构建)。

开发时 Vite 默认将 `/api` 代理到本机 8090。

在 Windows 上重新打包前，请先双击 [结束 VenusStream.cmd](结束VenusStream.cmd) 释放发布包。若启动器提示有待安装的新版，先运行结束脚本，再双击启动文件。启动器会替换发布包并打开网页。

从 v0.1.0 升级前，用 SQLite 备份功能保存当前数据目录中的 `venusstream.sqlite`。首次启动会迁移索引，并根据现有相对路径建立目录条目，保留影片 ID。需要回滚到旧服务时，先退出 v0.2.0，再用备份数据库和旧 JAR 启动。

## 备份与恢复

服务每隔约一天自动创建一份数据库快照，保留最近七份自动快照。在本机打开「账户」→「媒体库维护」可查看快照并手动备份。数据库升级前也会创建一份快照。快照位于数据目录的 `backups` 子目录，包含账户、索引、收藏、历史和进度。归档媒体与播放缓存仍在原目录。

恢复时先双击 [结束 VenusStream.cmd](结束VenusStream.cmd)，再双击 [恢复 VenusStream.cmd](恢复VenusStream.cmd) 选择快照，输入 `RESTORE` 确认。脚本会先校验快照，再为当前数据库创建一份恢复前备份。恢复成功后可重新运行启动脚本。

要恢复切换前的资源库，先切回原根目录，再选择对应的切换前备份。切换过程中断时，再次运行启动脚本可以继续切换。

[技术方案](docs/技术方案.md)
