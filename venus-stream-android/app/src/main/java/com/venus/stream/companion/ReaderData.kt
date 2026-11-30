package com.venus.stream.companion

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer

internal data class ReadEntry(val id: String, val path: String, val name: String, val kind: String, val size: Long,
                              val favorite: Boolean = false)
internal data class ReadManifest(val id: String, val title: String, val format: String, val mode: String,
                                val revision: String, val entries: List<ReadEntry>)
internal data class ReadPosition(val revision: String, val pageId: String? = null, val offset: Int? = null,
                                 val encoding: String? = null) {
    fun json(): JSONObject = JSONObject().put("revision", revision).put("pageId", pageId ?: JSONObject.NULL)
        .put("offset", offset ?: JSONObject.NULL).put("encoding", encoding ?: JSONObject.NULL)
}
internal data class ReadText(val text: String, val total: Int, val encoding: String, val matchOffset: Int?)

internal class ReaderData(private val api: DeviceApi) {
    private val pictures = object : LruCache<String, ReaderImage>(56 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ReaderImage) = value.byteCount
    }
    private val proportions = LruCache<String, Float>(128)
    private val imageLocks = List(4) { Mutex() }
    private val imageSlots = Semaphore(2)
    val regionTiles = RegionTileCache()

    suspend fun manifest(id: String): ReadManifest = withContext(Dispatchers.IO) {
        val result = api.json("/api/reader/$id")
        ReadManifest(id, result.text("title"), result.text("format"), result.getString("mode"),
            result.getString("revision"), result.optJSONArray("entries").objects().map {
                ReadEntry(it.getString("id"), it.getString("path"), it.getString("name"), it.getString("kind"),
                    it.optLong("sizeBytes"))
            })
    }

    suspend fun progress(id: String): ReadPosition = withContext(Dispatchers.IO) {
        val result = api.json("/api/me/reading/$id")
        ReadPosition(result.getString("revision"), result.text("pageId").ifEmpty { null },
            result.nullableLong("offset")?.toInt(), result.text("encoding").ifEmpty { null })
    }

    suspend fun gallery(id: String, sort: BrowseSort): List<ReadEntry> = withContext(Dispatchers.IO) {
        val url = api.url("/api/reader/$id/gallery").newBuilder()
            .addQueryParameter("sort", sort.field).addQueryParameter("order", sort.order).build()
        JSONArray(api.request(url.toString())).objects().map {
            val imageId = it.getString("id")
            val name = it.getString("title") + "." + it.getString("format")
            ReadEntry(imageId, imageId, name, "image", it.optLong("sizeBytes"), it.optBoolean("favorite"))
        }
    }

    suspend fun text(book: ReadManifest, offset: Int = 0, encoding: String = "", query: String = "",
                     limit: Int = 2048): ReadText = withContext(Dispatchers.IO) {
        val url = api.url("/api/reader/${book.id}/text").newBuilder().addQueryParameter("offset", offset.toString())
            .addQueryParameter("limit", limit.toString()).addQueryParameter("encoding", encoding)
            .addQueryParameter("revision", book.revision).addQueryParameter("query", query).build()
        val data = api.json(url.toString())
        ReadText(data.text("text"), data.getInt("total"), data.getString("encoding"),
            data.nullableLong("matchOffset")?.toInt())
    }

    fun proportion(entry: ReadEntry): Float = proportions.get(entry.id) ?: .68f

    suspend fun picture(book: ReadManifest, entry: ReadEntry, original: Boolean): ReaderImage {
        val key = "${book.revision}:${entry.id}:$original"
        pictures.get(key)?.let { return it }
        return imageLocks[(key.hashCode() and Int.MAX_VALUE) % imageLocks.size].withLock {
            pictures.get(key)?.let { return@withLock it }
            imageSlots.withPermit {
                val path = if (book.mode == "image") "/api/reader/${entry.id}/image"
                    else api.url("/api/reader/${book.id}/pages/${entry.id}").newBuilder()
                        .addQueryParameter("revision", book.revision).build().toString()
                val bytes = requestImageBytes(api, path)
                withContext(Dispatchers.IO) { decodeReaderImage(bytes, original) }.also { value ->
                    proportions.put(entry.id, value.ratio)
                    pictures.put(key, value)
                }
            }
        }
    }

    suspend fun download(id: String, resolver: ContentResolver, destination: Uri,
                         progress: (Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(api.url("/api/reader/$id/download")).build()
        api.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("原文件下载失败（${response.code}）。")
            val body = response.body ?: throw IOException("原文件没有返回内容。")
            val total = body.contentLength()
            val buffer = ByteArray(64 * 1024)
            val output = resolver.openOutputStream(destination) ?: throw IOException("无法写入所选位置。")
            output.use {
                body.byteStream().use { input ->
                    var written = 0L
                    var reported = 0L
                    while (true) {
                        ensureActive()
                        val count = input.read(buffer)
                        if (count == -1) break
                        it.write(buffer, 0, count)
                        written += count
                        if (written - reported >= 1024 * 1024) {
                            progress(written, total)
                            reported = written
                        }
                    }
                    if (total >= 0 && written != total) throw IOException("下载未完成，连接已中断。")
                }
            }
        }
    }
}

internal fun readerBitmap(api: DeviceApi, path: String, maxPixels: Int): Bitmap =
    decodeReaderBitmap(api.client.newCall(imageRequest(api, path)).execute().use(::readImageBytes), maxPixels)

private fun imageRequest(api: DeviceApi, path: String): Request = Request.Builder().url(api.url(path)).build()

private suspend fun requestImageBytes(api: DeviceApi, path: String): ByteArray = suspendCancellableCoroutine { result ->
    val call = api.client.newCall(imageRequest(api, path))
    result.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { result.resumeWith(Result.failure(e)) }
        override fun onResponse(call: Call, response: Response) {
            result.resumeWith(runCatching { response.use(::readImageBytes) })
        }
    })
}

private fun readImageBytes(response: Response): ByteArray {
    val body = response.body
    if (!response.isSuccessful || body == null) {
        val detail = runCatching { JSONObject(response.peekBody(4096).string()).text("detail") }.getOrNull()
        throw ApiFailure(response.code, detail.orEmpty().ifBlank { "无法载入图片。" })
    }
    val input = body.source()
    if (!response.header("Content-Type").orEmpty().startsWith("image/") ||
        input.request(32L * 1024 * 1024 + 1)) throw IOException("图片格式不受支持或文件过大。")
    return input.readByteArray()
}

internal fun decodeReaderBitmap(bytes: ByteArray, maxPixels: Int): Bitmap {
    if (Build.VERSION.SDK_INT >= 28) {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            val size = info.size
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize(imageSample(size.width, size.height, maxPixels))
        }
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val options = BitmapFactory.Options().apply { inSampleSize = imageSample(bounds.outWidth, bounds.outHeight, maxPixels) }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: throw IOException("图片无法解码。")
}

internal fun imageSample(width: Int, height: Int, maxPixels: Int): Int {
    if (width <= 0 || height <= 0 || width.toLong() * height > 64_000_000) throw IOException("图片分辨率超出阅读限制。")
    var sample = 1
    while ((width / sample).toLong() * (height / sample) > maxPixels || width / sample > 4096) sample *= 2
    return sample
}
