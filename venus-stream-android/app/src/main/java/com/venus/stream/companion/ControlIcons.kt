package com.venus.stream.companion

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

internal object ControlIcons {
    val Pause = lineIcon("暂停", "M9,5 L9,19 M15,5 L15,19", 2.8f)
    val Stop = lineIcon("停止", "M6,6 H18 V18 H6 Z")
    val Subtitle = lineIcon("字幕", "M4,5.5 H20 Q21,5.5 21,7 V17 Q21,18.5 20,18.5 H4 Q3,18.5 3,17 V7 Q3,5.5 4,5.5 Z M10,10 H7 V14 H10 M17,10 H14 V14 H17")
    val Fullscreen = lineIcon("全屏", "M9,4 H4 V9 M15,4 H20 V9 M20,15 V20 H15 M4,15 V20 H9")
    val ExitFullscreen = lineIcon("退出全屏", "M4,9 H9 V4 M15,4 V9 H20 M20,15 H15 V20 M9,20 V15 H4")
    val Picture = lineIcon("画中画", "M4,5 H20 Q21,5 21,6 V18 Q21,19 20,19 H4 Q3,19 3,18 V6 Q3,5 4,5 Z M12,12 H18 V16 H12 Z")
    val ImageFile = lineIcon("图片", "M4,4 H20 V20 H4 Z M4,17 L9,12 L13,16 L16,13 L20,17 M14,8 H15")
    val ArchiveFile = lineIcon("压缩包", "M4,6 H20 V20 H4 Z M3,6 V3 H21 V6 M9,11 H15")
    val TextFile = lineIcon("文本", "M6,3 H15 L19,7 V21 H6 Z M15,3 V8 H19 M9,12 H16 M9,16 H16")
    val Book = lineIcon("漫画", "M12,6 Q9,3 3,4 V19 Q9,18 12,21 Q15,18 21,19 V4 Q15,3 12,6 V21")
    val Download = lineIcon("下载", "M12,3 V15 M7,10 L12,15 L17,10 M4,16 V21 H20 V16")
    val Select = lineIcon("多选", "M8,4 H20 V16 M4,8 H16 V20 H4 Z M7,14 L9,16 L13,11")
    val Info = lineIcon("详情", "M12,3 A9,9 0 1,1 12,21 A9,9 0 1,1 12,3 M12,10 V16 M12,7 V7.1")
    val Previous = lineIcon("上一项", "M6,5 V19 M18,5 L8,12 L18,19 Z")
    val Next = lineIcon("下一项", "M18,5 V19 M6,5 L16,12 L6,19 Z")
    val Queue = lineIcon("播放队列", "M4,5 H20 M4,10 H20 M4,15 H11 M4,20 H11 M15,14 L21,17 L15,21 Z")
    val OriginalSize = lineIcon("原图", "M4,10 V4 H10 M14,4 H20 V10 M20,14 V20 H14 M10,20 H4 V14 M10,10 H14 V14 H10 Z")
    val Lyrics = lineIcon("桌面歌词", "M4,5 H20 Q21,5 21,6 V15 Q21,16 20,16 H4 Q3,16 3,15 V6 Q3,5 4,5 Z M8,9 H16 M10,12 H14 M12,16 V20 M8,20 H16")
    val Follow = lineIcon("返回当前句", "M12,2 V6 M12,18 V22 M2,12 H6 M18,12 H22 M18,12 A6,6 0 1,1 6,12 A6,6 0 1,1 18,12 M12,11.5 V12.5")
    val Earlier = lineIcon("提前", "M6,12 H18")
    val Later = lineIcon("延后", "M6,12 H18 M12,6 V18")
    val Lock = lineIcon("锁定", "M7,10 H17 Q18,10 18,11 V19 H6 V11 Q6,10 7,10 Z M9,10 V7 A3,3 0 0,1 15,7 V10 M12,14 V16")
    val Unlock = lineIcon("解锁", "M7,10 H17 Q18,10 18,11 V19 H6 V11 Q6,10 7,10 Z M9,10 V7 A3,3 0 0,1 15,7 M12,14 V16")
    val Brightness = lineIcon("亮度", "M12,3 V5 M12,19 V21 M3,12 H5 M19,12 H21 M5.6,5.6 L7,7 M17,17 L18.4,18.4 M5.6,18.4 L7,17 M17,7 L18.4,5.6 M12,8 A4,4 0 1,1 12,16 A4,4 0 1,1 12,8 Z")
    val Volume = lineIcon("音量", "M4,9 H7 L12,5 V19 L7,15 H4 Z M15,9 Q18,12 15,15 M17,6 Q23,12 17,18")
    val Mute = lineIcon("静音", "M4,9 H7 L12,5 V19 L7,15 H4 Z M16,10 L20,14 M20,10 L16,14")
    val Back = lineIcon("后退", "M8,4 L4,8 L8,12 M4,8 H14 Q20,8 20,14 Q20,20 14,20 H9")
    val Forward = lineIcon("前进", "M16,4 L20,8 L16,12 M20,8 H10 Q4,8 4,14 Q4,20 10,20 H15")
    val Seek = lineIcon("进度", "M4,12 H20 M7,9 L4,12 L7,15 M17,9 L20,12 L17,15 M12,7 V17")
    val Speed = lineIcon("倍速", "M4,17 A8,8 0 1,1 20,17 M12,14 L16,9 M8,18 H16")
    val Equalizer = lineIcon("听感", "M5,9 V15 M9.5,5 V19 M14.5,8 V16 M19,10 V14")
    val Fit = lineIcon("适应画面", "M4,6 H20 V18 H4 Z M7,9 H17 V15 H7 Z")
    val Fill = lineIcon("填满画面", "M4,6 H20 V18 H4 Z M8,14 L16,10 M12,10 H16 V13")
    val Sort = lineIcon("排序", "M4,6 H16 M4,12 H13 M4,18 H10 M19,10 V20 M16,17 L19,20 L22,17")
    val Folder = lineIcon("文件夹", "M3,7 Q3,5 5,5 H9 L11,8 H19 Q21,8 21,10 V18 Q21,19 19,19 H5 Q3,19 3,17 Z")
    val Music = lineIcon("音频", "M9,17 V6 L19,4 V14 M9,17 A3,2 0 1,1 3,17 A3,2 0 1,1 9,17 M19,14 A3,2 0 1,1 13,14 A3,2 0 1,1 19,14")
    val Video = lineIcon("视频", "M4,5 H20 V19 H4 Z M4,9 H20 M8,5 L11,9 M15,5 L18,9 M10,12 L15,14 L10,16 Z")
    val Scan = lineIcon("扫码", "M8,4 H4 V8 M16,4 H20 V8 M20,16 V20 H16 M8,20 H4 V16 M7,12 H17 M8,8 H10 M14,16 H16")
    val Paste = lineIcon("粘贴", "M8,5 H6 V20 H18 V5 H16 M9,4 H15 V8 H9 Z M9,12 H15 M9,16 H13")
    val Exit = lineIcon("解除绑定", "M10,5 H5 V19 H10 M9,12 H20 M16,8 L20,12 L16,16")
    val External = lineIcon("外部打开", "M13,4 H20 V11 M20,4 L10,14 M10,6 H5 Q4,6 4,7 V19 Q4,20 5,20 H17 Q18,20 18,19 V14")
    val History = lineIcon("历史", "M4,11 A8,8 0 1,1 8,19 M4,6 V11 H9 M12,8 V12 L15,14")
    val More = lineIcon("加载更多", "M5,8 L12,15 L19,8 M8,16 L12,20 L16,16")

    private fun lineIcon(name: String, data: String, width: Float = 1.7f): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(PathParser().parsePathString(data).toNodes(), stroke = SolidColor(Color.White),
                strokeLineWidth = width, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
            .build()
}

@Composable
internal fun IconControl(
    icon: ImageVector, label: String, action: () -> Unit,
    modifier: Modifier = Modifier, tint: Color = Color.Unspecified, enabled: Boolean = true
) {
    IconButton(onClick = action, modifier = modifier.size(48.dp), enabled = enabled,
        colors = if (tint == Color.Unspecified) IconButtonDefaults.iconButtonColors()
            else IconButtonDefaults.iconButtonColors(contentColor = tint)) {
        Icon(icon, contentDescription = label)
    }
}
