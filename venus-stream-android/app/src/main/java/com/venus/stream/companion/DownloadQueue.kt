package com.venus.stream.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

internal enum class DownloadState(val label: String) {
    Waiting("等待下载"), Running("下载中"), Paused("已暂停"), Failed("下载失败"), Complete("已下载"), Canceled("已取消")
}

internal data class DownloadTask(
    val key: String, val mediaId: String, val fileName: String, val source: String, val folder: String,
    val state: DownloadState = DownloadState.Waiting, val document: String = "", val validator: String = "",
    val total: Long = 0, val written: Long = 0, val error: String = "", val bytesPerSecond: Long? = null
) {
    fun speedLabel(context: Context): String? = bytesPerSecond?.takeIf { state == DownloadState.Running }
        ?.let { Formatter.formatShortFileSize(context, it) + "/s" }

    fun json() = JSONObject().put("key", key).put("media", mediaId).put("name", fileName)
        .put("source", source).put("folder", folder).put("state", state.name).put("document", document)
        .put("validator", validator).put("total", total).put("written", written).put("error", error)

    companion object {
        fun read(row: JSONObject) = DownloadTask(row.getString("key"), row.getString("media"),
            row.getString("name"), row.getString("source"), row.getString("folder"),
            DownloadState.valueOf(row.getString("state")).let {
                if (it == DownloadState.Running || it == DownloadState.Waiting) DownloadState.Paused else it
            }, row.text("document"), row.text("validator"), row.optLong("total"), row.optLong("written"), row.text("error"))
    }
}

internal class DownloadQueue private constructor(private val app: Context) {
    private val prefs = app.getSharedPreferences("venus-downloads", Context.MODE_PRIVATE)
    private val data = MutableStateFlow(runCatching {
        JSONArray(prefs.getString("queue", "[]")).objects().map(DownloadTask::read)
    }.getOrDefault(emptyList()))
    val tasks = data.asStateFlow()
    val transferLock = Mutex()
    private var activeKey: String? = null
    private var activeCall: Call? = null
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun enqueue(entries: List<LibraryEntry>, folder: Uri, api: DeviceApi) {
        synchronized(this) {
            val source = downloadSource(api.binding)
            val existing = data.value
            val additions = entries.distinctBy(LibraryEntry::id).filter { entry ->
                existing.none { it.mediaId == entry.id && it.source == source &&
                    it.folder == folder.toString() && it.state != DownloadState.Canceled }
            }.map { entry ->
                val name = entry.title + entry.format.takeIf(String::isNotBlank)?.let { ".$it" }.orEmpty()
                DownloadTask(UUID.randomUUID().toString(), entry.id, name, source, folder.toString())
            }
            if (additions.isNotEmpty()) save(existing + additions)
        }
        start()
    }

    @Synchronized
    fun claim(): DownloadTask? {
        val task = data.value.firstOrNull { it.state == DownloadState.Waiting } ?: return null
        val running = task.copy(state = DownloadState.Running, error = "", bytesPerSecond = null)
        activeKey = task.key
        update(running)
        return running
    }

    @Synchronized
    fun connect(key: String, call: Call) {
        if (current(key)?.state != DownloadState.Running) throw CancellationException()
        activeCall = call
    }

    @Synchronized
    fun working(key: String) = current(key)?.state == DownloadState.Running

    @Synchronized
    fun changeRunning(key: String, persist: Boolean = true, change: (DownloadTask) -> DownloadTask): Boolean {
        val task = current(key)?.takeIf { it.state == DownloadState.Running } ?: return false
        update(change(task), persist)
        return true
    }

    @Synchronized
    fun finish(key: String) {
        activeKey = null
        activeCall = null
        val task = current(key) ?: return
        if (task.state == DownloadState.Canceled) {
            removePartial(task)
        } else if (task.state == DownloadState.Running) {
            update(task.copy(state = DownloadState.Paused))
        }
    }

    @Synchronized
    fun pause(key: String) {
        val task = current(key)?.takeIf { it.state in setOf(DownloadState.Running, DownloadState.Waiting) } ?: return
        update(task.copy(state = DownloadState.Paused))
        if (activeKey == key) activeCall?.cancel()
    }

    @Synchronized
    fun pauseAll(source: String? = null) {
        val waiting = data.value.filter {
            (source == null || it.source == source) && it.state in setOf(DownloadState.Running, DownloadState.Waiting)
        }.mapTo(HashSet(), DownloadTask::key)
        if (waiting.isEmpty()) return
        save(data.value.map { if (it.key in waiting) it.copy(state = DownloadState.Paused) else it })
        if (activeKey in waiting) activeCall?.cancel()
    }

    fun retry(key: String) {
        synchronized(this) {
            val task = current(key)?.takeIf { it.state in setOf(DownloadState.Paused, DownloadState.Failed) } ?: return
            update(task.copy(state = DownloadState.Waiting, error = ""))
        }
        start()
    }

