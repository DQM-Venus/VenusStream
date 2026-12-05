package com.venus.stream.companion

import android.hardware.display.DisplayManager
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.PlayerView
import androidx.media3.ui.AspectRatioFrameLayout
import kotlinx.coroutines.delay
import org.videolan.libvlc.util.VLCVideoLayout

@OptIn(ExperimentalMaterial3Api::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun PlayerScreen(
    now: NowPlaying, fullscreen: Boolean, changeFullscreen: () -> Unit,
    orientation: VideoOrientation, changeOrientation: (VideoOrientation) -> Unit,
    close: () -> Unit, pip: () -> Unit, desktopLyrics: Boolean, toggleDesktopLyrics: () -> Unit,
    stopAudio: () -> Unit, openOriginal: () -> Unit
) {
    var controls by rememberSaveable { mutableStateOf(true) }
    var activity by remember { mutableIntStateOf(0) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }
    var subtitles by rememberSaveable { mutableStateOf(false) }
    var queueOpen by rememberSaveable { mutableStateOf(false) }
    var gesture by remember { mutableStateOf<GestureFeedback?>(null) }
    var locked by rememberSaveable { mutableStateOf(false) }
    var fill by rememberSaveable { mutableStateOf(false) }
    val host = LocalActivity.current
    val levels = remember(host, now) { if (now.audio) null else host?.let { PlaybackLevels(it, now) } }
    val chrome = !locked && (controls || !now.playing)
    val line = if (now.audio) "" else now.captions.getOrNull(activeIndex(now.captions, now.position))?.text.orEmpty()

    LaunchedEffect(host, now) {
        val diagnostics = now.diagnostics ?: return@LaunchedEffect
        val manager = host?.getSystemService(DisplayManager::class.java)
        while (true) {
            diagnostics.setDisplay(host?.window?.decorView?.display, manager, now.position)
            delay(1_000)
        }
    }
    LaunchedEffect(controls, now.playing, activity, settings, subtitles, gesture?.active) {
        if (controls && now.playing && !settings && !subtitles && !now.audio && gesture?.active != true) {
            delay(3600)
            controls = false
        }
    }
    LaunchedEffect(gesture) {
        if (gesture != null && gesture?.active == false) {
            delay(960)
            gesture = null
        }
    }
    DisposableEffect(host, now.audio, levels) {
        if (!now.audio) host?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            if (!now.audio) host?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            levels?.restore()
        }
    }
    if (now.audio) {
        AudioPlayerScreen(now, close, pip, desktopLyrics, toggleDesktopLyrics, stopAudio,
            { settings = true }, { subtitles = true }, { queueOpen = true })
    } else {
        BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
            val embedded = now.proResPlayback
            if (embedded != null) {
                key(embedded) {
                    AndroidView(factory = { VLCVideoLayout(it).also(embedded::attach) },
                        update = { embedded.scale(fill) }, onRelease = embedded::detach,
                        modifier = Modifier.fillMaxSize())
                }
            } else {
                AndroidView(factory = { ctx -> PlayerView(ctx).apply {
                    useController = false
                } }, update = {
                    it.player = now.player
                    it.resizeMode = if (fill) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
                }, onRelease = { it.player = null },
                    modifier = Modifier.fillMaxSize())
            }
            Box(Modifier.fillMaxSize().videoGestures(now, levels, locked,
                { controls = !controls; activity++ },
                { gesture = it; activity++ }
            ).semantics {
                contentDescription = "视频画面。左侧上下滑调亮度，右侧上下滑调音量，左右滑调整进度。"
                if (!locked) onClick("显示或隐藏控制栏") { controls = !controls; activity++; true }
            })
            if (line.isNotBlank()) {
                val pictureHeight = if (fill) maxHeight else (maxWidth / now.aspect).coerceAtMost(maxHeight)
                val captionInset = ((maxHeight - pictureHeight) / 2 + 14.dp)
                    .coerceAtLeast(if (chrome) 126.dp else 28.dp)
                Text(line, modifier = Modifier.align(Alignment.BottomCenter)
                    .padding(horizontal = 22.dp).safeDrawingPadding()
                    .padding(bottom = captionInset)
                    .background(Color.Black.copy(alpha = .70f), RoundedCornerShape(8.dp)).padding(10.dp, 5.dp),
                    textAlign = TextAlign.Center, fontSize = 19.sp, color = Color.White)
            }
            val hint = gesture
            if (hint != null && !locked) {
                val side = when (hint.kind) {
                    GestureKind.Brightness, GestureKind.Back -> Alignment.CenterStart
                    GestureKind.Volume, GestureKind.Forward -> Alignment.CenterEnd
                    else -> Alignment.Center
                }
                GestureOverlay(hint, Modifier.align(side).safeDrawingPadding().padding(horizontal = 27.dp))
            } else if (now.phase != PlayerPhase.Ready && !locked) {
                PlaybackStatus(now, Modifier.align(Alignment.Center).padding(16.dp), openOriginal)
            } else if (chrome && now.phase == PlayerPhase.Ready) {
                Surface(modifier = Modifier.align(Alignment.Center), color = Color(0x9C101722), shape = CircleShape) {
                    Row(Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconControl(ControlIcons.Back, "后退 15 秒", { now.seek(now.position - 15_000); activity++ }, tint = Color.White)
                        now.previousEntry?.let { previous ->
                            IconControl(ControlIcons.Previous, "上一个视频", { now.playFromQueue(previous) }, tint = Color.White)
                        }
                        PlaybackButton(now, primary = true) { activity++ }
                        now.nextEntry?.let { next ->
                            IconControl(ControlIcons.Next, "下一个视频", { now.playFromQueue(next) }, tint = Color.White)
                        }
                        IconControl(ControlIcons.Forward, "前进 15 秒", { now.seek(now.position + 15_000); activity++ }, tint = Color.White)
                    }
                }
            }
            AnimatedVisibility(visible = chrome, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.TopCenter)) {
                Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color(0xD0000000), Color.Transparent)))
                    .statusBarsPadding().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回媒体库", tint = Color.White) }
                    Text(now.entry.title, Modifier.weight(1f).padding(horizontal = 8.dp),
                        color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                    if (now.queue.size > 1) IconControl(ControlIcons.Queue, "播放队列", { queueOpen = true }, tint = Color.White)
                    Text(listOfNotNull(now.quality.label, now.activeDecoder?.label).joinToString(" · "),
                        color = Amber, style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.clickable { settings = true }.padding(10.dp))
                }
            }
            AnimatedVisibility(visible = chrome, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.BottomCenter)) {
                Column(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xF4000000))))
                    .navigationBarsPadding().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Timeline(now) { activity++ }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        IconControl(ControlIcons.Lock, "锁定播放手势", { locked = true; controls = false; gesture = null }, tint = Color.White)
                        IconControl(if (fill) ControlIcons.Fill else ControlIcons.Fit,
                            if (fill) "适应画面" else "填满画面", { fill = !fill; activity++ }, tint = Color.White)
                        Spacer(Modifier.weight(1f))
                        IconControl(ControlIcons.Subtitle, "字幕", { subtitles = true; activity++ },
                            tint = if (now.captionTrack == null) Color.White else Amber, enabled = now.captionTracks.isNotEmpty())
                        IconControl(Icons.Default.MoreVert, "播放设置", { settings = true; activity++ }, tint = Color.White)
                        IconControl(if (fullscreen) ControlIcons.ExitFullscreen else ControlIcons.Fullscreen,
                            if (fullscreen) "退出全屏" else "全屏", { changeFullscreen(); activity++ }, tint = Color.White)
                    }
                }
            }
            if (locked) {
                Surface(Modifier.align(Alignment.BottomEnd).safeDrawingPadding().padding(20.dp),
                    shape = CircleShape, color = Color(0xC611141B)) {
                    IconControl(ControlIcons.Unlock, "解锁播放手势", { locked = false; controls = true; activity++ }, tint = Amber)
                }
            }
            val upcoming = now.nextEntry
            val seconds = now.nextCountdown
            if (upcoming != null && seconds != null) {
                Surface(Modifier.align(Alignment.Center).safeDrawingPadding().padding(20.dp).widthIn(max = 380.dp),
                    color = SurfaceRaised, shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${seconds} 秒后播放", style = MaterialTheme.typography.labelLarge, color = Amber)
                        Text(upcoming.title, style = MaterialTheme.typography.titleMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TextButton(now::cancelAutoNext) { Text("取消") }
                            Button({ now.playFromQueue(upcoming) }) { Text("立即播放") }
                        }
                    }
                }
            }
        }
    }
    if (settings) ModalBottomSheet(onDismissRequest = { settings = false; showDiagnostics = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = !now.audio), containerColor = SurfaceRaised) {
        val diagnostics = now.diagnostics
        if (showDiagnostics && diagnostics != null) {
            PlaybackDiagnosticsPanel(now, diagnostics) { showDiagnostics = false }
        } else {
            PlaybackSettings(now, orientation, changeOrientation, { settings = false; openOriginal() },
                { showDiagnostics = true }) { settings = false }
        }
    }
    if (queueOpen) ModalBottomSheet(onDismissRequest = { queueOpen = false }, containerColor = SurfaceRaised) {
        Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).padding(horizontal = 20.dp)) {
            Text("播放队列", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(bottom = 8.dp))
            if (!now.audio) VideoAutoNextRow(now)
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                itemsIndexed(now.queue, key = { _, item -> item.id }) { _, item ->
                    TrackRow(item.title, item.id == now.entry.id) {
                        queueOpen = false
                        now.playFromQueue(item)
                    }
                }
            }
        }
    }
    if (subtitles) ModalBottomSheet(onDismissRequest = { subtitles = false }, containerColor = SurfaceRaised) {
        Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).padding(horizontal = 24.dp)) {
            Text("字幕", style = MaterialTheme.typography.headlineSmall)
            if (now.audio && now.captionTrack != null) AudioCaptionSync(now)
            LazyColumn(contentPadding = PaddingValues(bottom = 28.dp)) {
                item { TrackRow("关闭字幕", now.captionTrack == null) { now.selectCaption(null); subtitles = false } }
                itemsIndexed(now.captionTracks) { _, track ->
                    TrackRow(track.label, now.captionTrack == track) { now.selectCaption(track); subtitles = false }
                }
            }
        }
    }
}

