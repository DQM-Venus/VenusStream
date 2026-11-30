@file:Suppress("DEPRECATION")

package com.venus.stream.companion

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.ExifInterface
import android.os.Build
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

private const val TILE_EDGE = 512
private const val TILE_CACHE_BYTES = 24 * 1024 * 1024

internal class RegionImage(
    private val bytes: ByteArray,
    val sourceWidth: Int,
    val sourceHeight: Int,
    mimeType: String?
) : ReaderImage {
    val tileCacheKey = Any()
    private val orientation = if (mimeType == "image/jpeg" || mimeType == "image/webp" || mimeType == "image/png") {
        try {
            ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: IOException) {
            ExifInterface.ORIENTATION_NORMAL
        }
    } else ExifInterface.ORIENTATION_NORMAL
    private val swapsAxes = orientation in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270
    override val width = if (swapsAxes) sourceHeight else sourceWidth
    override val height = if (swapsAxes) sourceWidth else sourceHeight

    val bounds = RectF(0f, 0f, sourceWidth.toFloat(), sourceHeight.toFloat())
    val displayMatrix = Matrix().apply {
        val w = sourceWidth.toFloat()
        val h = sourceHeight.toFloat()
        val values = when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> floatArrayOf(-1f, 0f, w, 0f, 1f, 0f)
            ExifInterface.ORIENTATION_ROTATE_180 -> floatArrayOf(-1f, 0f, w, 0f, -1f, h)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> floatArrayOf(1f, 0f, 0f, 0f, -1f, h)
            ExifInterface.ORIENTATION_TRANSPOSE -> floatArrayOf(0f, 1f, 0f, 1f, 0f, 0f)
            ExifInterface.ORIENTATION_ROTATE_90 -> floatArrayOf(0f, -1f, h, 1f, 0f, 0f)
            ExifInterface.ORIENTATION_TRANSVERSE -> floatArrayOf(0f, -1f, h, -1f, 0f, w)
            ExifInterface.ORIENTATION_ROTATE_270 -> floatArrayOf(0f, 1f, 0f, -1f, 0f, w)
            else -> floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)
        }
        setValues(values + floatArrayOf(0f, 0f, 1f))
    }
    val sourceMatrix = Matrix().also { displayMatrix.invert(it) }

    // 缩小后的整图只用于快速铺底，放大和滚动时由可见区域的分块替换。
    val overview: Bitmap? = run {
        var sample = 1
        while (maxOf(sourceWidth, sourceHeight) / sample > 2048) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample
        })
    }
    override val byteCount = bytes.size + (overview?.allocationByteCount ?: 0)

    fun openDecoder(): BitmapRegionDecoder {
        val decoder = if (Build.VERSION.SDK_INT >= 31) BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
        else BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
        return decoder ?: throw IOException("这张图片无法分块解码。")
    }
}

internal data class RegionTile(val column: Int, val row: Int, val sample: Int) {
    fun bounds(image: RegionImage): Rect {
        val edge = sample * TILE_EDGE
        return Rect(column * edge, row * edge, minOf((column + 1) * edge, image.sourceWidth),
            minOf((row + 1) * edge, image.sourceHeight))
    }
}

internal class RegionTileCache {
    private val images = object : LruCache<Pair<Any, RegionTile>, Bitmap>(TILE_CACHE_BYTES) {
        override fun sizeOf(key: Pair<Any, RegionTile>, value: Bitmap) = value.allocationByteCount
    }
    private val visibleLoads = MutableStateFlow(0)

    operator fun get(image: RegionImage, tile: RegionTile): Bitmap? = images.get(image.tileCacheKey to tile)

    fun decode(image: RegionImage, tile: RegionTile, decoder: BitmapRegionDecoder): Bitmap? {
        val key = image.tileCacheKey to tile
        return images.get(key) ?: decoder.decodeRegion(tile.bounds(image), BitmapFactory.Options().apply {
            inSampleSize = tile.sample
        })?.also { images.put(key, it) }
    }

    suspend fun <T> visible(block: suspend () -> T): T {
        visibleLoads.update { it + 1 }
        try {
            return block()
        } finally {
            visibleLoads.update { it - 1 }
        }
    }

    suspend fun awaitIdle() {
        visibleLoads.first { it == 0 }
    }

    suspend fun preload(image: RegionImage, viewport: IntSize, visibleY: IntRange, limit: Int) {
        val needed = image.visibleTiles(viewport, visibleY, 1f, Offset.Zero, original = true)
            .take(limit)
        withContext(Dispatchers.IO) {
            var decoder: BitmapRegionDecoder? = null
            try {
                for (tile in needed) {
                    // 预解码逐块让出执行机会，当前页开始加载后只等手头的分块结束。
                    awaitIdle()
                    ensureActive()
                    if (this@RegionTileCache[image, tile] == null) {
                        val source = decoder ?: image.openDecoder().also { decoder = it }
                        decode(image, tile, source)
                    }
                }
            } finally {
                decoder?.recycle()
            }
        }
    }
}

private data class RegionTransform(val factor: Float, val left: Float, val top: Float)

