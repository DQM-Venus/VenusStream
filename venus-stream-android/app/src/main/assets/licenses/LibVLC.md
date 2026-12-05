# LibVLC

VenusStream Android 使用 VideoLAN 发布的 `org.videolan.android:libvlc-all:3.7.8`。库文件采用上游原始构建，由 VideoLAN 及其贡献者持有版权，按 GNU LGPL 2.1 许可分发。完整许可证见 [LGPL-2.1.txt](LGPL-2.1.txt)。

- [上游 Maven 组件](https://central.sonatype.com/artifact/org.videolan.android/libvlc-all/3.7.8)
- [LibVLC JNI 源码、安卓补丁与构建脚本](https://code.videolan.org/videolan/libvlcjni/-/tree/0c32e70aff29b01a67f5c734f9f7fd72070bbe7b)
- [VLC 核心的基础提交](https://code.videolan.org/videolan/vlc/-/tree/84177b2273abc5c4300234e6e18b55a4d2dd5a03)
- [与安装包一起发布的源码归档](https://github.com/DQM-Venus/VenusStream/releases/download/v1.5.4/LibVLC-3.7.8-Sources.zip)

可以按 LGPL 条款修改或替换 LibVLC，也可以调试这些修改。替换时按上游说明构建 AAR，在 `venus-stream-android/app/build.gradle` 中将 LibVLC 的 Maven 依赖替换为该 AAR，再按项目 README 使用 Gradle 重新构建和签名 APK。
