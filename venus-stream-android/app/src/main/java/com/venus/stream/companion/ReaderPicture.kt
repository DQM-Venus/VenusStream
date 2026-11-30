@file:Suppress("DEPRECATION")

package com.venus.stream.companion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorFilter
import android.graphics.ImageDecoder
import android.graphics.Movie
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import android.widget.ImageView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer

internal sealed interface ReaderImage {
    val width: Int
    val height: Int
    val byteCount: Int
    val ratio: Float get() = width.toFloat() / height

    class Still(override val width: Int, override val height: Int, val tiles: List<Bitmap>) : ReaderImage {
        override val byteCount = tiles.sumOf { it.allocationByteCount }
    }

    class Animation(override val width: Int, override val height: Int, val bytes: ByteArray, val sample: Int) :
        ReaderImage {
        override val byteCount = bytes.size
    }
}

internal fun decodeReaderImage(bytes: ByteArray, original: Boolean): ReaderImage {
    val maxPixels = if (original) 12_000_000 else 3_400_000
    val gif = bytes.size >= 6 && String(bytes, 0, 3, Charsets.US_ASCII) == "GIF"
    val webp = bytes.size > 20 && String(bytes, 8, 8, Charsets.US_ASCII) == "WEBPVP8X" &&
        (bytes[20].toInt() and 2) != 0
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val width = bounds.outWidth
    val height = bounds.outHeight
    if (width <= 0 || height <= 0) throw IOException("图片无法解码。")
    if (gif || (webp && Build.VERSION.SDK_INT >= 28)) {
        val sample = imageSample(width, height, minOf(maxPixels, 8_000_000))
        return ReaderImage.Animation(width, height, bytes, sample)
    }
    val pixels = width.toLong() * height
    val mimeType = bounds.outMimeType
    if ((pixels > 64_000_000 || (original && (pixels > maxPixels || width > 4096))) &&
        (mimeType == "image/jpeg" || mimeType == "image/png" || mimeType == "image/webp")) {
        return RegionImage(bytes, width, height, mimeType)
    }

    val bitmap = decodeReaderBitmap(bytes, maxPixels)
    if (bitmap.height <= 4096) return ReaderImage.Still(bitmap.width, bitmap.height, listOf(bitmap))
    // 独立绘制每个分片，避免把超高页面作为单张纹理上传给显卡。
    val bitmapWidth = bitmap.width
    val bitmapHeight = bitmap.height
    val tiles = (0 until bitmapHeight step 2048).map { top ->
        Bitmap.createBitmap(bitmap, 0, top, bitmapWidth, minOf(2048, bitmapHeight - top))
    }
    bitmap.recycle()
    return ReaderImage.Still(bitmapWidth, bitmapHeight, tiles)
}

internal enum class ReaderZoom { In, Out, Reset }
internal const val MAX_LONG_PAGE_HEIGHT = 200_000

