package com.venus.stream.companion

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaController
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import android.content.ComponentName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.io.IOException
import kotlin.math.roundToLong
import org.videolan.libvlc.MediaPlayer as VlcPlayer

internal data class Caption(val start: Long, val end: Long?, val text: String)
internal data class CaptionTrack(val id: String, val label: String, val format: String = "")
internal data class AudioCaptionFrame(val current: Int, val next: Int)
internal data class AudioTrack(val index: Int?, val label: String, val isDefault: Boolean)
internal enum class Quality(val label: String, val code: String) {
    Original("原画", "original"), Compatible("兼容", "compatible"), Economy("流畅", "economy")
}
internal enum class VideoDecoder(val label: String) {
    Auto("自动"), Hardware("硬解"), Software("软解")
}
internal enum class PlayerPhase(val label: String) {
    Loading("正在载入"), Encoding("正在准备兼容版"), Buffering("正在缓冲"),
    Ready(""), Offline("连接中断"), Failed("播放失败")
}

internal class ProgressWriter(private val api: DeviceApi, private val id: String) {
    private data class Event(val position: Long, val duration: Long?, val ended: Boolean)
    private val events = Channel<Event>(Channel.CONFLATED)

    init {
        CoroutineScope(Dispatchers.IO).launch {
            var session: String? = null
            var sequence = 0L
            for (event in events) {
                val body = JSONObject().put("seq", ++sequence).put("positionMs", event.position)
                    .put("durationMs", event.duration ?: JSONObject.NULL).put("ended", event.ended)
                for (attempt in 1..2) {
                    try {
                        val current = session ?: api.json("/api/me/media/$id/playback", "POST", JSONObject())
                            .getString("id").also { session = it }
                        api.request("/api/me/playback/$current", "PUT", body)
                        break
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        if (error is ApiFailure && error.status in 400..499) break
                        if (attempt == 1) delay(1000)
                    }
                }
            }
        }
    }

    fun save(position: Long, duration: Long?, ended: Boolean = false) {
        events.trySend(Event(position.coerceAtLeast(0), duration?.takeIf { it > 0 }, ended))
    }

    fun close() {
        events.close()
    }
}

internal class AudioHistory(private val player: Player) : Player.Listener, AutoCloseable {
    private val handler = Handler(Looper.getMainLooper())
    private var lastId: String? = null
    private var writer: ProgressWriter? = null
    private var lastPosition = 0L
    private var lastDuration: Long? = null
    private var lastEnded = false
    private val tick = object : Runnable {
        override fun run() {
            save()
            if (player.isPlaying) handler.postDelayed(this, 5000)
        }
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (oldPosition.mediaItem?.mediaId != lastId || oldPosition.mediaItem?.mediaId == newPosition.mediaItem?.mediaId) return
        lastPosition = oldPosition.positionMs
        lastEnded = reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION
    }

    override fun onEvents(player: Player, events: Player.Events) {
        val item = player.currentMediaItem
        val id = item?.mediaId?.takeIf { it.startsWith("native:") }
        if (id != lastId) {
            writer?.save(lastPosition, lastDuration, lastEnded)
            writer?.close()
            writer = null
            lastId = id
            lastPosition = 0
            lastDuration = null
            lastEnded = false
            if (id != null) {
                DeviceApi.boundAudio(item.localConfiguration?.uri?.toString())?.let {
                    writer = ProgressWriter(it, id.removePrefix("native:"))
                }
            }
        }
        if (events.containsAny(Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_POSITION_DISCONTINUITY,
                Player.EVENT_PLAYBACK_STATE_CHANGED)) {
            handler.removeCallbacks(tick)
            save()
            if (player.isPlaying) handler.postDelayed(tick, 5000)
        }
    }

    private fun save() {
        if (player.currentMediaItem?.mediaId != lastId || player.playbackState == Player.STATE_IDLE) return
        lastPosition = player.currentPosition
        lastDuration = player.duration.takeIf { it > 0 }
        lastEnded = player.playbackState == Player.STATE_ENDED
        writer?.save(lastPosition, lastDuration, lastEnded)
    }

