package com.venus.stream.companion

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

internal class DesktopLyrics(
    private val context: Context,
    private val dismiss: () -> Unit,
    private val openPlayer: () -> Unit,
) {
    private val manager = context.getSystemService(WindowManager::class.java)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var content: LinearLayout? = null
    private var lyric: TextView? = null
    private var position: Pair<Int, Int>? = null
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.TOP or Gravity.LEFT }

    fun show(text: String): Boolean {
        val active = lyric
        if (active != null) {
            active.text = text
            return true
        }
        val line = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            setPadding(dp(12), dp(8), dp(1), dp(8))
            this.text = text
            setOnClickListener { openPlayer() }
        }
        val close = TextView(context).apply {
            this.text = "×"
            contentDescription = "关闭桌面歌词"
            setTextColor(0xFFBAC4D2.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            setOnClickListener { dismiss() }
        }
        val bubble = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(0xF51C2330.toInt())
                setStroke(dp(1), 0xFF4A5568.toInt())
                cornerRadius = dp(15).toFloat()
            }
            addView(line, LinearLayout.LayoutParams(0, -2, 1f))
            addView(close, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        installDrag(line, bubble)
        place()
        return try {
            manager.addView(bubble, params)
            content = bubble
            lyric = line
            bubble.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (content === bubble && bottom - top != oldBottom - oldTop) updateLayout()
            }
            true
        } catch (_: WindowManager.BadTokenException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun hide() {
        val view = content ?: return
        content = null
        lyric = null
        try { manager.removeViewImmediate(view) } catch (_: IllegalArgumentException) { }
    }

    fun updateLayout() {
        val view = content ?: return
        place(view.height)
        try { manager.updateViewLayout(view, params) } catch (_: IllegalArgumentException) { hide() }
    }

    private fun place(height: Int = dp(76)) {
        val screen = if (Build.VERSION.SDK_INT >= 30) {
            val metrics = manager.currentWindowMetrics
            val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            (metrics.bounds.width() - bars.left - bars.right) to
                (metrics.bounds.height() - bars.top - bars.bottom)
        } else {
            context.resources.displayMetrics.run { widthPixels to heightPixels }
        }
        val margin = dp(10)
        params.width = minOf(screen.first - 2 * margin, dp(440)).coerceAtLeast(dp(100))
        val defaultX = (screen.first - params.width) / 2
        val defaultY = (screen.second * .73f).roundToInt()
        params.x = (position?.first ?: defaultX).coerceIn(margin, maxOf(margin, screen.first - params.width - margin))
        params.y = (position?.second ?: defaultY).coerceIn(margin, maxOf(margin, screen.second - height - margin))
    }

    private fun installDrag(target: View, bubble: View) {
        var startX = 0f
        var startY = 0f
        var left = 0
        var top = 0
        var moved = false
        target.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    left = params.x
                    top = params.y
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val x = (event.rawX - startX).roundToInt()
                    val y = (event.rawY - startY).roundToInt()
                    if (moved || abs(x) > touchSlop || abs(y) > touchSlop) {
                        moved = true
                        position = (left + x) to (top + y)
                        updateLayout()
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) view.performClick() else {
                    position = params.x to params.y
                    bubble.announceForAccessibility("桌面歌词位置已更新")
                }
            }
            true
        }
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
}