@Composable
internal fun ReaderPicture(book: ReadManifest, page: ReadEntry, data: ReaderData, original: Boolean,
                           modifier: Modifier, long: Boolean = false, playing: Boolean,
                           decodeVisible: Boolean = playing, contrast: ColorFilter? = null, sharpened: Modifier = Modifier,
                           visibleY: (() -> IntRange?)? = null,
                           zoomCommand: Pair<Int, ReaderZoom>? = null, onZoom: (Boolean) -> Unit = {},
                           onTap: (Int) -> Unit) {
    var retry by remember(page.id) { mutableIntStateOf(0) }
    var image by remember(page.id) { mutableStateOf<ReaderImage?>(null) }
    var drawable by remember(page.id) { mutableStateOf<Drawable?>(null) }
    var error by remember(page.id) { mutableStateOf("") }
    var scale by remember(page.id) { mutableFloatStateOf(1f) }
    var pan by remember(page.id) { mutableStateOf(Offset.Zero) }
    val latestTap by rememberUpdatedState(onTap)
    val latestZoom by rememberUpdatedState(onZoom)

    LaunchedEffect(page.id, original, retry) {
        error = ""
        try {
            val loaded = data.regionTiles.visible { data.picture(book, page, original) }
            val animation = if (loaded is ReaderImage.Animation) withContext(Dispatchers.IO) {
                animationDrawable(loaded)
            } else null
            drawable = animation
            image = loaded
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            error = friendly(failure)
        }
    }
    LaunchedEffect(playing) {
        if (!playing) {
            scale = 1f
            pan = Offset.Zero
        }
    }

    BoxWithConstraints(if (long) modifier else modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        val picture = image
        val ratio = picture?.ratio ?: data.proportion(page)
        val density = LocalDensity.current
        val pageWidth = if (long) minOf(maxWidth, with(density) { MAX_LONG_PAGE_HEIGHT.toDp() } * ratio) else maxWidth
        val viewportWidth = with(density) { pageWidth.toPx() }
        val viewportHeight = if (long) viewportWidth / ratio else with(density) { maxHeight.toPx() }
        val viewport = if (long) Modifier.width(pageWidth).aspectRatio(ratio) else Modifier.fillMaxSize()
        val pixelZoom = if (picture is RegionImage && original && viewportWidth > 0f && viewportHeight > 0f) {
            maxOf(picture.width / viewportWidth, picture.height / viewportHeight)
        } else 1f
        val zoomLimit = maxOf(4f, pixelZoom)
        fun constrainPan(offset: Offset, zoom: Float): Offset {
            val contentWidth = minOf(viewportWidth, viewportHeight * ratio)
            val contentHeight = minOf(viewportHeight, viewportWidth / ratio)
            val x = ((contentWidth * zoom - viewportWidth) / 2).coerceAtLeast(0f)
            val y = ((contentHeight * zoom - viewportHeight) / 2).coerceAtLeast(0f)
            return Offset(offset.x.coerceIn(-x, x), offset.y.coerceIn(-y, y))
        }
        val zoomAt by rememberUpdatedState<(Offset) -> Unit> { point ->
            val next = if (scale > 1.01f) 1f else maxOf(2f, pixelZoom)
            val center = Offset(viewportWidth / 2, viewportHeight / 2)
            pan = constrainPan((point - center) * (1f - next), next)
            scale = next
            latestZoom(next > 1.01f)
        }
        LaunchedEffect(zoomCommand) {
            if (zoomCommand != null) {
                scale = when (zoomCommand.second) {
                    ReaderZoom.In -> (scale * 1.35f).coerceAtMost(zoomLimit)
                    ReaderZoom.Out -> (scale / 1.35f).coerceAtLeast(1f)
                    ReaderZoom.Reset -> 1f
                }
                pan = constrainPan(pan, scale)
                latestZoom(scale > 1.01f)
            }
        }
        val tap = Modifier.pointerInput(page.id, long) {
            detectTapGestures(onTap = { point ->
                latestTap(when {
                    long || scale > 1.01f -> 0
                    point.x < size.width * .27f -> -1
                    point.x > size.width * .73f -> 1
                    else -> 0
                })
            }, onDoubleTap = { if (image != null) zoomAt(it) })
        }
        val transform = if (picture == null) Modifier else {
            val transformer = rememberTransformableState { zoom, delta, _ ->
                val next = (scale * zoom).coerceIn(1f, zoomLimit)
                pan = constrainPan(pan + delta, next)
                scale = next
                latestZoom(next > 1.01f)
            }
            Modifier.transformable(state = transformer, canPan = { scale > 1.01f })
        }
        val clipAnimatedZoom = if (picture is ReaderImage.Animation && scale > 1.01f) Modifier.clipToBounds() else Modifier
        Box(viewport.then(tap).then(transform).then(clipAnimatedZoom).semantics { contentDescription = page.name },
            contentAlignment = Alignment.Center) {
            when (picture) {
                is ReaderImage.Still -> {
                    val paint = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
                    val destination = remember { RectF() }
                    val clip = remember { Rect() }
                    Canvas(Modifier.fillMaxSize().then(sharpened)) {
                        paint.colorFilter = contrast
                        val factor = minOf(size.width / picture.width, size.height / picture.height) * scale
                        val left = (size.width - picture.width * factor) / 2 + pan.x
                        val top = (size.height - picture.height * factor) / 2 + pan.y
                        val canvas = drawContext.canvas.nativeCanvas
                        val saved = canvas.save()
                        if (canvas.clipRect(0f, 0f, size.width, size.height) && canvas.getClipBounds(clip)) {
                            var offset = 0
                            for (tile in picture.tiles) {
                                destination.set(left, top + offset * factor, left + picture.width * factor,
                                    top + (offset + tile.height) * factor)
                                if (destination.intersects(clip.left.toFloat(), clip.top.toFloat(),
                                        clip.right.toFloat(), clip.bottom.toFloat())) {
                                    canvas.drawBitmap(tile, null, destination, paint)
                                }
                                offset += tile.height
                            }
                        }
                        canvas.restoreToCount(saved)
                    }
                }
                is ReaderImage.Animation -> AndroidView(
                    factory = ::ReaderAnimationView,
                    modifier = Modifier.fillMaxSize().then(sharpened).then(if (scale <= 1.01f) Modifier else Modifier.graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = pan.x
                        translationY = pan.y
                    }),
                    onRelease = { it.bind(null, false) },
                    update = {
                        it.bind(drawable, playing)
                        it.colorFilter = contrast
                    }
                )
                is RegionImage -> key(picture, retry) {
                    RegionPicture(picture, original, scale, pan, decodeVisible, visibleY, data.regionTiles,
                        contrast, sharpened) { retry++ }
                }
                null -> if (error.isEmpty()) CircularProgressIndicator(Modifier.size(25.dp))
                    else ReaderError(error) { retry++ }
            }
        }
    }
}