private fun RegionImage.transform(viewport: IntSize, zoom: Float, pan: Offset): RegionTransform {
    val factor = minOf(viewport.width.toFloat() / width, viewport.height.toFloat() / height) * zoom
    return RegionTransform(factor, (viewport.width - width * factor) / 2 + pan.x,
        (viewport.height - height * factor) / 2 + pan.y)
}

private fun RegionImage.visibleTiles(
    viewport: IntSize,
    visibleY: IntRange,
    zoom: Float,
    pan: Offset,
    original: Boolean
): List<RegionTile> {
    if (viewport.width <= 0 || viewport.height <= 0 || visibleY.isEmpty()) return emptyList()
    val (factor, left, top) = transform(viewport, zoom, pan)
    val visible = RectF(-left / factor, (visibleY.first - top) / factor,
        (viewport.width - left) / factor, (visibleY.last + 1 - top) / factor)
    sourceMatrix.mapRect(visible)
    if (!visible.intersect(bounds)) return emptyList()

    var sample = 1
    val threshold = if (original) 1f else 2f
    while (sample < 4096 && sample * 2 * factor <= threshold) sample *= 2
    val edge = sample * TILE_EDGE
    val firstColumn = floor(visible.left / edge).toInt()
    val lastColumn = ceil(visible.right / edge).toInt() - 1
    val firstRow = floor(visible.top / edge).toInt()
    val lastRow = ceil(visible.bottom / edge).toInt() - 1
    val centerColumn = (firstColumn + lastColumn) / 2f
    val centerRow = (firstRow + lastRow) / 2f
    return buildList {
        for (row in firstRow..lastRow) {
            for (column in firstColumn..lastColumn) add(RegionTile(column, row, sample))
        }
    }.sortedBy { tile ->
        abs(tile.column - centerColumn) + abs(tile.row - centerRow)
    }
}

@Composable
internal fun RegionPicture(image: RegionImage, original: Boolean, zoom: Float, pan: Offset,
                           active: Boolean, visibleY: (() -> IntRange?)?, cache: RegionTileCache,
                           contrast: ColorFilter?, sharpened: Modifier, onRetry: () -> Unit) {
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var tiles by remember(image) { mutableStateOf<Map<RegionTile, Bitmap>>(emptyMap()) }
    var failed by remember(image) { mutableStateOf(false) }
    val visible by rememberUpdatedState(visibleY)
    val activeNow by rememberUpdatedState(active)
    val zoomNow by rememberUpdatedState(zoom)
    val panNow by rememberUpdatedState(pan)
    val originals by rememberUpdatedState(original)
    LaunchedEffect(image, cache) {
        var decoder: BitmapRegionDecoder? = null
        try {
            snapshotFlow {
                val range = visible?.invoke() ?: if (visible == null) 0 until viewport.height else IntRange.EMPTY
                if (activeNow) image.visibleTiles(viewport, range, zoomNow, panNow, originals) else emptyList()
            }.collectLatest { needed ->
                if (needed.isEmpty()) return@collectLatest
                val decoded = needed.mapNotNull { tile -> (tiles[tile] ?: cache[image, tile])?.let { tile to it } }
                    .toMap(mutableMapOf())
                if (decoded.isNotEmpty()) tiles = decoded.toMap()
                val missing = needed.filterNot(decoded::containsKey)
                if (missing.isNotEmpty()) cache.visible {
                    for (batch in missing.chunked(2)) {
                        val ready = withContext(Dispatchers.IO) {
                            batch.mapNotNull { tile ->
                                ensureActive()
                                val bitmap = cache[image, tile] ?: run {
                                    val source = decoder ?: image.openDecoder().also { decoder = it }
                                    cache.decode(image, tile, source)
                                }
                                bitmap?.let { tile to it }
                            }
                        }
                        if (ready.isNotEmpty()) {
                            decoded.putAll(ready)
                            tiles = decoded.toMap()
                        }
                    }
                }
                failed = decoded.isEmpty()
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            failed = true
        } finally {
            decoder?.recycle()
        }
    }

    val paint = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
    val destination = remember { RectF() }
    Box(Modifier.fillMaxSize().onSizeChanged { viewport = it }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().then(sharpened)) {
            paint.colorFilter = contrast
            val (factor, left, top) = image.transform(viewport, zoom, pan)
            if (factor <= 0f) return@Canvas
            val canvas = drawContext.canvas.nativeCanvas
            val saved = canvas.save()
            canvas.clipRect(0f, 0f, size.width, size.height)
            canvas.translate(left, top)
            canvas.scale(factor, factor)
            canvas.concat(image.displayMatrix)
            image.overview?.let { preview ->
                val fallback = canvas.save()
                // 保留透明区域的原始透明度，避免预览图与同一区域的分块重复叠加。
                for (tile in tiles.keys) canvas.clipOutRect(tile.bounds(image))
                canvas.drawBitmap(preview, null, image.bounds, paint)
                canvas.restoreToCount(fallback)
            }
            for ((tile, bitmap) in tiles) {
                destination.set(tile.bounds(image))
                canvas.drawBitmap(bitmap, null, destination, paint)
            }
            canvas.restoreToCount(saved)
        }
        if (failed && image.overview == null) ReaderError("这张图片无法分块解码。", onRetry)
    }
}