    override fun close() {
        handler.removeCallbacks(tick)
        save()
        writer?.close()
        player.removeListener(this)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class NowPlaying(
    context: Context,
    private val api: DeviceApi,
    initial: LibraryEntry,
    private val onRevoked: () -> Unit,
    private val onVideoChange: (NowPlaying, LibraryEntry) -> Unit,
    previousVideo: NowPlaying? = null
) : AutoCloseable, Player.Listener {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val audio = initial.kind == "audio"
    val diagnostics = if (audio) null else PlaybackDiagnostics()
    var entry by mutableStateOf(initial)
        private set
    var queue: List<LibraryEntry> by mutableStateOf(previousVideo?.queue ?: listOf(initial))
        private set
    private val queueIndex get() = queue.indexOfFirst { it.id == entry.id }
    val previousEntry get() = queue.getOrNull(queueIndex - 1)
    val nextEntry get() = queueIndex.takeIf { it >= 0 }?.let { queue.getOrNull(it + 1) }
    val ended get() = if (proResPlayback != null) proResEnded
        else player?.playbackState == Player.STATE_ENDED && !compatibleContinues
    private val playbackPreferences = app.getSharedPreferences("venus-ui", Context.MODE_PRIVATE)
    var videoAutoNext by mutableStateOf(playbackPreferences.getBoolean("video-auto-next", false))
        private set
    var nextCountdown by mutableStateOf<Int?>(null)
        private set
    private var nextJob: Job? = null
    private var audioDetailsJob: Job? = null
    var player: Player? by mutableStateOf(null)
        private set
    var phase by mutableStateOf(PlayerPhase.Loading)
        private set
    var failure by mutableStateOf("")
        private set
    var position by mutableLongStateOf(entry.position)
        private set
    var duration by mutableLongStateOf(0)
        private set
    var buffered by mutableLongStateOf(0)
        private set
    val bufferAhead get() = if (phase == PlayerPhase.Encoding || video?.playbackState == Player.STATE_IDLE) 0L
        else (buffered - position).coerceAtLeast(0)
    var firstFrameMs by mutableLongStateOf(-1)
        private set
    var stalls by mutableIntStateOf(0)
        private set
    var droppedFrames by mutableIntStateOf(0)
        private set
    var aspect by mutableFloatStateOf(16f / 9)
        private set
    var playing by mutableStateOf(false)
        private set
    var quality: Quality by mutableStateOf(previousVideo?.quality ?: Quality.Original)
        private set
    var decoder: VideoDecoder by mutableStateOf(previousVideo?.decoder ?: VideoDecoder.Auto)
        private set
    var activeDecoder by mutableStateOf<VideoDecoder?>(null)
        private set
    var decoderName by mutableStateOf("")
        private set
    val decoderDescription get() = listOfNotNull(activeDecoder?.label, decoderName.ifBlank { null })
        .joinToString(" · ").ifBlank { "等待识别" }
    private var originalSize by mutableLongStateOf(0)
    val canOpenOriginal get() = !audio && originalSize > 0
    private var proResOriginal = false
    var proResPlayback by mutableStateOf<ProResPlayback?>(null)
        private set
    private var proResEnded by mutableStateOf(false)
    var captions by mutableStateOf<List<Caption>>(emptyList())
        private set
    private val audioCaptionEnds by derivedStateOf {
        var end = Long.MIN_VALUE
        captions.map { cue ->
            end = maxOf(end, cue.end ?: Long.MAX_VALUE)
            end
        }
    }
    var captionTracks by mutableStateOf<List<CaptionTrack>>(emptyList())
        private set
    var captionTrack by mutableStateOf<CaptionTrack?>(null)
        private set
    var captionError by mutableStateOf("")
        private set
    var captionLoading by mutableStateOf(false)
        private set
    var captionCatalogLoading by mutableStateOf(audio)
        private set
    var captionCatalogError by mutableStateOf("")
        private set
    var captionOffset by mutableLongStateOf(0)
        private set
    var audioSpecs by mutableStateOf(entry.format.uppercase())
        private set
    var listeningMode by mutableStateOf(AudioListeningMode.ORIGINAL)
        private set
    var listeningModeError by mutableStateOf("")
        private set
    private var listeningRequest = 0
    private val captionPreferences = app.getSharedPreferences("venus-caption-sync", Context.MODE_PRIVATE)
    var audioTracks by mutableStateOf<List<AudioTrack>>(emptyList())
        private set
    var audioIndex by mutableStateOf<Int?>(null)
        private set
    var rate: Float by mutableFloatStateOf(previousVideo?.rate ?: 1f)
        private set
    var subtitlePanel by mutableStateOf(false)
    private var originDuration = 0L
    private var base = 0L
    private var nextPosition = entry.position
    private var compatibleId: String? = null
    private var compatibleContinues = false
    private var sourceJob: Job? = null
    private var captionsJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempts = 0
    private var captionWindow = -1L
    private var writer: ProgressWriter? = null
    private var started = false
    private var desired by mutableStateOf(true)
    val intendsPlayback get() = desired
    private val openedAt = SystemClock.elapsedRealtime()
    private var preparingQuality: Quality? = null
    private var closed = false
    private val mediaPath get() = "/api/media/${entry.id}"
    private val controllerFuture = if (audio) MediaController.Builder(app,
        SessionToken(app, ComponentName(app, AudioService::class.java)))
        .setListener(object : MediaController.Listener {
            override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
                if (!closed) syncListeningMode(extras)
            }
        }).buildAsync() else null
    private var video: ExoPlayer? = null
    private var videoDecoders: Map<String, VideoDecoder> = emptyMap()
    private var synchronousVideoCodec = false
    private var videoFrameRendered = false
    private var videoTraffic = AtomicLong()
    private var lastVideoSeekAt: Long? = null
    val deliveryLabel get() = when {
        preparingQuality != null -> "正在准备${preparingQuality?.label}流"
        quality == Quality.Original -> "局域网原文件直读"
        else -> "服务端转码 · HLS"
    }

    init {
        if (!audio) {
            diagnostics?.event(position, "打开视频，${quality.label} · ${decoder.label}")
            createVideo(decoder)
        }
        controllerFuture?.addListener({
            if (closed) return@addListener
            try {
                val controller = controllerFuture.get()
                syncListeningMode(controller.sessionExtras)
                attachPlayer(controller)
                if (player?.currentMediaItem?.mediaId == "native:${entry.id}") {
                    desired = player?.playWhenReady == true
                    sync()
                }
            } catch (error: Exception) {
                phase = PlayerPhase.Failed
                failure = "无法连接音频播放服务。"
            }
        }, ContextCompat.getMainExecutor(app))
        if (!audio && previousVideo == null) scope.launch { loadQueue() }
        sourceJob = scope.launch {
            val savedPosition = async { if (previousVideo == null) readResumePosition(initial) else initial.position }
            if (audio) {
                refreshAudioDetails()
                while (player == null && phase != PlayerPhase.Failed) delay(50)
                val current = player ?: return@launch
                if (current.currentMediaItem?.mediaId == "native:${entry.id}" && current.playbackState != Player.STATE_IDLE) {
                    loadQueue()
                    sync()
                    onPlaybackStateChanged(current.playbackState)
                } else {
                    loadQueue()
                    loadOriginal(savedPosition.await())
                }
                return@launch
            }
            val detail = runCatching { withContext(Dispatchers.IO) { api.json(mediaPath) } }
            if (detail.isFailure) {
                fail(detail.exceptionOrNull()!!)
                return@launch
            }
            val item = detail.getOrThrow()
            if (entry.format.isBlank()) entry = entry.copy(format = item.text("format"))
            originalSize = item.optLong("sizeBytes")
            val metadata = item.optJSONObject("metadata")
            if (metadata != null) {
                proResOriginal = metadata.text("videoCodec").equals("prores", ignoreCase = true)
                diagnostics?.setSource(metadata)
                originDuration = (metadata.optDouble("durationSeconds", 0.0) * 1000).roundToLong()
                val width = metadata.optInt("width")
                val height = metadata.optInt("height")
                if (width > 0 && height > 0) aspect = width.toFloat() / height
                duration = originDuration
                audioTracks = metadata.optJSONArray("audioTracks").objects().mapIndexed { i, track ->
                    AudioTrack(track.nullableLong("streamIndex")?.toInt(), trackLabel(track, "音轨", i),
                        track.optBoolean("defaultTrack"))
                }
                audioIndex = (audioTracks.firstOrNull { it.isDefault } ?: audioTracks.firstOrNull())?.index
                captionTracks = metadata.optJSONArray("subtitleTracks").objects()
                    .mapIndexedNotNull { i, track -> track.nullableLong("streamIndex")?.let {
                        CaptionTrack(it.toString(), trackLabel(track, "字幕", i))
                    } }
            }
            val startQuality = quality
            val start = savedPosition.await()
            if (startQuality == Quality.Original) loadOriginal(start)
            else {
                sourceJob = null
                switchSource(startQuality, start)
            }
        }
        scope.launch {
            var elapsed = 0
            while (true) {
                sync()
                if (proResPlayback == null) {
                    diagnostics?.sample(videoTraffic.get(), video?.isLoading == true, phase, playing,
                        position, bufferAhead, droppedFrames)
                }
                if (captionTrack != null && !audio) loadCaption()
                if (playing && ++elapsed >= 20) {
                    elapsed = 0
                    record()
                }
                delay(250)
            }
        }
    }

    private fun attachPlayer(newPlayer: Player) {
        player = newPlayer
        newPlayer.addListener(this)
    }

    private suspend fun readResumePosition(item: LibraryEntry): Long {
        return try {
            val state = withContext(Dispatchers.IO) { api.json("/api/me/media/${item.id}") }
            if (state.optBoolean("watched")) 0 else state.optLong("positionMs", item.position)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (error is ApiFailure && error.status == 401) onRevoked()
            item.position
        }
    }

    private suspend fun loadQueue() {
        val current = entry
        try {
            val rows = withContext(Dispatchers.IO) {
                JSONArray(api.request("/api/media/${current.id}/queue")).objects()
            }
            val items = rows.map { row ->
                val id = row.getString("id")
                if (id == current.id) current else LibraryEntry(id, row.getString("title"),
                    current.kind, "", false, 0, 0, true)
            }
            if (items.any { it.id == entry.id }) queue = items
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (error is ApiFailure && error.status == 401) onRevoked()
        }
    }

    fun playFromQueue(target: LibraryEntry) {
        cancelAutoNext()
        if (target.id == entry.id) return
        if (!audio) {
            onVideoChange(this, target)
            return
        }
        val current = player ?: return
        val index = (0 until current.mediaItemCount).firstOrNull {
            current.getMediaItemAt(it).mediaId == "native:${target.id}"
        } ?: return
        current.seekTo(index, 0)
        current.play()
    }

    fun changeVideoAutoNext(enabled: Boolean) {
        videoAutoNext = enabled
        playbackPreferences.edit { putBoolean("video-auto-next", enabled) }
        if (!enabled) cancelAutoNext()
    }

    fun cancelAutoNext() {
        nextJob?.cancel()
        nextJob = null
        nextCountdown = null
    }

    private fun scheduleNextVideo() {
        val upcoming = nextEntry ?: return
        cancelAutoNext()
        nextJob = scope.launch {
            for (seconds in 8 downTo 1) {
                nextCountdown = seconds
                delay(1000)
            }
            nextCountdown = null
            onVideoChange(this@NowPlaying, upcoming)
        }
    }

    private fun refreshAudioDetails() {
        audioDetailsJob?.cancel()
        selectCaption(null)
        captionTracks = emptyList()
        captionCatalogLoading = true
        audioSpecs = entry.format.uppercase()
        val path = mediaPath
        audioDetailsJob = scope.launch {
            launch {
                try {
                    val detail = withContext(Dispatchers.IO) { api.json(path) }
                    audioSpecs = audioSpecification(detail)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    if (error is ApiFailure && error.status == 401) onRevoked()
                }
            }
            readAudioCaptions()
        }
    }

    override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
        if (!audio) return
        val id = item?.mediaId?.takeIf { it.startsWith("native:") }?.removePrefix("native:") ?: return
        if (id == entry.id) return
        entry = queue.firstOrNull { it.id == id } ?: entry.copy(id = id,
            title = item.mediaMetadata.title?.toString().orEmpty(), format = "", position = 0, duration = 0)
        originDuration = 0
        position = 0
        buffered = 0
        duration = 0
        started = false
        failure = ""
        refreshAudioDetails()
        sync()
    }

