package com.venus.stream.companion

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import org.json.JSONObject
import javax.net.ssl.SSLException

internal data class LibraryEntry(
    val id: String, val title: String, val kind: String, val format: String, val favorite: Boolean,
    val position: Long, val duration: Long, val available: Boolean, val favoriteCategory: String = ""
) {
    val readable get() = kind in setOf("image", "archive", "text")
    companion object {
        fun read(row: JSONObject): LibraryEntry {
            val position = row.optLong("positionMs")
            val seconds = row.optDouble("durationSeconds", 0.0)
            return LibraryEntry(row.text("mediaId").ifBlank { row.getString("id") },
                row.text("title"), row.text("kind").ifBlank { "video" }, row.text("format"),
                row.optBoolean("favorite"), if (row.optBoolean("watched")) 0L else position,
                row.optLong("durationMs").takeIf { it > 0 } ?: (seconds * 1000).toLong(),
                row.optBoolean("available", true), row.text("favoriteCategory"))
        }
    }
}

internal enum class Section(val label: String) { Home("首页"), Folders("文件夹"), Favorites("收藏"), Settings("设置"), History("历史") }
internal enum class FavoriteCategory(val key: String, val label: String, val empty: String) {
    All("all", "全部", "还没有收藏"), Video("video", "影视", "还没有收藏影视"),
    Audio("audio", "音频", "还没有收藏音频"), Comic("comic", "漫画", "还没有收藏漫画"),
    Novel("novel", "小说", "还没有收藏小说")
}
internal data class Folder(val id: String, val name: String)
internal data class BrowseSort(val label: String, val field: String, val order: String)
internal val browseSorts = listOf(
    BrowseSort("名称升序", "name", "asc"), BrowseSort("名称降序", "name", "desc"),
    BrowseSort("最近修改", "modified", "desc"), BrowseSort("文件最大", "size", "desc"),
    BrowseSort("时长最长", "duration", "desc")
)

internal class LibraryModel(app: Application) : AndroidViewModel(app) {
    var api by mutableStateOf(BindingStore.read(app)?.let(::DeviceApi))
        private set
    var section by mutableStateOf(Section.Home)
        private set
    var favoriteCategory by mutableStateOf(FavoriteCategory.All)
        private set
    var classifyingFavorites by mutableStateOf(false)
        private set
    var changingFavorites by mutableStateOf(emptySet<String>())
        private set
    var entries by mutableStateOf<List<LibraryEntry>>(emptyList())
        private set
    var continuing by mutableStateOf<List<LibraryEntry>>(emptyList())
        private set
    var reading by mutableStateOf<List<LibraryEntry>>(emptyList())
        private set
    var reader by mutableStateOf<LibraryEntry?>(null)
        private set
    private val readingWrites = Mutex()
    var trail by mutableStateOf(listOf(Folder("root", "文件夹")))
        private set
    var folder by mutableStateOf(Folder("root", "文件夹"))
        private set
    var sort by mutableStateOf(browseSorts.first())
        private set
    var search by mutableStateOf("")
        private set
    var selected by mutableStateOf<LibraryEntry?>(null)
        private set
    var actionsFor by mutableStateOf<LibraryEntry?>(null)
    var selection by mutableStateOf<Map<String, LibraryEntry>>(emptyMap())
        private set
    var downloadsOpen by mutableStateOf(false)
    var downloadSelection = emptyList<LibraryEntry>()
    val downloads = DownloadQueue.get(app)
    private val downloadPreferences = app.getSharedPreferences("venus-downloads", Application.MODE_PRIVATE)
    var downloadLocation by mutableStateOf(downloadPreferences.getString("destination", null)?.let(Uri::parse))
        private set