    fun resumeAll() {
        val source = BindingStore.read(app)?.fingerprint ?: return
        synchronized(this) {
            save(data.value.map {
                if (it.source == source && it.state in setOf(DownloadState.Paused, DownloadState.Failed))
                    it.copy(state = DownloadState.Waiting, error = "")
                else it
            })
        }
        start()
    }

    @Synchronized
    fun cancel(key: String) {
        val task = current(key)?.takeUnless { it.state in setOf(DownloadState.Complete, DownloadState.Canceled) } ?: return
        update(task.copy(state = DownloadState.Canceled))
        if (activeKey == key) activeCall?.cancel() else removePartial(task)
    }

    @Synchronized
    fun dismiss(key: String) {
        if (current(key)?.state in setOf(DownloadState.Complete, DownloadState.Canceled)) {
            save(data.value.filterNot { it.key == key })
        }
    }

    @Synchronized
    private fun removePartial(task: DownloadTask) {
        if (task.document.isNotBlank()) cleanup.launch {
            runCatching { DocumentsContract.deleteDocument(app.contentResolver, Uri.parse(task.document)) }
        }
    }

    private fun start() {
        if (data.value.none { it.state == DownloadState.Waiting }) return
        try {
            ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java))
        } catch (_: IllegalStateException) {
            deferWaiting()
        } catch (_: SecurityException) {
            deferWaiting()
        }
    }

    @Synchronized
    private fun deferWaiting() {
        save(data.value.map {
            if (it.state == DownloadState.Waiting) it.copy(state = DownloadState.Paused) else it
        })
    }

    private fun current(key: String) = data.value.firstOrNull { it.key == key }

    private fun update(task: DownloadTask, persist: Boolean = true) {
        save(data.value.map { if (it.key == task.key) task else it }, persist)
    }

    private fun save(tasks: List<DownloadTask>, persist: Boolean = true) {
        data.value = tasks
        if (persist) prefs.edit().putString("queue", JSONArray(tasks.map(DownloadTask::json)).toString()).apply()
    }

    companion object {
        @Volatile private var instance: DownloadQueue? = null
        fun get(context: Context): DownloadQueue = instance ?: synchronized(this) {
            instance ?: DownloadQueue(context.applicationContext).also { instance = it }
        }
    }
}

private fun downloadSource(binding: DeviceBinding) = binding.fingerprint