@Composable
private fun GestureOverlay(hint: GestureFeedback, modifier: Modifier) {
    val (icon, label) = when (hint.kind) {
        GestureKind.Brightness -> ControlIcons.Brightness to "亮度"
        GestureKind.Volume -> (if (hint.level == 0f) ControlIcons.Mute else ControlIcons.Volume) to "音量"
        GestureKind.Seek -> ControlIcons.Seek to "跳转到"
        GestureKind.Back -> ControlIcons.Back to "后退秒数"
        GestureKind.Forward -> ControlIcons.Forward to "前进秒数"
        GestureKind.Speed -> ControlIcons.Speed to "临时倍速"
    }
    Surface(modifier.semantics(mergeDescendants = true) { contentDescription = "$label ${hint.value}" },
        shape = RoundedCornerShape(14.dp), color = Color(0xE9111720)) {
        Column(Modifier.widthIn(min = 82.dp).padding(horizontal = 14.dp, vertical = 11.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(icon, contentDescription = null, tint = Amber)
            Text(hint.value, color = Color.White, fontWeight = FontWeight.SemiBold)
            hint.level?.let { level ->
                LinearProgressIndicator(progress = { level }, modifier = Modifier.width(52.dp).height(3.dp),
                    color = Amber, trackColor = Hairline, drawStopIndicator = {})
            }
        }
    }
}

@Composable
private fun PlaybackSettings(now: NowPlaying, orientation: VideoOrientation,
                             changeOrientation: (VideoOrientation) -> Unit,
                             openOriginal: () -> Unit, openDiagnostics: () -> Unit, close: () -> Unit) {
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp), contentPadding = PaddingValues(24.dp, 0.dp, 24.dp, 24.dp)) {
        item { Text("播放设置", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(bottom = 12.dp)) }
        if (now.audio) item {
            Text("听感", color = Muted)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                AudioListeningMode.entries.forEach { mode ->
                    FilterChip(now.listeningMode == mode, { now.selectListeningMode(mode) }, { Text(mode.label) },
                        enabled = now.player != null)
                }
            }
            val caption = now.listeningModeError.ifEmpty {
                when (now.listeningMode) {
                    AudioListeningMode.ORIGINAL -> "保留录音的声道和动态"
                    AudioListeningMode.SOFT -> "轻压刺耳的齿音"
                    AudioListeningMode.NIGHT -> "压低突然变响的声音"
                }
            }
            Text(caption, style = MaterialTheme.typography.bodySmall,
                color = if (now.listeningModeError.isEmpty()) Muted else MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(bottom = 8.dp))
        }
        if (!now.audio) {
            item {
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(onClick = openDiagnostics),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(ControlIcons.Info, contentDescription = null, tint = Muted, modifier = Modifier.size(21.dp))
                    Text("播放诊断", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Text("${now.stalls} 次缓冲 · 掉帧 ${now.droppedFrames}",
                        style = MaterialTheme.typography.bodySmall, color = Muted, textAlign = TextAlign.End)
                }
            }
            item { VideoAutoNextRow(now) }
            if (now.canOpenOriginal) item { OriginalPlaybackButton(openOriginal) }
            item {
                Text("方向", color = Muted)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    VideoOrientation.entries.forEach { mode ->
                        FilterChip(orientation == mode, { close(); changeOrientation(mode) }, { Text(mode.label) })
                    }
                }
                Text("解码", color = Muted)
                if (now.proResPlayback != null) {
                    Text(now.decoderDescription, color = Muted, modifier = Modifier.padding(vertical = 8.dp))
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        VideoDecoder.entries.forEach { mode ->
                            FilterChip(now.decoder == mode, { now.selectDecoder(mode); close() }, { Text(mode.label) })
                        }
                    }
                    if (now.decoderName.isNotBlank()) {
                        Text(now.decoderName, color = Muted, style = MaterialTheme.typography.labelSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(bottom = 10.dp))
                    }
                }
                Text("画质", color = Muted)
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Quality.entries.forEach { quality ->
                        FilterChip(now.quality == quality, { now.selectQuality(quality); close() }, { Text(quality.label) })
                    }
                }
            }
            if (now.audioTracks.isNotEmpty()) {
                item { Text("音轨", color = Muted, modifier = Modifier.padding(top = 8.dp)) }
                itemsIndexed(now.audioTracks) { _, track ->
                    TrackRow(track.label, now.audioIndex == track.index) { now.selectAudio(track.index); close() }
                }
            }
        }
        item {
            Text("倍速", color = Muted, modifier = Modifier.padding(top = 8.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                listOf(.75f, 1f, 1.25f, 1.5f, 2f).forEach { rate ->
                    FilterChip(now.rate == rate, { now.setSpeed(rate); close() },
                        { Text("${rate.toString().removeSuffix(".0")}×") })
                }
            }
        }
    }
}