    fun rememberDownloadLocation(folder: Uri) {
        downloadPreferences.edit { putString("destination", folder.toString()) }
        downloadLocation = folder
    }
    var player by mutableStateOf<NowPlaying?>(null)
        private set
    var showPlayer by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    var hasMore by mutableStateOf(false)
        private set
    var pairing by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
        private set
    var notice by mutableStateOf("")
        private set
    private var page = 0
    private var loadingJob: Job? = null
    private var selectionJob: Job? = null
    private val covers = object : LruCache<String, Bitmap>(20 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    init {
        api?.let {
            DeviceApi.setAudio(it)
            load()
        }
    }

    fun pair(link: String) {
        if (pairing) return
        pairing = true
        error = ""
        viewModelScope.launch {
            try {
                val paired = withContext(Dispatchers.IO) {
                    DeviceApi.pair(link, Build.MODEL).also { BindingStore.write(getApplication(), it) }
                }
                bind(DeviceApi(paired))
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                error = friendly(exception)
            } finally {
                pairing = false
            }
        }
    }

    fun updateAddress(newAddress: String) {
        val active = api ?: return
        pairing = true
        viewModelScope.launch {
            try {
                val moved = withContext(Dispatchers.IO) {
                    val updated = DeviceApi(active.binding.copy(server = address(newAddress)))
                    updated.request("/api/app/device")
                    BindingStore.write(getApplication(), updated.binding)
                    updated
                }
                bind(moved)
                notice = "服务器地址已更新。"
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                notice = friendly(exception)
            } finally {
                pairing = false
            }
        }
    }

    private fun bind(replacement: DeviceApi) {
        api?.binding?.fingerprint?.takeIf { it != replacement.binding.fingerprint }?.let(downloads::pauseAll)
        actionsFor = null
        downloadSelection = emptyList()
        loadingJob?.cancel()
        closePlayer(stopAudio = true)
        OriginalVideoProvider.revokeShares(getApplication())
        covers.evictAll()
        api = replacement
        DeviceApi.setAudio(replacement)
        navigate(Section.Home)
    }

    fun forget(message: String = "") {
        api?.binding?.fingerprint?.let(downloads::pauseAll)
        loadingJob?.cancel()
        selectionJob?.cancel()
        closePlayer(stopAudio = true)
        OriginalVideoProvider.revokeShares(getApplication())
        DeviceApi.setAudio(null)
        BindingStore.clear(getApplication())
        covers.evictAll()
        api = null
        error = message
        loading = false
        selected = null
        actionsFor = null
        selection = emptyMap()
        downloadSelection = emptyList()
        reader = null
        reading = emptyList()
    }

    fun navigate(target: Section) {
        if (target == Section.Favorites && section == Section.Favorites) return
        if (target == Section.Favorites) favoriteCategory = FavoriteCategory.All
        section = target
        if (target == Section.Home || target == Section.Folders) folder = Folder("root", "文件夹")
        selected = null
        selection = emptyMap()
        search = ""
        notice = ""
        load()
    }

    fun filterFavorites(category: FavoriteCategory) {
        if (section != Section.Favorites || category == favoriteCategory) return
        favoriteCategory = category
        selected = null
        selection = emptyMap()
        selectionJob?.cancel()
        load()
    }

    fun openFolder(target: Folder) {
        section = Section.Folders
        folder = target
        selected = null
        selection = emptyMap()
        search = ""
        load()
    }

    fun search(query: String) {
        section = Section.Folders
        search = query.trim()
        selected = null
        selection = emptyMap()
        load()
    }

    fun sortBy(value: BrowseSort) {
        sort = value
        load()
    }

    fun refresh() = load()

    fun nextPage() {
        if (!loading && hasMore) load(page + 1)
    }

    private fun load(wanted: Int = 0, keepFavoritesThrough: Int? = null) {
        val active = api ?: return
        loadingJob?.cancel()
        loading = section != Section.Settings
        classifyingFavorites = false
        error = ""
        if (wanted == 0 && keepFavoritesThrough == null) {
            page = 0
            entries = emptyList()
            hasMore = false
        }
        if (section == Section.Settings) return
        val mode = section
        val favoriteTab = favoriteCategory
        val query = search
        val path = when {
            mode == Section.Favorites -> "/api/me/favorites"
            mode == Section.History -> "/api/me/history"
            query.isNotEmpty() -> active.url("/api/catalog").newBuilder().addQueryParameter("q", query).build().toString()
            else -> "/api/folders/${folder.id}"
        }
        val parameters = active.url(path).newBuilder().addQueryParameter("size", "36")
        if (mode != Section.History) parameters.addQueryParameter("includeReadable", "true")
        if (mode == Section.Favorites) parameters.addQueryParameter("category", favoriteTab.key)
        if (mode in setOf(Section.Home, Section.Folders)) {
            parameters.addQueryParameter("sort", sort.field).addQueryParameter("order", sort.order)
        }
        val target = parameters.build()
        loadingJob = viewModelScope.launch {
            try {
                suspend fun fetch(number: Int) = withContext(Dispatchers.IO) {
                    active.json(target.newBuilder().addQueryParameter("page", number.toString()).build().toString())
                }
                if (mode == Section.Favorites) {
                    do {
                        val first = fetch(wanted)
                        if (!first.has("classificationPending") && favoriteTab != FavoriteCategory.All) {
                            error = "请先更新电脑端，再使用收藏专栏。"
                            return@launch
                        }
                        val rows = first.optJSONArray("items").objects().map { LibraryEntry.read(it).copy(favorite = true) }
                            .toMutableList()
                        var lastPage = wanted
                        val total = first.optInt("total")
                        val pending = first.optBoolean("classificationPending")
                        while (!pending && lastPage < (keepFavoritesThrough ?: wanted) && (lastPage + 1) * 36 < total) {
                            val more = fetch(++lastPage)
                            rows += more.optJSONArray("items").objects().map { LibraryEntry.read(it).copy(favorite = true) }
                        }
                        entries = (if (wanted == 0) rows else entries + rows).distinctBy { it.id }
                        page = lastPage
                        classifyingFavorites = pending && favoriteTab == FavoriteCategory.Comic
                        hasMore = !classifyingFavorites && (lastPage + 1) * 36 < total
                        loading = false
                        if (wanted != 0 || !pending) break
                        delay(750)
                    } while (true)
                    return@launch
                }
                val result = fetch(wanted)
                if (mode == Section.Home && wanted == 0) {
                    continuing = withContext(Dispatchers.IO) {
                        active.json("/api/me/continue?size=16").optJSONArray("items").objects().map(LibraryEntry::read)
                    }
                    refreshReading()
                }
                val rows = result.optJSONArray("items").objects().map(LibraryEntry::read)
                entries = if (wanted == 0) rows else entries + rows
                if (query.isEmpty() && mode in setOf(Section.Home, Section.Folders)) {
                    trail = result.optJSONArray("breadcrumbs").objects().map {
                        Folder(it.getString("id"), it.text("name").ifBlank { "文件夹" })
                    }.ifEmpty { listOf(Folder("root", "文件夹")) }
                }
                page = wanted
                hasMore = (wanted + 1) * 36 < result.optInt("total")
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                if (mode == Section.Favorites) classifyingFavorites = false
                handle(exception)
            } finally {
                if (kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.isActive == true) loading = false
            }
        }
    }

    fun open(entry: LibraryEntry, startPlayback: (LibraryEntry) -> Unit) {
        if (selection.isNotEmpty()) {
            toggleSelection(entry)
        } else if (entry.available && entry.kind in setOf("video", "audio")) {
            startPlayback(entry)
        } else {
            select(entry)
        }
    }

    fun toggleSelection(entry: LibraryEntry) {
        if (!entry.available || entry.kind == "folder") return
        selection = if (entry.id in selection) selection - entry.id else selection + (entry.id to entry)
    }

    fun hold(entry: LibraryEntry) {
        if (selection.isEmpty()) actionsFor = entry else toggleSelection(entry)
    }

    fun selectLoaded() {
        selection = selection + entries.filter { it.available && it.kind != "folder" }.associateBy { it.id }
    }

    fun clearSelection() {
        selection = emptyMap()
    }

    fun select(entry: LibraryEntry) {
        if (entry.kind == "folder") {
            openFolder(Folder(entry.id, entry.title))
            return
        }
        if (entry.readable) {
            if (entry.available) reader = entry
            return
        }
        details(entry)
    }

    fun details(entry: LibraryEntry) {
        selected = entry
        selectionJob?.cancel()
        val active = api ?: return
        selectionJob = viewModelScope.launch {
            try {
                val state = withContext(Dispatchers.IO) { active.json("/api/me/media/${entry.id}") }
                if (selected?.id == entry.id) {
                    selected = entry.copy(favorite = state.optBoolean("favorite"),
                        position = if (state.optBoolean("watched")) 0 else state.optLong("positionMs"),
                        duration = state.optLong("durationMs").takeIf { it > 0 } ?: entry.duration)
                }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                if (exception is ApiFailure && exception.status == 401) handle(exception)
            }
        }
    }

    fun favorite(entry: LibraryEntry, enabled: Boolean = !entry.favorite) {
        val active = api ?: return
        if (entry.id in changingFavorites) return
        changingFavorites += entry.id
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    active.request("/api/me/favorites/${entry.id}", if (enabled) "PUT" else "DELETE", null)
                }
                if (api !== active) return@launch
                val replacement = entry.copy(favorite = enabled)
                if (reader?.id == entry.id) reader = replacement
                selected = selected?.let { if (it.id == entry.id) replacement else it }
                entries = entries.map { if (it.id == entry.id) it.copy(favorite = replacement.favorite) else it }
                if (section == Section.Favorites && !replacement.favorite) {
                    entries = entries.filter { it.id != entry.id }
                    load(keepFavoritesThrough = page)
                }
                continuing = continuing.map { if (it.id == entry.id) it.copy(favorite = replacement.favorite) else it }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                handle(exception)
            } finally {
                changingFavorites -= entry.id
            }
        }
    }

    fun play(entry: LibraryEntry) {
        if (!entry.available) return
        val active = api ?: return
        if (player?.entry?.id != entry.id) {
            closePlayer(stopAudio = true)
            startPlayer(active, entry)
        }
        showPlayer = true
    }

    private fun startPlayer(active: DeviceApi, entry: LibraryEntry, previous: NowPlaying? = null) {
        player = NowPlaying(getApplication(), active, entry,
            onRevoked = { forget("此设备已解除绑定，请重新扫码。") },
            onVideoChange = { from, target ->
                if (player === from && showPlayer && api === active) {
                    rememberVideo(from)
                    from.close()
                    startPlayer(active, target, from)
                }
            }, previousVideo = previous)
    }

    fun hidePlayer() {
        showPlayer = false
        player?.takeUnless { it.audio }?.let {
            rememberVideo(it)
            closePlayer(stopAudio = false)
        }
    }

    private fun rememberVideo(now: NowPlaying) {
        val id = now.entry.id
        val known = selected?.takeIf { it.id == id } ?: entries.firstOrNull { it.id == id } ?:
            continuing.firstOrNull { it.id == id } ?: now.entry
        val position = if (now.ended) 0 else now.position
        val updated = known.copy(position = position, duration = now.duration)
        selectionJob?.cancel()
        if (selected?.id == id) selected = updated
        entries = entries.map { if (it.id == id) it.copy(position = position, duration = now.duration) else it }
        continuing = (listOf(updated) + continuing.filter { it.id != id })
            .filter { it.position > 0 }.take(16)
    }

    fun stopAudio() {
        closePlayer(stopAudio = true)
    }

    private fun closePlayer(stopAudio: Boolean) {
        val current = player
        if (stopAudio && current?.audio == true) current.player?.let {
            it.stop()
            it.clearMediaItems()
        }
        current?.close()
        player = null
        showPlayer = false
    }

    fun back(): Boolean {
        if (downloadsOpen) { downloadsOpen = false; return true }
        if (selection.isNotEmpty()) { clearSelection(); return true }
        if (reader != null) { closeReader(); return true }
        if (showPlayer) { hidePlayer(); return true }
        if (selected != null) {
            selected = null
            selectionJob?.cancel()
            return true
        }
        if (search.isNotEmpty()) { search(""); return true }
        if (section == Section.Folders && trail.size > 1) { openFolder(trail[trail.lastIndex - 1]); return true }
        if (section != Section.Home) { navigate(Section.Home); return true }
        return false
    }

    fun closeReader() {
        reader = null
        refreshReading()
    }

    private fun refreshReading() {
        val active = api ?: return
        viewModelScope.launch {
            readingWrites.withLock {
                try {
                    val data = withContext(Dispatchers.IO) { active.json("/api/me/reading") }
                    if (api === active) reading = data.optJSONArray("items").objects().map(LibraryEntry::read)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    if (error is ApiFailure && error.status == 401 && api === active) handle(error)
                }
            }
        }
    }

    fun saveReading(id: String, position: ReadPosition) {
        val active = api ?: return
        viewModelScope.launch {
            readingWrites.withLock {
                if (api !== active) return@withLock
                try {
                    withContext(Dispatchers.IO) { active.request("/api/me/reading/$id", "PUT", position.json()) }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    if (error is ApiFailure && error.status == 401 && api === active) handle(error)
                }
            }
        }
    }

    suspend fun cover(id: String, readable: Boolean = false): Bitmap? {
        covers.get(id)?.let { return it }
        val active = api ?: return null
        repeat(if (readable) 1 else 4) { attempt ->
            val image = try {
                withContext(Dispatchers.IO) {
                    if (readable) readerBitmap(active, "/api/reader/$id/thumbnail", 280_000)
                    else {
                        val imageBytes = active.bytes("/api/media/$id/thumbnail")
                        if (imageBytes == null) null else BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
                    }
                }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                return null
            }
            if (image != null) {
                if (api === active) covers.put(id, image)
                return image
            }
            if (!readable && attempt < 3) kotlinx.coroutines.delay(1500L * (attempt + 1))
        }
        return null
    }

    private fun handle(error: Exception) {
        if (error is ApiFailure && error.status == 401) forget("此设备已解除绑定，请重新扫码。")
        else this.error = friendly(error)
    }

    override fun onCleared() {
        closePlayer(stopAudio = false)
        super.onCleared()
    }
}

internal fun friendly(error: Exception): String = when (error) {
    is SSLException -> "无法验证服务器证书，请核对电脑地址，或重新扫码绑定。"
    is ApiFailure -> error.message.orEmpty()
    is java.net.ConnectException, is java.net.SocketTimeoutException -> "无法连接电脑。请确认服务已启动，且设备和电脑在同一局域网。"
    is java.io.IOException -> error.message?.takeIf { it.any { char -> char in '\u4E00'..'\u9FFF' } }
        ?: "连接暂时不可用，请检查网络后重试。"
    else -> "无法完成操作，请重试。"
}