class DownloadService : Service() {
    private val queue by lazy { DownloadQueue.get(this) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var worker: Job? = null
    private var active: String? = null
    private val notifications get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel("venus-downloads", "文件下载", NotificationManager.IMPORTANCE_LOW))
        scope.launch {
            queue.tasks.collect { tasks ->
                tasks.firstOrNull { it.state == DownloadState.Running }?.let {
                    notifications.notify(NOTIFICATION, notification(it))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION, notification(null))
        if (worker?.isActive != true) worker = scope.launch {
            queue.transferLock.withLock {
                while (true) {
                    val task = queue.claim() ?: break
                    active = task.key
                    try {
                        withContext(Dispatchers.IO) { transfer(task) }
                    } catch (problem: CancellationException) {
                        ensureActive()
                    } catch (problem: Exception) {
                        queue.changeRunning(task.key) {
                            it.copy(state = DownloadState.Failed,
                                error = (problem as? DownloadFailure)?.message ?: "连接或写入中断，请重试。")
                        }
                    } finally {
                        queue.finish(task.key)
                        active = null
                    }
                }
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        queue.pauseAll()
        scope.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        active?.let(queue::pause)
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(task: DownloadTask?): Notification {
        val open = PendingIntent.getActivity(this, 4, Intent(this, NativeActivity::class.java)
            .setAction("com.venus.stream.DOWNLOADS"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "venus-downloads").setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("VenusStream · 下载").setContentText(task?.fileName ?: "正在准备")
            .setSubText(task?.speedLabel(this))
            .setOnlyAlertOnce(true).setOngoing(true).setContentIntent(open)
            .setProgress(100, task?.let { downloadPercent(it.written, it.total) } ?: 0, task == null).build()
    }

    private suspend fun transfer(task: DownloadTask): Unit = coroutineScope {
        val binding = BindingStore.read(this@DownloadService)?.takeIf { downloadSource(it) == task.source }
            ?: throw DownloadFailure("请先连接下载来源的电脑。")
        val api = DeviceApi(binding)
        val request = Request.Builder().url(api.url("/api/media/${task.mediaId}/download"))
        val probe = api.client.newCall(request.head().build())
        queue.connect(task.key, probe)
        val source = probe.execute().use { response ->
            if (!response.isSuccessful) throw responseFailure(response.code)
            val total = response.header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0 }
                ?: throw DownloadFailure("服务器没有返回原文件大小。")
            val tag = response.header("ETag")
                ?: throw DownloadFailure("请更新电脑端服务以使用断点续传。")
            val name = sourceFileName(response.header("Content-Disposition"), task.fileName)
            SourceFile(name, total, tag)
        }
        val parent = Uri.parse(task.folder)
        val parentDocument = DocumentsContract.buildDocumentUriUsingTree(parent, DocumentsContract.getTreeDocumentId(parent))
        val resolver = contentResolver
        val savedDocument = task.document.takeIf(String::isNotBlank)?.let(Uri::parse)
        val document = savedDocument ?: DocumentsContract.createDocument(resolver, parentDocument,
            "application/octet-stream", "VenusStream-${task.key}.part")
            ?: throw DownloadFailure("无法在所选文件夹创建文件。")
        if (!queue.changeRunning(task.key) {
                it.copy(document = document.toString(), fileName = source.name, total = source.length)
            }) {
            if (savedDocument == null) DocumentsContract.deleteDocument(resolver, document)
            return@coroutineScope
        }
        val descriptor = resolver.openFileDescriptor(document, "rw")
            ?: throw DownloadFailure("无法打开下载文件。")
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
            val file = output.channel
            val size = file.size()
            val offset = if (task.validator == source.tag && size <= source.length) size else 0
            if (offset == 0L) file.truncate(0)
            file.position(offset)
            if (!queue.changeRunning(task.key) { it.copy(validator = source.tag, written = offset) }) return@coroutineScope
            if (offset < source.length) {
                val get = request.get()
                if (offset > 0) get.header("Range", "bytes=$offset-")
                val call = api.client.newCall(get.build())
                queue.connect(task.key, call)
                call.execute().use { response ->
                    if (!response.isSuccessful) throw responseFailure(response.code)
                    val expectedRange = "bytes $offset-${source.length - 1}/${source.length}"
                    if (response.header("ETag") != source.tag || (offset > 0 &&
                            (response.code != 206 || response.header("Content-Range") != expectedRange))) {
                        throw DownloadFailure("源文件已变化或服务器未正确续传，请重试。")
                    }
                    val input = response.body?.byteStream() ?: throw DownloadFailure("服务器没有返回文件内容。")
                    val bytes = ByteArray(128 * 1024)
                    val progress = AtomicLong(offset)
                    val startedAt = SystemClock.elapsedRealtime()
                    val meter = launch {
                        var lastPosition = offset
                        var lastTime = startedAt
                        while (true) {
                            delay(1_000)
                            val now = SystemClock.elapsedRealtime()
                            val position = progress.get()
                            val rate = (position - lastPosition) * 1_000 / (now - lastTime).coerceAtLeast(1L)
                            if (!queue.changeRunning(task.key, persist = false) {
                                    it.copy(written = position, bytesPerSecond = rate)
                                }) break
                            lastPosition = position
                            lastTime = now
                        }
                    }
                    var written = offset
                    try {
                        while (queue.working(task.key)) {
                            val count = input.read(bytes)
                            if (count < 0) break
                            if (written + count > source.length) throw DownloadFailure("源文件长度在传输中发生了变化。")
                            output.write(bytes, 0, count)
                            written += count
                            progress.set(written)
                        }
                    } finally {
                        meter.cancel()
                    }
                    if (!queue.working(task.key)) return@coroutineScope
                    if (written != source.length) throw DownloadFailure("文件尚未下载完整，请重试。")
                }
            }
            file.force(false)
        }
        synchronized(queue) {
            if (!queue.working(task.key)) return@coroutineScope
            val complete = DocumentsContract.renameDocument(resolver, document, source.name)
                ?: throw DownloadFailure("无法给下载文件恢复原名，请检查目标文件夹权限。")
            queue.changeRunning(task.key) {
                it.copy(state = DownloadState.Complete, document = complete.toString(), written = source.length,
                    bytesPerSecond = null)
            }
        }
    }

    private data class SourceFile(val name: String, val length: Long, val tag: String)
    private class DownloadFailure(message: String) : IOException(message)

    private fun responseFailure(code: Int) = DownloadFailure(when (code) {
        401 -> "设备绑定已失效，请重新配对。"
        403 -> "电脑端未开放下载，请更新服务端。"
        404 -> "电脑上的文件已移除或不可用。"
        else -> "服务器返回错误（$code）。"
    })

    companion object {
        private const val NOTIFICATION = 602
    }
}

internal fun downloadPercent(written: Long, total: Long) =
    if (total > 0) (written.toDouble() / total * 100).toInt().coerceIn(0, 100) else 0

private fun sourceFileName(disposition: String?, fallback: String): String {
    val encoded = disposition?.substringAfter("filename*=UTF-8''", "")?.substringBefore(';')
    val decoded = encoded?.takeIf(String::isNotBlank)?.let {
        runCatching { URLDecoder.decode(it.replace("+", "%2B"), StandardCharsets.UTF_8.name()) }.getOrNull()
    }
    return (decoded ?: fallback).replace(Regex("[/\\\\\\p{Cntrl}]"), "_").trim().trim('.').ifBlank { "原文件" }
}
