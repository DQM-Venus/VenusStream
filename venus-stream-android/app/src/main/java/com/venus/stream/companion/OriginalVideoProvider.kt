package com.venus.stream.companion

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import android.webkit.MimeTypeMap
import okhttp3.Request
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class OriginalVideoProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? = find(uri)?.mime

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val file = find(uri) ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> file.name
                    OpenableColumns.SIZE -> file.size
                    else -> null
                }
            })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = find(uri) ?: throw FileNotFoundException("原片访问已失效，请从 VenusStream 重新打开。")
        if (mode != "r") throw FileNotFoundException("原片只能读取。")
        return openReader(context, RangeReader(file.api, file.path, file.size) { file.revoked })
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private class RangeReader(
        private val api: DeviceApi,
        private val path: String,
        private val length: Long,
        private val revoked: () -> Boolean
    ) : ProxyFileDescriptorCallback() {
        private var start = -1L
        private var buffer = ByteArray(0)

        override fun onGetSize(): Long = length

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
            if (revoked()) throw ErrnoException("read", OsConstants.EACCES)
            if (offset < 0 || size < 0 || size > data.size) throw ErrnoException("read", OsConstants.EINVAL)
            if (offset >= length || size == 0) return 0
            val count = minOf(size.toLong(), length - offset, BLOCK_BYTES.toLong()).toInt()
            if (start < 0 || offset < start || offset + count > start + buffer.size) {
                try {
                    val end = offset + minOf(BLOCK_BYTES.toLong(), length - offset) - 1
                    val query = Request.Builder().url(api.url(path))
                        .header("Range", "bytes=$offset-$end").header("Accept-Encoding", "identity").build()
                    val bytes = api.client.newCall(query).execute().use { response ->
                        val expected = "bytes $offset-$end/$length"
                        if (response.code != 206 || response.header("Content-Range") != expected)
                            throw IOException("服务器没有返回匹配的原片字节区间。")
                        response.body?.source()?.readByteArray(end - offset + 1)
                            ?: throw IOException("服务器返回了空媒体流。")
                    }
                    buffer = bytes
                    start = offset
                } catch (exception: IOException) {
                    throw ErrnoException("read", OsConstants.EIO)
                }
            }
            if (revoked()) throw ErrnoException("read", OsConstants.EACCES)
            val from = (offset - start).toInt()
            buffer.copyInto(data, endIndex = from + count, startIndex = from)
            return count
        }

        override fun onRelease() {
            buffer = ByteArray(0)
            openReaders.decrementAndGet()
        }
    }

    private data class Share(
        val api: DeviceApi,
        val path: String,
        val name: String,
        val mime: String,
        val size: Long,
        val uri: Uri,
        val expires: Long
    ) {
        @Volatile var revoked = false
    }

    companion object {
        private const val BLOCK_BYTES = 2 * 1024 * 1024
        private const val MAX_READERS = 8
        private const val MAX_SHARES = 8
        private const val OPEN_WINDOW_MS = 4 * 60 * 60 * 1000L
        private val openReaders = AtomicInteger()
        private val shares = LinkedHashMap<String, Share>()
        private val fileThread by lazy {
            val thread = HandlerThread("VenusStream-原片读取").apply { start() }
            Handler(thread.looper)
        }

        private fun find(uri: Uri): Share? = synchronized(shares) {
            shares[uri.pathSegments.firstOrNull()]?.takeIf {
                !it.revoked && it.expires > SystemClock.elapsedRealtime() && it.uri == uri
            }
        }

        internal fun openEmbedded(context: Context, api: DeviceApi, entry: LibraryEntry, size: Long): ParcelFileDescriptor {
            require(entry.kind == "video" && size > 0)
            return openReader(context, RangeReader(api, "/api/media/${entry.id}/stream", size) { false })
        }

        private fun openReader(context: Context?, reader: RangeReader): ParcelFileDescriptor {
            val storage = context?.getSystemService(StorageManager::class.java)
                ?: throw FileNotFoundException("设备无法打开原片。")
            if (openReaders.incrementAndGet() > MAX_READERS) {
                openReaders.decrementAndGet()
                throw FileNotFoundException("同时打开的原片过多。")
            }
            return try {
                storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, reader, fileThread)
            } catch (exception: Exception) {
                openReaders.decrementAndGet()
                throw FileNotFoundException("无法建立原片读取通道。").apply { initCause(exception) }
            }
        }

        internal fun openIntent(context: Context, api: DeviceApi, entry: LibraryEntry, size: Long): Intent {
            require(entry.kind == "video" && size > 0)
            val extension = entry.format.lowercase().takeIf { it.matches(Regex("[a-z0-9]{1,10}")) }
            val base = entry.title.replace(Regex("[/\\\\\\p{Cntrl}]"), "_").take(128).ifBlank { "原片" }
            val name = if (extension != null && !base.endsWith(".$extension", ignoreCase = true)) "$base.$extension" else base
            val mime = extension?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
                ?.takeIf { it.startsWith("video/") } ?: "video/*"
            val id = UUID.randomUUID().toString()
            val uri = Uri.Builder().scheme("content").authority(context.packageName + ".original")
                .appendPath(id).appendPath(name).build()
            val now = SystemClock.elapsedRealtime()
            synchronized(shares) {
                shares.values.removeAll {
                    (it.expires <= now).also { expired -> if (expired) it.revoked = true }
                }
                if (shares.size >= MAX_SHARES) shares.remove(shares.keys.first())?.revoked = true
                shares[id] = Share(api, "/api/media/${entry.id}/stream", name, mime, size, uri, now + OPEN_WINDOW_MS)
            }
            return Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).apply {
                clipData = ClipData.newRawUri(name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        internal fun revokeShares(context: Context) {
            val revoked = synchronized(shares) {
                shares.values.toList().also { removed ->
                    removed.forEach { it.revoked = true }
                    shares.clear()
                }
            }
            revoked.forEach { context.revokeUriPermission(it.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }
}