@Composable
private fun VideoAutoNextRow(now: NowPlaying) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("自动连播", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(now.videoAutoNext, now::changeVideoAutoNext,
            modifier = Modifier.semantics { contentDescription = "自动连播" })
    }
}

@Composable
private fun TrackRow(label: String, selected: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = choose),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null, modifier = Modifier.padding(end = 12.dp))
        Text(label, modifier = Modifier.padding(vertical = 8.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Timeline(now: NowPlaying, interacted: () -> Unit = {}) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val duration = now.duration
    val current = dragging?.let { (it * duration).toLong() } ?: now.position
    Column {
        Slider(value = dragging ?: if (duration > 0) (now.position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
            onValueChange = { dragging = it; interacted() }, onValueChangeFinished = {
                dragging?.let { now.seek((it * duration).toLong()) }
                dragging = null
            }, enabled = duration > 0, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "播放进度" },
            thumb = { Box(Modifier.size(12.dp).background(if (duration > 0) Amber else Muted, CircleShape)) },
            track = { state ->
                Canvas(Modifier.fillMaxWidth().height(3.dp)) {
                    val radius = CornerRadius(size.height / 2)
                    val position = state.value.coerceIn(0f, 1f)
                    val buffered = if (duration > 0) (now.buffered.toFloat() / duration).coerceIn(position, 1f) else 0f
                    drawRoundRect(Color.White.copy(alpha = .24f), cornerRadius = radius)
                    if (buffered > 0f) drawRoundRect(Color.White.copy(alpha = .32f),
                        size = Size(size.width * buffered, size.height), cornerRadius = radius)
                    if (position > 0f) drawRoundRect(Amber,
                        size = Size(size.width * position, size.height), cornerRadius = radius)
                }
            })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(clock(current), color = Color.White, style = MaterialTheme.typography.labelMedium)
            Text(if (duration > 0) clock(duration) else "—", color = Muted, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
internal fun PlaybackButton(now: NowPlaying, primary: Boolean = false, interacted: () -> Unit = {}) {
    val wantsPlay = now.playing || (now.audio && now.intendsPlayback &&
        now.phase in setOf(PlayerPhase.Buffering, PlayerPhase.Loading))
    val icon = if (wantsPlay) ControlIcons.Pause else Icons.Default.PlayArrow
    val label = if (wantsPlay) "暂停" else "播放"
    if (primary) {
        FilledIconButton(onClick = { now.toggle(); interacted() }, modifier = Modifier.size(55.dp),
            colors = IconButtonDefaults.filledIconButtonColors(containerColor = Amber, contentColor = Color(0xFF282019))) {
            Icon(icon, label, Modifier.size(30.dp))
        }
    } else {
        IconControl(icon, label, { now.toggle(); interacted() })
    }
}

@Composable
internal fun PlaybackStatus(now: NowPlaying, modifier: Modifier = Modifier, openOriginal: (() -> Unit)? = null) {
    val failed = now.phase in setOf(PlayerPhase.Offline, PlayerPhase.Failed)
    Column(modifier.background(Color(0xE01C2330), RoundedCornerShape(14.dp)).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!failed) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Text(now.phase.label, color = Color.White, fontWeight = FontWeight.Medium)
        if (failed) {
            Text(now.failure, color = Muted, textAlign = TextAlign.Center)
            IconControl(Icons.Default.Refresh, "重试", now::retry, tint = Amber)
            if (openOriginal != null && now.canOpenOriginal) OriginalPlaybackButton(openOriginal)
        } else if (!now.audio) {
            val queued = now.intendsPlayback
            IconControl(if (queued) ControlIcons.Pause else Icons.Default.PlayArrow,
                if (queued) "暂停" else "继续播放", now::toggle, tint = Color.White)
        }
    }
}

@Composable
private fun OriginalPlaybackButton(open: () -> Unit) {
    TextButton(onClick = open) {
        Icon(ControlIcons.External, null, Modifier.size(19.dp))
        Spacer(Modifier.width(8.dp))
        Text("用本机播放器打开原片")
    }
}

private fun activeIndex(captions: List<Caption>, position: Long): Int {
    var low = 0
    var high = captions.lastIndex
    while (low <= high) {
        val mid = (low + high) ushr 1
        if (captions[mid].start <= position) low = mid + 1 else high = mid - 1
    }
    val last = captions.getOrNull(high) ?: return -1
    return if (last.end == null || position < last.end) high else -1
}