private fun animationDrawable(image: ReaderImage.Animation): Drawable {
    if (Build.VERSION.SDK_INT >= 28) {
        val source = ImageDecoder.createSource(ByteBuffer.wrap(image.bytes))
        return ImageDecoder.decodeDrawable(source) { decoder, _, _ ->
            decoder.setTargetSampleSize(image.sample)
        }.also { drawable ->
            if (drawable is AnimatedImageDrawable) drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
        }
    }
    val movie = Movie.decodeByteArray(image.bytes, 0, image.bytes.size) ?: throw IOException("动图无法解码。")
    return LegacyGifDrawable(movie)
}

private class ReaderAnimationView(context: Context) : ImageView(context) {
    private var playing = false
    private var visibleToUser = false

    init {
        scaleType = ScaleType.FIT_CENTER
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun bind(value: Drawable?, shouldPlay: Boolean) {
        if (drawable !== value) {
            (drawable as? Animatable)?.stop()
            setLayerType(if (value is LegacyGifDrawable) LAYER_TYPE_SOFTWARE else LAYER_TYPE_NONE, null)
            setImageDrawable(value)
        }
        playing = shouldPlay
        updatePlayback()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visibleToUser = isVisible
        updatePlayback()
    }

    override fun onDetachedFromWindow() {
        visibleToUser = false
        updatePlayback()
        super.onDetachedFromWindow()
    }

    private fun updatePlayback() {
        val animation = drawable as? Animatable ?: return
        if (playing && visibleToUser) {
            if (!animation.isRunning) animation.start()
        } else animation.stop()
    }
}

private class LegacyGifDrawable(private val movie: Movie) : Drawable(), Animatable {
    private val refresh = Runnable { invalidateSelf() }
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var startedAt = 0L
    private var running = false

    override fun getIntrinsicWidth() = movie.width()
    override fun getIntrinsicHeight() = movie.height()
    override fun start() {
        if (running) return
        startedAt = SystemClock.uptimeMillis()
        running = true
        invalidateSelf()
    }

    override fun stop() {
        running = false
        unscheduleSelf(refresh)
    }

    override fun isRunning() = running
    override fun draw(canvas: android.graphics.Canvas) {
        val duration = movie.duration().coerceAtLeast(1)
        if (running) movie.setTime(((SystemClock.uptimeMillis() - startedAt) % duration).toInt())
        val saved = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width().toFloat() / movie.width(), bounds.height().toFloat() / movie.height())
        movie.draw(canvas, 0f, 0f, paint.takeIf { it.colorFilter != null })
        canvas.restoreToCount(saved)
        if (running) scheduleSelf(refresh, SystemClock.uptimeMillis() + 16)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }
    @Deprecated("兼容 Android 8 的 Drawable 接口")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
