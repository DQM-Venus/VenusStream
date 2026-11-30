package com.venus.stream.companion

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal enum class GestureKind { Brightness, Volume, Seek, Back, Forward, Speed }

internal data class GestureFeedback(
    val kind: GestureKind, val value: String, val level: Float? = null,
    val active: Boolean = false
)

internal class PlaybackLevels(private val host: Activity, private val now: NowPlaying) {
    private val window = host.window
    private val originalBrightness = window.attributes.screenBrightness
    private val audio = host.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val stream = AudioManager.STREAM_MUSIC
    private val maximum = audio.getStreamMaxVolume(stream).coerceAtLeast(1)
    private val minimum = if (android.os.Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0
    private val adjustableVolume = maximum - minimum
    private val fixed get() = audio.isVolumeFixed || adjustableVolume <= 0

    fun brightness(): Float = window.attributes.screenBrightness.takeIf { it >= 0 }
        ?: (Settings.System.getInt(host.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
            .coerceIn(.01f, 1f)

    fun brightness(level: Float): Float {
        val value = level.coerceIn(.01f, 1f)
        window.attributes = window.attributes.apply { screenBrightness = value }
        return value
    }

    fun volume(): Float = if (fixed) now.player?.volume ?: 1f
        else ((audio.getStreamVolume(stream) - minimum) / adjustableVolume.toFloat()).coerceIn(0f, 1f)

    fun volume(level: Float): Float {
        val value = level.coerceIn(0f, 1f)
        if (fixed) now.player?.volume = value
        else {
            val target = minimum + (value * adjustableVolume).roundToInt()
            if (target != audio.getStreamVolume(stream)) audio.setStreamVolume(stream, target, 0)
        }
        return volume()
    }

    fun restore() {
        if (window.attributes.screenBrightness != originalBrightness) {
            window.attributes = window.attributes.apply { screenBrightness = originalBrightness }
        }
    }
}

private enum class PointerAction { Tap, Cancel, Horizontal, Vertical }

private suspend fun AwaitPointerEventScope.track(down: PointerInputChange, block: (Offset) -> Unit): Boolean {
    while (true) {
        val event = awaitPointerEvent()
        val drag = event.changes.firstOrNull { it.id == down.id } ?: return false
        if (drag.isConsumed || event.changes.any { it.id != down.id && it.pressed }) return false
        drag.consume()
        block(drag.position - down.position)
        if (!drag.pressed) return true
    }
}

internal fun Modifier.videoGestures(
    now: NowPlaying, levels: PlaybackLevels?, locked: Boolean,
    toggleControls: () -> Unit, report: (GestureFeedback?) -> Unit
): Modifier = pointerInput(now, levels, locked) {
    if (locked) return@pointerInput
    val edge = 16.dp.toPx()
    val doubleTapTime = viewConfiguration.doubleTapTimeoutMillis
    coroutineScope {
        val jobs = this
        var pendingTap: Job? = null
        var tapTime = Long.MIN_VALUE
        var tapLeft = false
        awaitEachGesture {
            val down = awaitFirstDown()
            if (down.position.x < edge || down.position.x > size.width - edge) return@awaitEachGesture
            down.consume()
            val left = down.position.x <= size.width / 2f
            var offset = Offset.Zero
            var at = down.uptimeMillis
            val action = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                var detected: PointerAction? = null
                while (detected == null) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null || change.isConsumed || event.changes.any { it.id != down.id && it.pressed }) {
                        detected = PointerAction.Cancel
                    } else {
                        offset = change.position - down.position
                        at = change.uptimeMillis
                        detected = when {
                            !change.pressed -> PointerAction.Tap
                            offset.getDistance() <= viewConfiguration.touchSlop -> null
                            abs(offset.x) >= abs(offset.y) -> PointerAction.Horizontal
                            else -> PointerAction.Vertical
                        }
                        if (detected != null) change.consume()
                    }
                }
                detected
            }
            when (action) {
                PointerAction.Tap -> {
                    if (pendingTap?.isActive == true && tapLeft == left && at - tapTime <= doubleTapTime) {
                        pendingTap?.cancel()
                        now.seek(now.position + if (left) -15_000 else 15_000)
                        report(GestureFeedback(if (left) GestureKind.Back else GestureKind.Forward, "15"))
                    } else {
                        if (pendingTap?.isActive == true) { pendingTap?.cancel(); toggleControls() }
                        tapTime = at
                        tapLeft = left
                        pendingTap = jobs.launch {
                            delay(doubleTapTime)
                            toggleControls()
                        }
                    }
                }
                PointerAction.Cancel -> Unit
                PointerAction.Horizontal -> {
                    if (now.duration <= 0) return@awaitEachGesture
                    pendingTap?.cancel()
                    val start = now.position
                    val range = (now.duration * .35f).toLong().coerceIn(20_000, 180_000)
                    var position = start
                    fun preview(move: Offset, active: Boolean) {
                        position = (start + (move.x / size.width.coerceAtLeast(1) * range).roundToLong())
                            .coerceIn(0, (now.duration - 1).coerceAtLeast(0))
                        report(GestureFeedback(GestureKind.Seek, clock(position), active = active))
                    }
                    preview(offset, true)
                    if (track(down) { offset = it; preview(it, true) }) {
                        now.seek(position)
                        preview(offset, false)
                    } else report(null)
                }
                PointerAction.Vertical -> {
                    val controls = levels ?: return@awaitEachGesture
                    val span = (size.height * .58f).coerceAtLeast(120.dp.toPx())
                    pendingTap?.cancel()
                    val start = if (left) controls.brightness() else controls.volume()
                    val kind = if (left) GestureKind.Brightness else GestureKind.Volume
                    fun adjust(move: Offset, active: Boolean) {
                        val desired = (start - move.y / span).coerceIn(0f, 1f)
                        val actual = if (left) controls.brightness(desired) else controls.volume(desired)
                        report(GestureFeedback(kind, "${(actual * 100).roundToInt()}%", actual, active))
                    }
                    adjust(offset, true)
                    if (track(down) { offset = it; adjust(it, true) }) adjust(offset, false) else report(null)
                }
                null -> {
                    pendingTap?.cancel()
                    if (!now.playing) return@awaitEachGesture
                    now.setSpeed(2f, remember = false)
                    report(GestureFeedback(GestureKind.Speed, "2×", active = true))
                    try { track(down) {} } finally {
                        now.setSpeed(now.rate, remember = false)
                        report(null)
                    }
                }
            }
        }
    }
}
