package com.venus.stream.companion

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.abs

@Composable
internal fun AudioPlayerScreen(
    now: NowPlaying, close: () -> Unit, pip: () -> Unit, desktopLyrics: Boolean,
    toggleDesktopLyrics: () -> Unit, stop: () -> Unit, settings: () -> Unit, subtitles: () -> Unit, queue: () -> Unit
) {
    Surface(Modifier.fillMaxSize(), color = Night, contentColor = MaterialTheme.colorScheme.onSurface) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconControl(Icons.AutoMirrored.Filled.ArrowBack, "收起播放器", close)
                Spacer(Modifier.weight(1f))
                IconControl(ControlIcons.Queue, "播放队列", queue)
                IconControl(ControlIcons.Stop, "停止音频", stop)
            }
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 18.dp)) {
                val wide = maxWidth >= 600.dp
                val compact = maxHeight < 480.dp
                val frame = now.audioCaptionFrame()
                if (wide) {
                    Row(Modifier.widthIn(max = 1160.dp).fillMaxSize().align(Alignment.TopCenter).padding(bottom = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(26.dp), verticalAlignment = Alignment.CenterVertically) {
                        val panel = RoundedCornerShape(22.dp)
                        Column(Modifier.weight(.85f).clip(panel)
                            .background(Brush.verticalGradient(listOf(Color(0xFF262632), SurfaceRaised)))
                            .border(1.dp, Hairline, panel).padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 16.dp)) {
                            AudioTitle(now, compact)
                            AudioControls(now, pip, desktopLyrics, toggleDesktopLyrics, settings, compact)
                        }
                        AudioTranscript(now, frame, subtitles, pip, Modifier.weight(1.15f).fillMaxHeight())
                    }
                } else {
                    Column(Modifier.widthIn(max = 520.dp).fillMaxSize().align(Alignment.TopCenter),
                        verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 11.dp)) {
                        AudioTitle(now, compact, Modifier.padding(horizontal = 4.dp))
                        AudioTranscript(now, frame, subtitles, pip, Modifier.fillMaxWidth().weight(1f))
                        AudioControls(now, pip, desktopLyrics, toggleDesktopLyrics, settings, compact,
                            Modifier.padding(horizontal = 3.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun AudioTitle(now: NowPlaying, compact: Boolean, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(now.entry.title, fontWeight = FontWeight.SemiBold,
            style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineMedium,
            maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis)
        if (now.audioSpecs.isNotBlank()) {
            Text(now.audioSpecs, style = MaterialTheme.typography.labelMedium, color = Amber)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AudioControls(
    now: NowPlaying, pip: () -> Unit, desktopLyrics: Boolean, toggleDesktopLyrics: () -> Unit,
    settings: () -> Unit, compact: Boolean, modifier: Modifier = Modifier
) {
    val captionAvailable = now.captionTrack != null && now.captionError.isEmpty()
    Column(modifier.fillMaxWidth().padding(bottom = if (compact) 0.dp else 9.dp)) {
        Timeline(now)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically) {
            IconControl(ControlIcons.Previous, "上一首", { now.previousEntry?.let(now::playFromQueue) },
                enabled = now.previousEntry != null)
            AudioSkipButton(now, false)
            Spacer(Modifier.width(5.dp))
            PlaybackButton(now, primary = true)
            Spacer(Modifier.width(5.dp))
            AudioSkipButton(now, true)
            IconControl(ControlIcons.Next, "下一首", { now.nextEntry?.let(now::playFromQueue) },
                enabled = now.nextEntry != null)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            AudioTool(ControlIcons.Picture, "字幕画中画", captionAvailable, false, pip)
            AudioTool(ControlIcons.Lyrics, if (desktopLyrics) "关闭桌面歌词" else "桌面歌词",
                captionAvailable || desktopLyrics, desktopLyrics, toggleDesktopLyrics)
            AudioTool(ControlIcons.Equalizer, "听感 · ${now.listeningMode.label}", now.player != null,
                now.listeningMode != AudioListeningMode.ORIGINAL, settings)
            val speed = "${now.rate.toString().removeSuffix(".0")}×"
            TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(),
                tooltip = { PlainTooltip { Text("播放倍速") } }, state = rememberTooltipState()) {
                TextButton(onClick = settings, modifier = Modifier.semantics { contentDescription = "播放倍速 $speed" }) {
                    Text(speed, color = Muted)
                }
            }
        }
    }
}

@Composable
private fun AudioSkipButton(now: NowPlaying, forward: Boolean) {
    val label = if (forward) "前进 15 秒" else "后退 15 秒"
    IconButton(onClick = { now.seek(now.position + if (forward) 15_000 else -15_000) }, enabled = now.duration > 0) {
        Box(Modifier.size(27.dp), contentAlignment = Alignment.Center) {
            Icon(if (forward) ControlIcons.Forward else ControlIcons.Back, label, Modifier.fillMaxSize())
            Text("15", Modifier.offset(y = 3.dp), style = MaterialTheme.typography.labelSmall, fontSize = 9.sp)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AudioTool(icon: ImageVector, label: String, enabled: Boolean, selected: Boolean, action: () -> Unit) {
    TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState()) {
        IconControl(icon, label, action, enabled = enabled, tint = if (selected) Amber else Muted)
    }
}

@Composable
private fun AudioTranscript(
    now: NowPlaying, frame: AudioCaptionFrame, subtitles: () -> Unit, pip: () -> Unit, modifier: Modifier = Modifier
) {
    val rows = now.captions
    val current = frame.current
    val followIndex = if (current >= 0) current else minOf(frame.next, rows.lastIndex)
    val scroll = rememberLazyListState()
    var follow by rememberSaveable(now.entry.id) { mutableStateOf(true) }
    val shape = RoundedCornerShape(19.dp)
    val captionFormat = now.captionTrack?.format.orEmpty()
    LaunchedEffect(scroll) {
        scroll.interactionSource.interactions.collect {
            if (it is DragInteraction.Start) follow = false
        }
    }
    LaunchedEffect(now.captionTrack) { follow = true }
    Column(modifier.clip(shape).background(Color(0xFF181D27)).border(1.dp, Hairline, shape)) {
        Row(Modifier.fillMaxWidth().padding(start = 15.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(if (captionFormat.equals("lrc", true)) "歌词" else "字幕",
                style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (now.captionTracks.isNotEmpty()) {
                IconControl(ControlIcons.Subtitle, "选择字幕与校准", subtitles,
                    tint = if (now.captionTrack != null) Amber else Muted)
            } else Spacer(Modifier.height(48.dp))
        }
        HorizontalDivider(color = Hairline)
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val anchor = (maxHeight * .39f - 22.dp).coerceAtLeast(12.dp)
            val short = rows.size <= 3
            val startPadding = if (short) anchor else 12.dp
            val anchorOffset = with(LocalDensity.current) { (startPadding - anchor).roundToPx() }
            val showingRows = now.phase == PlayerPhase.Ready || now.phase == PlayerPhase.Buffering
            LaunchedEffect(scroll, followIndex, rows, follow, anchorOffset, showingRows) {
                if (showingRows && follow && followIndex in rows.indices) {
                    if (abs(scroll.firstVisibleItemIndex - followIndex) < 7) scroll.animateScrollToItem(followIndex, anchorOffset)
                    else scroll.scrollToItem(followIndex, anchorOffset)
                }
            }
            when {
                !showingRows -> PlaybackStatus(now, Modifier.align(Alignment.Center).padding(10.dp))
                rows.isNotEmpty() -> LazyColumn(state = scroll, modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = startPadding,
                        bottom = (maxHeight - anchor - 25.dp).coerceAtLeast(12.dp)),
                    verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    itemsIndexed(rows) { index, cue ->
                        AudioCaptionLine(cue, index == current, now.captionOffset) {
                            follow = true
                            now.seek(cue.start + now.captionOffset)
                        }
                    }
                }
                else -> AudioCaptionEmpty(now, Modifier.align(Alignment.Center))
            }
            if (!follow && rows.isNotEmpty() && !now.subtitlePanel) {
                FilledTonalIconButton(onClick = { follow = true }, modifier = Modifier.align(Alignment.BottomEnd).padding(9.dp)) {
                    Icon(ControlIcons.Follow, "回到当前句")
                }
            }
            if (now.subtitlePanel && now.captionTrack != null) {
                Surface(Modifier.fillMaxWidth().align(Alignment.BottomCenter).padding(8.dp),
                    shape = RoundedCornerShape(12.dp), color = SurfaceRaised) {
                    Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(rows.getOrNull(current)?.text.orEmpty(), Modifier.weight(1f).clickable(onClick = pip),
                            maxLines = 3, overflow = TextOverflow.Ellipsis)
                        IconControl(Icons.Default.Close, "关闭应用内字幕小窗", { now.subtitlePanel = false })
                    }
                }
            }
        }
    }
}

@Composable
private fun AudioCaptionLine(cue: Caption, active: Boolean, offset: Long, seek: () -> Unit) {
    val background by animateColorAsState(if (active) Color(0xFF2A3140) else Color.Transparent,
        label = "字幕行背景")
    val shape = RoundedCornerShape(11.dp)
    Row(Modifier.fillMaxWidth().clip(shape).background(background)
        .clickable(role = Role.Button, onClickLabel = "跳转到这句", onClick = seek)
        .padding(horizontal = 9.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
        Text(clock(cue.start + offset), Modifier.widthIn(min = 35.dp).padding(top = 3.dp), color = if (active) Amber else Muted,
            style = MaterialTheme.typography.labelSmall)
        Text(cue.text, Modifier.weight(1f), color = if (active) Color.White else Muted,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            style = if (active) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun AudioCaptionEmpty(now: NowPlaying, modifier: Modifier) {
    val error = now.captionCatalogError.ifBlank { now.captionError }
    val isLoading = now.captionCatalogLoading || now.captionLoading
    Column(modifier.padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (isLoading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Text(when {
            isLoading -> "正在读取字幕"
            error.isNotEmpty() -> error
            now.captionTracks.isEmpty() -> "没有关联字幕"
            now.captionTrack == null -> "字幕已关闭"
            else -> "此字幕轨道没有内容"
        }, color = Muted, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        if (error.isNotEmpty()) IconControl(Icons.Default.Refresh, "重试字幕", now::retryCaptions)
    }
}

@Composable
internal fun AudioCaptionSync(now: NowPlaying) {
    val offset = now.captionOffset
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("字幕时间校准", style = MaterialTheme.typography.titleSmall)
            val value = if (offset == 0L) "原时间" else {
                val seconds = String.format(Locale.ROOT, "%.2f", abs(offset) / 1000.0)
                "${if (offset < 0) "提前" else "延后"} $seconds 秒"
            }
            Text(value, color = Muted, style = MaterialTheme.typography.bodySmall)
        }
        IconControl(ControlIcons.Earlier, "字幕提前 0.25 秒", { now.adjustAudioCaption(offset - 250) },
            enabled = offset > -5000)
        IconControl(ControlIcons.Later, "字幕延后 0.25 秒", { now.adjustAudioCaption(offset + 250) },
            enabled = offset < 5000)
        IconControl(Icons.Default.Refresh, "恢复字幕原时间", { now.adjustAudioCaption(0) }, enabled = offset != 0L)
    }
    HorizontalDivider(color = Hairline)
}

@Composable
internal fun CaptionPicture(now: NowPlaying) {
    val frame = now.audioCaptionFrame()
    val cue = now.captions.getOrNull(frame.current)
    val next = now.captions.getOrNull(frame.next)
    BoxWithConstraints(Modifier.fillMaxSize().background(Night).padding(horizontal = 10.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center) {
        val roomy = maxHeight >= 85.dp && maxWidth >= 154.dp
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(cue?.text ?: now.audioCaptionPlaceholder(),
                color = Color.White, textAlign = TextAlign.Center,
                maxLines = if (roomy && next != null) 2 else 3, overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.SemiBold, fontSize = if (roomy) 17.sp else 14.sp, lineHeight = if (roomy) 21.sp else 17.sp)
            if (roomy && next != null) Text(next.text, color = Muted, fontSize = 11.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        }
    }
}
