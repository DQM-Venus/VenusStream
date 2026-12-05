package com.venus.stream.companion

import android.hardware.display.DisplayManager
import android.hardware.display.HdrConversionMode
import android.os.Build
import android.os.SystemClock
import android.view.Display
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.Format
import org.json.JSONObject
import java.util.Locale

internal class PlaybackDiagnostics {
    private val openedAt = SystemClock.elapsedRealtime()
    private val events = ArrayDeque<String>()
    private val samples = ArrayDeque<String>()
    private val markers = ArrayDeque<String>()
    private var sampledAt = openedAt
    private var sampledBytes = 0L
    private var loggedAt = openedAt
    private var loggedBytes = 0L
    private var bufferingSince: Long? = null
    private var completedBufferMs = 0L

    var receiveRate by mutableStateOf<Long?>(null)
        private set
    var source by mutableStateOf(VideoSignal())
        private set
    var input by mutableStateOf(VideoSignal())
        private set
    var screen by mutableStateOf(ScreenSignal())
        private set
    var markedAt by mutableStateOf<Long?>(null)
        private set

    fun setSource(format: JSONObject) {
        source = VideoSignal(format.optInt("width"), format.optInt("height"), format.optDouble("frameRate"),
            format.optString("videoCodec", ""), format.optLong("bitrate"),
            when (format.optString("colorTransfer")) {
                "smpte2084" -> "HDR PQ"
                "arib-std-b67" -> "HDR HLG"
                "bt709", "smpte170m", "smpte240m", "bt2020-10", "bt2020-12", "iec61966-2-1" -> "SDR"
                else -> ""
            })
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun setInput(format: Format?) {
        input = if (format == null) VideoSignal() else VideoSignal(format.width, format.height,
            format.frameRate.toDouble(), format.sampleMimeType.orEmpty(), format.bitrate.toLong(),
            when (format.colorInfo?.colorTransfer) {
                C.COLOR_TRANSFER_ST2084 -> "HDR PQ"
                C.COLOR_TRANSFER_HLG -> "HDR HLG"
                C.COLOR_TRANSFER_SDR, C.COLOR_TRANSFER_SRGB, C.COLOR_TRANSFER_GAMMA_2_2 -> "SDR"
                else -> ""
            })
    }

    fun setDisplay(display: Display?, manager: DisplayManager?, position: Long) {
        val updated = if (display == null) ScreenSignal() else {
            val types = display.hdrCapabilities?.supportedHdrTypes?.asList()?.mapNotNull(::hdrTypeLabel)
            val output = if (Build.VERSION.SDK_INT >= 34) {
                val mode = runCatching { manager?.hdrConversionMode }.getOrNull()
                val preferred = mode?.preferredHdrOutputType?.let(::hdrTypeLabel)
                when (mode?.conversionMode) {
                    HdrConversionMode.HDR_CONVERSION_PASSTHROUGH -> "保持内容动态范围"
                    HdrConversionMode.HDR_CONVERSION_SYSTEM -> listOfNotNull("系统自动", preferred).joinToString(" · ")
                    HdrConversionMode.HDR_CONVERSION_FORCE -> listOfNotNull("系统强制转换", preferred).joinToString(" · ")
                    HdrConversionMode.HDR_CONVERSION_UNSUPPORTED -> "系统未提供转换"
                    else -> null
                }
            } else null
            ScreenSignal(display.refreshRate, types, output)
        }
        if (screen != updated) {
            screen = updated
            if (display != null) event(position, "显示刷新率 ${screen.refreshLabel} · 系统 HDR 转换 ${screen.outputLabel}")
        }
    }

    fun resetTransfer(bytes: Long) {
        sampledBytes = bytes
        sampledAt = SystemClock.elapsedRealtime()
        receiveRate = null
    }

    fun sample(bytes: Long, loading: Boolean, phase: PlayerPhase, playing: Boolean,
               position: Long, buffered: Long, dropped: Int) {
        val now = SystemClock.elapsedRealtime()
        val interval = now - sampledAt
        if (interval < 1_000) return
        val transferred = (bytes - sampledBytes).coerceAtLeast(0)
        receiveRate = if (loading || transferred > 0) transferred * 8_000 / interval else null
        sampledBytes = bytes
        sampledAt = now
        loggedBytes += transferred
        val logInterval = now - loggedAt
        if (logInterval >= 5_000) {
            if (playing || phase != PlayerPhase.Ready || loading || loggedBytes > 0) {
                val meanRate = if (loggedBytes > 0 || loading) loggedBytes * 8_000 / logInterval else null
                samples.addBounded(
                    "${stamp(now, position)}  ${phase.label.ifEmpty { "就绪" }}  " +
                        "平均接收 ${meanRate.rateLabel("空闲")}  余量 ${milliseconds(buffered)}  累计掉帧 $dropped",
                    120
                )
            }
            loggedBytes = 0
            loggedAt = now
        }
    }

    fun bufferStarted(position: Long, buffered: Long) {
        if (bufferingSince == null) {
            bufferingSince = SystemClock.elapsedRealtime()
            event(position, "等待缓冲，余量 ${milliseconds(buffered)}，接收 ${receiveRate.rateLabel()}")
        }
    }

    fun bufferEnded(position: Long, recovered: Boolean) {
        val start = bufferingSince ?: return
        bufferingSince = null
        val elapsed = SystemClock.elapsedRealtime() - start
        completedBufferMs += elapsed
        val result = if (recovered) "缓冲恢复" else "缓冲中断"
        event(position, "$result，持续 ${milliseconds(elapsed)}")
    }

    fun totalBufferMs(): Long = completedBufferMs +
        (bufferingSince?.let { SystemClock.elapsedRealtime() - it } ?: 0)

    fun event(position: Long, message: String) {
        events.addBounded("${stamp(SystemClock.elapsedRealtime(), position)}  $message", 100)
    }

    fun mark(position: Long, buffered: Long, dropped: Int) {
        markedAt = position
        markers.addBounded("${stamp(SystemClock.elapsedRealtime(), position)}  " +
            "手动标记卡顿，余量 ${milliseconds(buffered)}，接收 ${receiveRate.rateLabel()}，累计掉帧 $dropped", 20)
    }

    fun report(now: NowPlaying): String = buildString {
        appendLine("VenusStream 播放诊断")
        appendLine("应用版本  ${BuildConfig.VERSION_NAME}")
        appendLine("设备  ${Build.MODEL} · Android ${Build.VERSION.RELEASE}")
        appendLine("播放位置  ${clock(now.position)}")
        appendLine("画质  ${now.quality.label}")
        appendLine("播放方式  ${now.deliveryLabel}")
        appendLine("解码选择  ${now.decoder.label}")
        appendLine("解码器  ${now.decoderDescription}")
        appendLine("首帧  ${now.firstFrameMs.takeIf { it >= 0 }?.let { "$it 毫秒" } ?: "尚未出画"}")
        appendLine("缓冲  ${now.stalls} 次，共 ${milliseconds(totalBufferMs())}")
        appendLine("累计掉帧  ${now.droppedFrames}")
        appendLine("缓冲余量  ${milliseconds(now.bufferAhead)}")
        appendLine("接收速率  ${receiveRate.rateLabel("暂无数据传输")}")
        appendLine("片源  ${source.label} · ${source.bitrate.rateLabel()}")
        appendLine("解码输入  ${input.label}")
        appendLine("屏幕刷新率  ${screen.refreshLabel}")
        appendLine("屏幕 HDR 能力  ${screen.hdrLabel}")
        appendLine("系统 HDR 转换  ${screen.outputLabel}")
        if (markers.isNotEmpty()) {
            appendLine()
            appendLine("手动标记（会话时间 / 原片位置）")
            markers.forEach { appendLine(it) }
        }
        appendLine()
        appendLine("事件（会话时间 / 原片位置）")
        events.forEach { appendLine(it) }
        appendLine()
        appendLine("最近采样（约每 5 秒）")
        samples.forEach { appendLine(it) }
    }

    private fun stamp(now: Long, position: Long) =
        "+${now - openedAt} 毫秒 / ${clock(position)}.${(position % 1_000).toString().padStart(3, '0')}"
}

internal data class VideoSignal(
    val width: Int = 0, val height: Int = 0, val fps: Double = Double.NaN,
    val codec: String = "", val bitsPerSecond: Long = 0, val dynamicRange: String = ""
) {
    val bitrate get() = bitsPerSecond.takeIf { it > 0 }
    val label get() = listOfNotNull(
        if (width > 0 && height > 0) "${width}×${height}" else null,
        fps.takeIf { it.isFinite() && it > 0 }?.let { "${decimal(it, 2)} fps" },
        codec.ifBlank { null },
        dynamicRange.ifBlank { null }
    ).joinToString(" · ").ifBlank { "等待识别" }
}

internal data class ScreenSignal(
    val hz: Float = 0f, val hdrTypes: List<String>? = null, val output: String? = null
) {
    val refreshLabel get() = if (hz > 0) "${decimal(hz.toDouble(), 1)} Hz" else "未知"
    val hdrLabel get() = hdrTypes?.joinToString(" · ")?.ifEmpty { "系统未报告支持" } ?: "未知"
    val outputLabel get() = output ?: "系统未报告"
}

private fun hdrTypeLabel(type: Int): String? = when (type) {
    Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "杜比视界"
    Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
    Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "HDR10+"
    Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
    else -> null
}

internal fun Long?.rateLabel(missing: String = "暂无采样"): String =
    this?.let { "${decimal(it / 1_000_000.0, 1)} Mb/s" } ?: missing

internal fun milliseconds(value: Long): String = "${decimal(value / 1_000.0, 1)} 秒"

private fun decimal(value: Double, digits: Int): String =
    String.format(Locale.ROOT, "%.${digits}f", value).trimEnd('0').trimEnd('.')

private fun ArrayDeque<String>.addBounded(value: String, limit: Int) {
    if (size == limit) removeFirst()
    addLast(value)
}
