package com.venus.stream.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import kotlin.math.roundToInt

internal class ProResPlayback private constructor(
    private val context: Context,
    private val descriptor: ParcelFileDescriptor,
    private val engine: LibVLC,
    private val player: MediaPlayer,
    focusLost: () -> Unit
) : AutoCloseable {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener { if (it < 0 && !closed) focusLost() }
        .build()
    private var layout: VLCVideoLayout? = null
    private var closed = false
    private var wantsPlay = false
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (wantsPlay && intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) focusLost()
        }
    }

    val position get() = player.time
    val duration get() = player.length
    val stats get() = player.media?.let { media ->
        try {
            media.stats
        } finally {
            media.release()
        }
    }

    var volume: Float
        get() = player.volume.takeIf { it >= 0 }?.div(100f) ?: 1f
        set(value) { player.setVolume((value * 100).roundToInt()) }

    fun attach(view: VLCVideoLayout) {
        if (closed) return
        layout?.let(::detach)
        layout = view
        player.attachViews(view, null, false, false)
        if (wantsPlay) player.play()
    }

    fun detach(view: VLCVideoLayout) {
        if (layout !== view) return
        player.detachViews()
        layout = null
    }

    fun scale(fill: Boolean) {
        if (closed) return
        player.setVideoScale(if (fill) MediaPlayer.ScaleType.SURFACE_FIT_SCREEN else MediaPlayer.ScaleType.SURFACE_BEST_FIT)
    }

    fun play(): Boolean {
        if (wantsPlay) return true
        if (audio?.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        try {
            ContextCompat.registerReceiver(context, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (error: RuntimeException) {
            audio.abandonAudioFocusRequest(focus)
            throw error
        }
        wantsPlay = true
        if (layout != null) player.play()
        return true
    }

    fun pause() {
        if (player.isPlaying) player.pause()
        abandonFocus()
    }

    private fun abandonFocus() {
        if (!wantsPlay) return
        wantsPlay = false
        context.unregisterReceiver(noisy)
        audio?.abandonAudioFocusRequest(focus)
    }

    fun seek(target: Long): Boolean = player.isSeekable && player.setTime(target) >= 0

    fun speed(value: Float) = player.setRate(value)

    fun selectAudio(index: Int) {
        val track = player.audioTracks?.filter { it.id >= 0 }?.getOrNull(index) ?: return
        if (player.audioTrack != track.id) player.setAudioTrack(track.id)
    }

    override fun close() {
        if (closed) return
        closed = true
        player.setEventListener(null)
        layout?.let(::detach)
        abandonFocus()
        // 等待网络读取结束可能阻塞，视频视图先在主线程解绑。
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                descriptor.use {
                    try {
                        player.stop()
                    } finally {
                        try {
                            player.release()
                        } finally {
                            engine.release()
                        }
                    }
                }
            }.onFailure { Log.w("VenusPlayback", "释放 LibVLC 失败", it) }
        }
    }

    companion object {
        fun open(
            context: Context, api: DeviceApi, entry: LibraryEntry, size: Long, start: Long,
            onEvent: (MediaPlayer.Event) -> Unit, onFocusLost: () -> Unit
        ): ProResPlayback {
            val descriptor = OriginalVideoProvider.openEmbedded(context, api, entry, size)
            var engine: LibVLC? = null
            var player: MediaPlayer? = null
            var opened = false
            try {
                val lib = LibVLC(context, arrayListOf("--stats", "--no-video-title-show"))
                engine = lib
                val target = MediaPlayer(lib)
                player = target
                val media = Media(lib, descriptor.fileDescriptor)
                try {
                    media.setHWDecoderEnabled(false, false)
                    media.addOption(":no-spu")
                    if (start > 0) media.addOption(":start-time=${start / 1000.0}")
                    target.media = media
                } finally {
                    media.release()
                }
                target.setEventListener { onEvent(it) }
                return ProResPlayback(context, descriptor, lib, target, onFocusLost).also { opened = true }
            } finally {
                if (!opened) {
                    runCatching { player?.release() }
                    runCatching { engine?.release() }
                    runCatching { descriptor.close() }
                }
            }
        }
    }
}
