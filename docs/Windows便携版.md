# Windows 便携版

从 [GitHub Releases](https://github.com/DQM-Venus/VenusStream/releases) 选择同时提供 Windows x64 便携 ZIP 和安卓 APK 的版本。完整解压到可写目录后，双击 `启动VenusStream.cmd`。首次配对流程见[项目首页](../README.md#下载与首次配置)。

## 保留数据升级

1. 在旧版双击 `管理VenusStream.cmd`，选择「备份媒体库记录」。如果刚改过资源库，先等旧版完成切换和扫描。
2. 双击旧版的 `结束VenusStream.cmd`，把新 ZIP 解压到另一个目录。
3. 在新目录**第一次启动前**，把旧目录的整个 `data` 文件夹和 `便携设置.json` 复制到新版根目录。数据库、配对证书、已绑定设备、收藏和进度一起迁移。
4. 默认资源库或自定义资源库位于旧包内部时，把媒体复制到新目录内相同的相对路径。指向包外的媒体目录继续使用原路径。
5. 启动新版，确认能用原账户登录，并检查资源库、收藏、进度和安卓连接。需要回退时，结束新版，再从保留的旧目录启动。旧目录保留的是升级前的状态。

## 恢复数据库

快照位于 `data\backups`。它保存账户、设备记录、索引、收藏和进度。整机迁移时还应保留 `data\app-identity.p12` 和资源库配置，安卓 App 会用配对时的证书核对服务器。

1. 双击 `结束VenusStream.cmd`。
2. 双击 `恢复VenusStream.cmd`，选中要恢复的 SQLite 快照，核对目标数据目录，然后输入 `RESTORE`。
3. 恢复会先检验快照，再备份当前数据库。完成后双击启动，确认记录已恢复。

早期的 v1.5.3 便携包可以在解压目录中使用其自带的 Java 执行同一恢复流程。停止服务后，把示例中的快照路径改为实际文件。

```powershell
& '.\portable\java\bin\java.exe' -jar '.\venus-stream-server\target\venus-stream-server-0.2.0.jar' --restore-db '.\data' '.\data\backups\实际快照.sqlite'
```

## 便携包构建

先按[从源码构建](../README.md#从源码构建)准备 APK、网页和服务端 JAR。在仓库根目录的 PowerShell 7 中执行下面的命令，替换运行时解压路径和输出文件名。

```powershell
./tools/windows-portable/pack.ps1 -ServerJar ./venus-stream-server/target/venus-stream-server-0.2.0.jar -JavaDirectory 'D:/工具/Zulu21' -FfmpegDirectory 'D:/工具/ffmpeg-essentials' -OutputZip 'D:/发布/VenusStream-Windows-x64.zip'
./tools/windows-portable/smoke.ps1 -Zip 'D:/发布/VenusStream-Windows-x64.zip' -AndroidApk ./venus-stream-android/app/build/outputs/apk/debug/app-debug.apk
```

GitHub Actions 会在 Windows 上构建 APK 和网页、执行服务端测试、校验并打包运行时，再验收 ZIP 的启动、内置 APK、媒体探测、迁移和恢复。手动运行工作流后，可以从该次运行的产物下载验收 ZIP 和 SHA-256 文件。公开 Release 仍沿用项目现有的 APK 签名和发布流程。