    fun originalPlaybackIntent(context: Context) = if (canOpenOriginal)
        OriginalVideoProvider.openIntent(context, api, entry, originalSize) else null

    private fun createVideo(mode: VideoDecoder) {
        val known = ConcurrentHashMap<String, VideoDecoder>()
        videoDecoders = known
        val selector = MediaCodecSelector { mime, secure, tunnel ->
            val codecs = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunnel)
            if (!mime.startsWith("video/")) codecs else {
                codecs.forEach {
                    if (it.softwareOnly) known[it.name] = VideoDecoder.Software
                    else if (it.hardwareAccelerated) known[it.name] = VideoDecoder.Hardware
                }
                when (mode) {
                    VideoDecoder.Auto -> codecs.sortedBy { if (it.hardwareAccelerated) 0 else if (it.softwareOnly) 2 else 1 }
                    VideoDecoder.Hardware -> codecs.filter { it.hardwareAccelerated }
                    VideoDecoder.Software -> codecs.filter { it.softwareOnly }
                }
            }
        }
        val renderers = DefaultRenderersFactory(app).setMediaCodecSelector(selector).setEnableDecoderFallback(true)
        if (synchronousVideoCodec) renderers.forceDisableMediaCodecAsynchronousQueueing()
        val traffic = AtomicLong()
        videoTraffic = traffic
        diagnostics?.resetTransfer(0)
        val sources = OkHttpDataSource.Factory(api.client).setTransferListener(object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
                if (isNetwork) traffic.addAndGet(bytesTransferred.toLong())
            }
        })
        val next = ExoPlayer.Builder(app, renderers)
            .setAudioAttributes(AudioAttributes.DEFAULT, true).setHandleAudioBecomingNoisy(true)
            .setMediaSourceFactory(DefaultMediaSourceFactory(sources)).build()
        video = next
        attachPlayer(next)
        next.trackSelectionParameters = next.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        next.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(time: AnalyticsListener.EventTime, name: String,
                initializedAt: Long, initializationDuration: Long) {
                if (video !== next) return
                decoderName = name
                activeDecoder = known[name]
                diagnostics?.event(position, "启用解码器 $name，初始化 $initializationDuration 毫秒")
            }

            override fun onVideoInputFormatChanged(time: AnalyticsListener.EventTime, format: Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?) {
                if (video !== next) return
                diagnostics?.setInput(format)
                diagnostics?.let { it.event(position, "解码输入 ${it.input.label}") }
            }

            override fun onDroppedVideoFrames(time: AnalyticsListener.EventTime, dropped: Int, elapsedMs: Long) {
                if (video !== next) return
                droppedFrames += dropped
                diagnostics?.event(position, "掉帧 $dropped 帧，统计窗口 $elapsedMs 毫秒，余量 ${milliseconds(bufferAhead)}")
            }

            override fun onLoadError(time: AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData, error: IOException, wasCanceled: Boolean) {
                if (video !== next || wasCanceled) return
                val status = (error as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.responseCode
                diagnostics?.event(position, "媒体读取失败 · ${status?.let { "HTTP $it" } ?: error.javaClass.simpleName}")
            }
        })
    }

    fun selectDecoder(mode: VideoDecoder) {
        if (proResPlayback != null) return
        if (mode != decoder) replaceVideo(mode, synchronous = false)
    }

    private fun replaceVideo(mode: VideoDecoder, synchronous: Boolean) {
        val previous = video ?: return
        val item = previous.currentMediaItem
        val restorePosition = if (previous.playbackState != Player.STATE_IDLE) previous.currentPosition
            else (position - base).coerceAtLeast(0)
        val gain = previous.volume
        diagnostics?.bufferEnded(position, recovered = false)
        diagnostics?.event(position, if (synchronous) "原档位使用同步解码重试" else "切换至${mode.label}解码")
        diagnostics?.setInput(null)
        decoder = mode
        synchronousVideoCodec = synchronous
        videoFrameRendered = false
        activeDecoder = null
        decoderName = ""
        reconnectJob?.cancel()
        previous.removeListener(this)
        previous.release()
        playing = false
        createVideo(mode)
        val next = video ?: return
        next.volume = gain
        if (item != null && preparingQuality == null) {
            phase = PlayerPhase.Loading
            next.setMediaItem(item, restorePosition)
            next.setPlaybackSpeed(rate)
            next.playWhenReady = desired
            next.prepare()
        }
    }

    private fun loadOriginal(at: Long) {
        base = 0
        quality = Quality.Original
        preparingQuality = null
        if (proResOriginal) {
            loadProRes(at)
            return
        }
        prepare(api.url("$mediaPath/stream").toString(), at, false)
    }

    private fun loadProRes(at: Long) {
        position = safePosition(at)
        buffered = position
        phase = PlayerPhase.Loading
        failure = ""
        playing = false
        proResEnded = false
        videoFrameRendered = false
        activeDecoder = VideoDecoder.Software
        decoderName = "LibVLC"
        diagnostics?.event(position, "使用 LibVLC 软解 ProRes 原片")
        try {
            val target = ProResPlayback.open(app, api, entry, originalSize, position, ::onProResEvent, ::pause)
            proResPlayback = target
            target.speed(rate)
            if (desired) desired = target.play()
        } catch (error: Exception) {
            failProRes(error)
        } catch (error: LinkageError) {
            failProRes(error)
        }
    }

    private fun onProResEvent(event: VlcPlayer.Event) {
        val target = proResPlayback ?: return
        when (event.type) {
            VlcPlayer.Event.Playing -> {
                if (videoFrameRendered) {
                    phase = PlayerPhase.Ready
                    diagnostics?.bufferEnded(position, recovered = true)
                }
                target.speed(rate)
                applyAudio()
                if (desired) {
                    playing = true
                    started = true
                } else target.pause()
            }
            VlcPlayer.Event.Paused -> {
                playing = false
                record()
            }
            VlcPlayer.Event.Buffering -> {
                if (!desired || !videoFrameRendered) return
                if (event.buffering >= 100f) {
                    phase = PlayerPhase.Ready
                    diagnostics?.bufferEnded(position, recovered = true)
                } else if (phase == PlayerPhase.Ready) {
                    phase = PlayerPhase.Buffering
                    val afterSeek = lastVideoSeekAt?.let { SystemClock.elapsedRealtime() - it < 1_500 } == true
                    if (!afterSeek) {
                        stalls++
                        diagnostics?.bufferStarted(position, 0)
                    }
                }
            }
            VlcPlayer.Event.EndReached -> {
                sync()
                if (!videoFrameRendered) {
                    failProRes()
                    return
                }
                val autoAdvance = started && desired && videoAutoNext
                position = duration.takeIf { it > 0 } ?: position
                playing = false
                desired = false
                proResEnded = true
                phase = PlayerPhase.Ready
                target.pause()
                record(true)
                if (autoAdvance) scheduleNextVideo()
            }
            VlcPlayer.Event.EncounteredError -> failProRes()
        }
    }

    private fun releaseProRes() {
        proResPlayback?.close()
        proResPlayback = null
    }

    private fun failProRes(error: Throwable? = null) {
        if (error != null) Log.w("VenusPlayback", "无法启动 LibVLC", error)
        releaseProRes()
        playing = false
        phase = PlayerPhase.Failed
        failure = "内置 LibVLC 无法播放此原片。可用本机播放器打开，或手动选择「兼容」。"
        diagnostics?.bufferEnded(position, recovered = false)
        diagnostics?.event(position, "LibVLC 原片播放失败")
    }

    private fun prepare(url: String, at: Long, hls: Boolean) {
        val target = player ?: return
        if (!audio) {
            diagnostics?.setInput(null)
            diagnostics?.resetTransfer(videoTraffic.get())
            diagnostics?.event(base + at, "准备播放 · $deliveryLabel")
        }
        videoFrameRendered = false
        activeDecoder = null
        decoderName = ""
        phase = PlayerPhase.Loading
        if (audio && queueIndex >= 0) {
            target.setMediaItems(queue.map { item ->
                mediaItem(item, api.url("/api/media/${item.id}/stream").toString(), false)
            }, queueIndex, at.coerceAtLeast(0))
        } else {
            target.setMediaItem(mediaItem(entry, url, hls), at.coerceAtLeast(0))
        }
        target.setPlaybackSpeed(rate)
        target.playWhenReady = desired
        target.prepare()
    }

    private fun mediaItem(item: LibraryEntry, url: String, hls: Boolean): MediaItem {
        val builder = MediaItem.Builder().setUri(url).setMediaId("native:${item.id}")
            .setMediaMetadata(MediaMetadata.Builder().setTitle(item.title).build())
        if (hls) builder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
        return builder.build()
    }

    fun selectQuality(target: Quality) {
        if (audio) return
        switchSource(target, if (ended) 0 else position)
    }

    private fun switchSource(target: Quality, at: Long) {
        cancelAutoNext()
        val previous = compatibleId
        compatibleId = null
        compatibleContinues = false
        sourceJob?.cancel()
        nextPosition = safePosition(at)
        position = nextPosition
        diagnostics?.bufferEnded(position, recovered = false)
        diagnostics?.setInput(null)
        diagnostics?.resetTransfer(videoTraffic.get())
        diagnostics?.event(position, "请求${target.label}档位")
        releaseProRes()
        player?.stop()
        if (target == Quality.Original) {
            cancelCompatible(previous)
            loadOriginal(nextPosition)
            return
        }
        phase = PlayerPhase.Encoding
        preparingQuality = target
        sourceJob = scope.launch {
            cancelCompatible(previous)
            var createdId: String? = null
            try {
                val body = JSONObject().put("quality", target.code).put("positionMs", nextPosition)
                    .put("audioStream", audioIndex ?: JSONObject.NULL).put("copyVideo", false).put("keepQuality", true)
                var state = withContext(Dispatchers.IO) {
                    api.json("$mediaPath/compatible", "POST", body).also { createdId = it.getString("id") }
                }
                val session = state.getString("id")
                compatibleId = session
                for (attempt in 0 until 100) {
                    if (state.text("quality") != target.code) {
                        cancelCompatible(session)
                        compatibleId = null
                        throw IllegalStateException("服务器无法提供所选档位，请手动选择其他画质。")
                    }
                    val playlist = state.text("playlistUrl")
                    if (playlist.isNotBlank() && state.text("phase") in setOf("ready", "complete")) {
                        quality = target
                        preparingQuality = null
                        base = state.optLong("startMs")
                        compatibleContinues = state.optBoolean("continues")
                        prepare(api.url(playlist).toString(), (nextPosition - base).coerceAtLeast(0), true)
                        return@launch
                    }
                    if (state.text("phase") in setOf("failed", "cancelled")) {
                        throw IllegalStateException(state.text("error").ifBlank { "服务器未能生成兼容版。" })
                    }
                    delay(500)
                    state = withContext(Dispatchers.IO) { api.json("$mediaPath/compatible/$session") }
                }
                throw IllegalStateException("等待兼容流超时，请重试。")
            } catch (error: Exception) {
                if (error is CancellationException) {
                    createdId?.takeIf { compatibleId != it }?.let(::cancelCompatible)
                    throw error
                }
                fail(error)
            }
        }
    }

    private fun cancelCompatible(id: String?) {
        if (id == null) return
        CoroutineScope(Dispatchers.IO).launch { runCatching { api.request("$mediaPath/compatible/$id", "DELETE") } }
    }

    fun selectAudio(index: Int?) {
        audioIndex = index
        val current = preparingQuality ?: quality
        if (current != Quality.Original) {
            switchSource(current, position)
        } else applyAudio()
    }

    private fun applyAudio() {
        val selected = audioTracks.indexOfFirst { it.index == audioIndex }
        proResPlayback?.let {
            it.selectAudio(selected)
            return
        }
        val current = player ?: return
        val groups = current.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
            .flatMap { group -> (0 until group.length).map { group to it } }
        val target = groups.getOrNull(selected)
        if (target != null && target.first.isTrackSupported(target.second)) {
            val override = TrackSelectionOverride(target.first.mediaTrackGroup, target.second)
            if (current.trackSelectionParameters.overrides[override.mediaTrackGroup] != override) {
                current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
                    .setOverrideForType(override).build()
            }
        }
    }

    private fun audioSpecification(item: JSONObject): String {
        val metadata = item.optJSONObject("metadata")?.optJSONObject("audio")
        val codec = metadata?.text("codec").orEmpty().uppercase().ifBlank {
            item.text("format").uppercase().ifBlank { entry.format.uppercase() }
        }
        val sampleRate = metadata?.optInt("sampleRate") ?: 0
        val bits = metadata?.optInt("bitsPerSample") ?: 0
        return listOfNotNull(codec.takeIf(String::isNotBlank),
            if (sampleRate > 0) "${(sampleRate / 1000.0).toString().removeSuffix(".0")} kHz" else null,
            if (bits > 0) "$bits 位" else null).joinToString(" · ")
    }

    private suspend fun readAudioCaptions() {
        val owner = entry.id
        captionCatalogLoading = true
        captionCatalogError = ""
        try {
            val context = withContext(Dispatchers.IO) { api.json("$mediaPath/audio") }
            captionTracks = context.optJSONArray("captions").objects().mapNotNull { track ->
                val id = track.text("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
                CaptionTrack(id, track.text("name").ifBlank { "字幕" }, track.text("format"))
            }
            selectCaption(captionTracks.firstOrNull())
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (error is ApiFailure && error.status == 401) onRevoked()
            captionCatalogError = "暂时无法读取字幕列表"
        } finally {
            if (entry.id == owner) captionCatalogLoading = false
        }
    }

    fun retryCaptions() {
        if (captionCatalogError.isNotEmpty()) {
            scope.launch { readAudioCaptions() }
        } else if (captionError.isNotEmpty()) {
            captionWindow = -1L
            loadCaption()
        }
    }

    fun selectCaption(track: CaptionTrack?) {
        captionsJob?.cancel()
        captionTrack = track
        captions = emptyList()
        captionError = ""
        captionLoading = false
        if (audio) {
            captionOffset = track?.let { captionPreferences.getLong(captionKey(it), 0L) } ?: 0L
            if (track == null) subtitlePanel = false
        }
        captionWindow = -1
        loadCaption()
    }

    private fun captionKey(track: CaptionTrack) = "${entry.id}:${track.id}"

    fun adjustAudioCaption(offset: Long) {
        val track = captionTrack ?: return
        if (!audio) return
        captionOffset = offset.coerceIn(-5000L, 5000L)
        captionPreferences.edit {
            if (captionOffset == 0L) remove(captionKey(track))
            else putLong(captionKey(track), captionOffset)
        }
    }

    fun audioCaptionFrame(): AudioCaptionFrame {
        val time = position - captionOffset
        val rows = captions
        var low = 0
        var high = rows.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (rows[middle].start <= time) low = middle + 1 else high = middle
        }
        for (index in low - 1 downTo 0) {
            if (audioCaptionEnds[index] <= time) break
            val cue = rows[index]
            if (cue.end == null || time < cue.end) return AudioCaptionFrame(index, low)
        }
        return AudioCaptionFrame(-1, low)
    }

    fun audioCaptionPlaceholder() = when {
        captionLoading -> "正在读取字幕"
        captionError.isNotEmpty() -> "无法读取字幕"
        duration > 0 && position >= duration -> "音频已播完"
        else -> ""
    }

    private fun loadCaption() {
        val track = captionTrack ?: return
        val window = if (audio) 0 else position / 60_000
        if (window == captionWindow) return
        captionWindow = window
        captionsJob?.cancel()
        captions = emptyList()
        captionLoading = true
        captionsJob = scope.launch {
            val path = if (audio) "$mediaPath/captions/${Uri.encode(track.id)}"
                else "$mediaPath/video-subtitles/${track.id}?window=$window"
            try {
                captions = withContext(Dispatchers.IO) {
                    val rows = JSONArray(api.request(path)).objects()
                    rows.map { Caption(it.optLong("startMs"), it.nullableLong("endMs"), it.text("text")) }
                        .sortedBy { it.start }
                }
                captionError = ""
                captionLoading = false
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (error is ApiFailure && error.status == 401) onRevoked()
                captionError = "当前字幕暂时无法读取。"
                captionLoading = false
            }
        }
    }

    fun toggle() {
        cancelAutoNext()
        if (phase in setOf(PlayerPhase.Offline, PlayerPhase.Failed)) {
            retry()
            return
        }
        proResPlayback?.let {
            when {
                proResEnded -> {
                    desired = true
                    switchSource(Quality.Original, 0)
                }
                desired -> pause()
                else -> desired = it.play()
            }
            return
        }
        val current = player
        if (current?.playbackState == Player.STATE_ENDED) {
            seek(0)
            desired = true
            current.play()
            return
        }
        desired = !desired
        player?.playWhenReady = desired
        if (!desired) {
            diagnostics?.bufferEnded(position, recovered = false)
            record()
        }
    }

    fun pause() {
        desired = false
        diagnostics?.bufferEnded(position, recovered = false)
        reconnectJob?.cancel()
        val embedded = proResPlayback
        if (embedded != null) {
            sync()
            embedded.pause()
        } else player?.pause()
        record()
    }

    fun seek(at: Long) {
        cancelAutoNext()
        val target = safePosition(at)
        if (!audio) {
            diagnostics?.bufferEnded(position, recovered = false)
            diagnostics?.event(target, "调整进度")
            lastVideoSeekAt = SystemClock.elapsedRealtime()
        }
        val embedded = proResPlayback
        if (embedded != null) {
            if (proResEnded || !embedded.seek(target)) switchSource(Quality.Original, target)
            else {
                position = target
                record()
            }
        } else if (!audio && (phase == PlayerPhase.Encoding || compatibleId != null && target !in base..buffered)) {
            switchSource(preparingQuality ?: quality, target)
        } else {
            val current = player ?: return
            current.seekTo((target - base).coerceAtLeast(0))
            position = target
            record()
        }
        if (!audio) loadCaption()
    }

    fun setSpeed(speed: Float, remember: Boolean = true) {
        if (remember) rate = speed
        val embedded = proResPlayback
        if (embedded != null) embedded.speed(speed) else player?.setPlaybackSpeed(speed)
    }

    var localVolume: Float
        get() = proResPlayback?.volume ?: player?.volume ?: 1f
        set(value) {
            val embedded = proResPlayback
            if (embedded != null) embedded.volume = value else player?.volume = value
        }

    private fun syncListeningMode(extras: Bundle) {
        listeningMode = AudioListeningMode.fromId(extras.getString(AudioService.LISTENING_MODE_KEY))
            ?: AudioListeningMode.ORIGINAL
    }

    fun selectListeningMode(mode: AudioListeningMode) {
        val controller = player as? MediaController ?: return
        val request = ++listeningRequest
        listeningModeError = ""
        val arguments = Bundle().apply { putString(AudioService.LISTENING_MODE_KEY, mode.id) }
        val result = controller.sendCustomCommand(AudioService.SET_LISTENING_MODE, arguments)
        result.addListener({
            if (!closed && request == listeningRequest &&
                runCatching { result.get().resultCode }.getOrNull() != SessionResult.RESULT_SUCCESS) {
                listeningModeError = "暂时无法切换听感。"
            }
        }, ContextCompat.getMainExecutor(app))
    }

    fun retry() = resume(resetAttempts = true)

    private fun resume(resetAttempts: Boolean) {
        if (resetAttempts) {
            reconnectJob?.cancel()
            reconnectAttempts = 0
        }
        if (audio) {
            desired = true
            loadOriginal(position)
        } else {
            desired = true
            switchSource(preparingQuality ?: quality, position)
        }
    }

    fun record(ended: Boolean = this.ended) {
        if (audio || !started) return
        if (writer == null) writer = ProgressWriter(api, entry.id)
        writer?.save(position, duration, ended)
    }

    override fun onTracksChanged(tracks: Tracks) {
        scope.launch {
            delay(1)
            if (quality == Quality.Original && !audio && phase != PlayerPhase.Encoding) applyAudio()
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        playing = isPlaying
        if (isPlaying) started = true
        else if (phase == PlayerPhase.Ready) record()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (audio) desired = playWhenReady
    }

    override fun onRenderedFirstFrame() {
        if (firstFrameMs < 0) firstFrameMs = SystemClock.elapsedRealtime() - openedAt
        if (!videoFrameRendered) diagnostics?.event(position, "画面已渲染")
        if (!videoFrameRendered && synchronousVideoCodec) {
            val format = video?.videoFormat
            Log.i("VenusPlayback", "同步模式已出画：档位=${quality.code}，解码器=$decoderName，" +
                "编码=${format?.sampleMimeType}，尺寸=${format?.width}×${format?.height}，色彩=${format?.colorInfo}")
        }
        videoFrameRendered = true
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        if (videoSize.width > 0 && videoSize.height > 0) {
            aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
        }
    }

    override fun onPlaybackStateChanged(state: Int) {
        if (state == Player.STATE_IDLE) return
        val afterSeek = lastVideoSeekAt?.let { SystemClock.elapsedRealtime() - it < 1_500 } == true
        if (state == Player.STATE_BUFFERING && started && desired && phase == PlayerPhase.Ready && !afterSeek) {
            stalls++
            diagnostics?.bufferStarted(position, bufferAhead)
        }
        phase = when (state) {
            Player.STATE_BUFFERING -> if (started) PlayerPhase.Buffering else PlayerPhase.Loading
            else -> PlayerPhase.Ready
        }
        if (state == Player.STATE_READY) {
            diagnostics?.bufferEnded(position, recovered = true)
            reconnectAttempts = 0
            sync()
            if (!audio && player?.currentTracks?.isTypeSelected(C.TRACK_TYPE_VIDEO) == false) {
                if (decoder != VideoDecoder.Auto) {
                    failDecoder()
                } else {
                    phase = PlayerPhase.Failed
                    failure = "设备无法解码此视频。"
                }
                diagnostics?.event(position, "未找到可解码的视频轨道")
                player?.pause()
                return
            }
            if (quality == Quality.Original && !audio) onTracksChanged(player?.currentTracks ?: Tracks.EMPTY)
        }
        if (state == Player.STATE_ENDED) {
            diagnostics?.bufferEnded(position, recovered = false)
            diagnostics?.event(position, "当前流播放结束")
            sync()
            if (!audio && compatibleContinues && desired && position > base + 1_000 &&
                (originDuration == 0L || position + 1_000 < originDuration)) {
                switchSource(quality, position)
                return
            }
            val autoAdvance = !audio && started && desired && videoAutoNext
            compatibleContinues = false
            desired = false
            record(true)
            if (autoAdvance) scheduleNextVideo()
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        val status = generateSequence(error as Throwable) { it.cause }
            .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull()?.responseCode
        diagnostics?.bufferEnded(position, recovered = false)
        diagnostics?.event(position, "播放错误 · ${error.errorCodeName}${status?.let { " · HTTP $it" }.orEmpty()}")
        if (status == 401) {
            onRevoked()
            return
        }
        val network = error.errorCode in setOf(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
        val renderer = error as? ExoPlaybackException
        val mime = renderer?.rendererFormat?.sampleMimeType.orEmpty()
        val initialVideoFailure = renderer?.type == ExoPlaybackException.TYPE_RENDERER && (
            mime.startsWith("video/") || renderer.rendererName.orEmpty().contains("Video", ignoreCase = true)
        )
        if (!audio && status == null && initialVideoFailure && retrySynchronousVideo(error)) return
        if (!audio && decoder != VideoDecoder.Auto && initialVideoFailure) {
            failDecoder()
            return
        }
        phase = if (network) PlayerPhase.Offline else PlayerPhase.Failed
        failure = if (network) "请检查手机和平板与电脑的网络连接。" else "无法继续播放此文件。"
        if (network) reconnect()
    }

    private fun retrySynchronousVideo(error: PlaybackException): Boolean {
        if (videoFrameRendered || preparingQuality != null || decoder == VideoDecoder.Software ||
            error.errorCode !in setOf(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODING_FAILED)) return false
        if (synchronousVideoCodec) {
            Log.w("VenusPlayback", "同步模式起播失败：档位=${quality.code}，错误=${error.errorCodeName}")
            return false
        }
        val failedPlayer = video ?: return false
        if (!videoDecoders.containsValue(VideoDecoder.Hardware)) return false
        scope.launch {
            // 等播放器完成错误派发，再替换实例。用户切换媒体时放弃这次重试。
            yield()
            if (closed || video !== failedPlayer || failedPlayer.playerError !== error || preparingQuality != null) return@launch
            Log.i("VenusPlayback", "视频解码起播失败，原档位改用同步模式重试：档位=${quality.code}，错误=${error.errorCodeName}")
            replaceVideo(decoder, synchronous = true)
        }
        return true
    }

    private fun failDecoder() {
        phase = PlayerPhase.Failed
        failure = "此视频无法使用${decoder.label}。可切换解码方式。"
    }

    private fun reconnect() {
        if (!desired || reconnectAttempts >= 3) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(3500L * ++reconnectAttempts)
            if (phase == PlayerPhase.Offline && desired) resume(resetAttempts = false)
        }
    }

    private fun fail(error: Throwable) {
        if (error is CancellationException) return
        diagnostics?.bufferEnded(position, recovered = false)
        diagnostics?.event(position, "播放准备失败 · ${(error as? ApiFailure)?.let { "HTTP ${it.status}" } ?: error.javaClass.simpleName}")
        if (error is ApiFailure && error.status == 401) {
            onRevoked()
            return
        }
        phase = if (error is java.net.ConnectException || error is java.net.SocketTimeoutException) PlayerPhase.Offline
            else PlayerPhase.Failed
        failure = if (error is ApiFailure || error is IllegalStateException) error.message.orEmpty()
            else "无法连接服务器或读取媒体。"
        if (phase == PlayerPhase.Offline && player != null) reconnect()
    }

    private fun sync() {
        proResPlayback?.let { embedded ->
            if (!proResEnded) {
                embedded.position.takeIf { it > 0 }?.let { position = it }
                embedded.duration.takeIf { it > 0 }?.let { duration = it }
                buffered = position
                embedded.stats?.let { stats ->
                    droppedFrames = stats.lostPictures.coerceAtLeast(0)
                    if (stats.displayedPictures > 0 && !videoFrameRendered) {
                        onRenderedFirstFrame()
                        phase = PlayerPhase.Ready
                    }
                }
            }
            return
        }
        val current = player ?: return
        if (current.currentMediaItem?.mediaId != "native:${entry.id}" || phase == PlayerPhase.Encoding ||
            current.playbackState == Player.STATE_IDLE) return
        position = base + current.currentPosition.coerceAtLeast(0)
        buffered = base + current.bufferedPosition.coerceAtLeast(0)
        duration = if (originDuration > 0) originDuration else current.duration.takeIf { it > 0 } ?: 0
        playing = current.isPlaying
    }

    private fun safePosition(at: Long) = at.coerceIn(0, if (duration > 0) duration - 1 else Long.MAX_VALUE)

    override fun close() {
        if (closed) return
        closed = true
        cancelAutoNext()
        if (!audio) {
            record()
            writer?.close()
        }
        sourceJob?.cancel()
        captionsJob?.cancel()
        reconnectJob?.cancel()
        scope.coroutineContext[Job]?.cancel()
        releaseProRes()
        player?.removeListener(this)
        video?.release()
        controllerFuture?.let { MediaController.releaseFuture(it) }
        cancelCompatible(compatibleId)
    }
}

private fun trackLabel(track: JSONObject, fallback: String, index: Int): String =
    listOf(track.text("title"), track.text("language").takeUnless { it == "und" }.orEmpty(), track.text("codec"))
        .filter(String::isNotBlank).joinToString(" · ").ifBlank { "$fallback ${index + 1}" }
