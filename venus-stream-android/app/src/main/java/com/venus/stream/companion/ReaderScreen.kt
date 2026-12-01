package com.venus.stream.companion

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun ReaderScreen(entry: LibraryEntry, api: DeviceApi, sort: BrowseSort,
                          close: () -> Unit, favorite: (LibraryEntry) -> Unit,
                          save: (String, ReadPosition) -> Unit, queueDownload: (LibraryEntry) -> Boolean) {
    val data = remember(api, entry.id) { ReaderData(api) }
    var book by remember(entry.id) { mutableStateOf<ReadManifest?>(null) }
    var saved by remember(entry.id) { mutableStateOf<ReadPosition?>(null) }
    var gallery by remember(entry.id) { mutableStateOf<List<ReadEntry>>(emptyList()) }
    var photoId by rememberSaveable(entry.id) { mutableStateOf(entry.id) }
    val photoFavorites = remember(entry.id) { mutableStateMapOf<String, Boolean>() }
    var problem by remember(entry.id) { mutableStateOf("") }
    var reload by remember(entry.id) { mutableIntStateOf(0) }
    var directory by rememberSaveable(entry.id) { mutableStateOf("") }
    var comicFolder by rememberSaveable(entry.id) { mutableStateOf<String?>(null) }
    var comicStart by rememberSaveable(entry.id) { mutableStateOf<String?>(null) }
    var pending by remember(entry.id) { mutableStateOf<ReadPosition?>(null) }
    var sent by remember(entry.id) { mutableStateOf<ReadPosition?>(null) }
    val latestSave by rememberUpdatedState(save)
    val host = LocalActivity.current as? LifecycleOwner
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var downloadJob by remember { mutableStateOf<Job?>(null) }
    var downloadStatus by remember { mutableStateOf<Pair<Long, Long>?>(null) }
    var exportId by remember(entry.id) { mutableStateOf(entry.id) }
    val download = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) downloadJob = scope.launch {
            downloadStatus = 0L to 0L
            try {
                data.download(exportId, context.contentResolver, uri) { written, total -> downloadStatus = written to total }
                snackbar.showSnackbar("已保存原文件。")
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                snackbar.showSnackbar(friendly(error))
            } finally {
                downloadStatus = null
            }
        }
    }
    val selectedPhoto = gallery.firstOrNull { it.id == photoId }
    val photo = if (selectedPhoto != null && selectedPhoto.id != entry.id) entry.copy(
        id = selectedPhoto.id, title = selectedPhoto.name.substringBeforeLast('.'),
        format = selectedPhoto.name.substringAfterLast('.'),
        favorite = photoFavorites[selectedPhoto.id] ?: selectedPhoto.favorite) else entry
    val export = {
        if (downloadStatus == null && !queueDownload(photo)) {
            exportId = photo.id
            download.launch("${photo.title}.${photo.format}")
        }
    }

    fun flush() {
        val value = pending ?: return
        if (sent == value) return
        sent = value
        latestSave(entry.id, value)
    }

    fun leave() {
        when {
            comicFolder != null -> { flush(); comicFolder = null; comicStart = null }
            directory.isNotEmpty() -> directory = directory.substringBeforeLast('/', "")
            else -> { flush(); close() }
        }
    }
    BackHandler(onBack = ::leave)
    LaunchedEffect(pending) {
        delay(900)
        flush()
    }
    DisposableEffect(host, entry.id) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) flush() }
        host?.lifecycle?.addObserver(observer)
        onDispose {
            host?.lifecycle?.removeObserver(observer)
            flush()
        }
    }

    LaunchedEffect(entry.id, api, reload) {
        problem = ""
        book = null
        try {
            val loaded = data.manifest(entry.id)
            if (loaded.mode == "image") gallery = data.gallery(entry.id, sort)
            else saved = data.progress(entry.id).takeIf { it.revision == loaded.revision }
            book = loaded
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            problem = friendly(error)
        }
    }

    Surface(Modifier.fillMaxSize(), color = Night, contentColor = MaterialTheme.colorScheme.onSurface) {
        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            val content = book
            when {
                content == null -> Column(Modifier.fillMaxSize()) {
                    ReaderBar(entry.title, ::leave, entry.favorite, { favorite(entry) }, export)
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        if (problem.isEmpty()) CircularProgressIndicator(Modifier.size(28.dp))
                        else ReaderError(problem) { reload++ }
                    }
                }
                content.mode == "text" -> TextReader(content, data, saved, entry.favorite, ::leave,
                    { favorite(entry) }, export, { pending = it })
                content.mode == "image" || content.mode == "comic" || comicFolder != null -> {
                    val pages = if (content.mode == "image") gallery else remember(content, comicFolder) {
                        val prefix = comicFolder.orEmpty()
                        content.entries.filter { it.kind == "image" && (prefix.isEmpty() || it.path.startsWith("$prefix/")) }
                    }
                    key(comicFolder) {
                        ImageReader(content, pages, comicStart ?: saved?.pageId ?: entry.id, data,
                            photo.favorite, ::leave, {
                                if (photo.id != entry.id) photoFavorites[photo.id] = !photo.favorite
                                favorite(photo)
                            }, export) { page ->
                            if (content.mode == "image") photoId = page
                            else {
                                val position = ReadPosition(content.revision, pageId = page)
                                pending = position
                                saved = position
                            }
                        }
                    }
                }
                else -> ArchiveBrowser(content, directory, data, saved?.pageId, entry.favorite, ::leave,
                    { favorite(entry) }, export, { directory = it }) { folder, page ->
                        comicFolder = folder
                        comicStart = page
                    }
            }
            downloadStatus?.let { status ->
                Surface(Modifier.align(Alignment.BottomCenter).padding(12.dp), color = SurfaceRaised,
                    shape = MaterialTheme.shapes.medium) {
                    Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (status.second > 0) "下载中 · ${(status.first * 100 / status.second).coerceIn(0, 100)}%" else "正在下载原文件")
                        IconButton(onClick = { downloadJob?.cancel() }) { Icon(Icons.Default.Close, "停止下载") }
                    }
                }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
internal fun ReaderBar(title: String, back: () -> Unit, favorite: Boolean, toggleFavorite: () -> Unit,
                       download: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
        Text(title, Modifier.weight(1f).padding(horizontal = 7.dp), maxLines = 1,
            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        actions()
        IconButton(onClick = toggleFavorite) {
            Icon(if (favorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                if (favorite) "取消收藏" else "收藏", tint = if (favorite) Amber else LocalContentColor.current)
        }
        IconButton(onClick = download) { Icon(ControlIcons.Download, "下载原文件") }
    }
}

@Composable
internal fun ReaderError(message: String, retry: (() -> Unit)? = null) {
    Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(message, style = MaterialTheme.typography.bodyMedium)
        if (retry != null) TextButton(onClick = retry) {
            Icon(Icons.Default.Refresh, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("重试")
        }
    }
}

@Composable
private fun ArchiveBrowser(book: ReadManifest, directory: String, data: ReaderData, savedPage: String?, favorite: Boolean,
                           back: () -> Unit, toggleFavorite: () -> Unit, download: () -> Unit,
                           openDirectory: (String) -> Unit, read: (String, String?) -> Unit) {
    val prefix = if (directory.isEmpty()) "" else "$directory/"
    val scoped = remember(book, prefix) { book.entries.filter { it.path.startsWith(prefix) && it.path != directory } }
    val pages = remember(scoped) { scoped.filter { it.kind == "image" } }
    val children = remember(scoped, prefix) {
        val rows = linkedMapOf<String, ReadEntry>()
        for (entry in scoped) {
            val suffix = entry.path.removePrefix(prefix)
            if ('/' in suffix) {
                val name = suffix.substringBefore('/')
                val path = prefix + name
                rows.putIfAbsent(path, ReadEntry(path, path, name, "folder", 0))
            } else rows[entry.path] = entry
        }
        rows.values.sortedBy { it.kind != "folder" }
    }
    Column(Modifier.fillMaxSize()) {
        ReaderBar(book.title, back, favorite, toggleFavorite, download)
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(directory.ifEmpty { "压缩包根目录" }, style = MaterialTheme.typography.titleLarge, maxLines = 2,
                overflow = TextOverflow.Ellipsis)
            if (pages.isNotEmpty()) FilledTonalButton(onClick = {
                read(directory, savedPage?.takeIf { page -> pages.any { it.id == page } })
            }) {
                Icon(ControlIcons.Book, null, Modifier.size(19.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (pages.any { it.id == savedPage }) "继续漫画阅读 · ${pages.size} 页" else "漫画阅读 · ${pages.size} 页")
            }
        }
        HorizontalDivider(color = Hairline)
        if (children.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            ReaderError("这个目录是空的。")
        } else LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 12.dp)) {
            items(children, key = { it.path }) { item ->
                val open = item.kind == "folder" || item.kind == "image"
                Row(Modifier.fillMaxWidth().heightIn(min = 60.dp)
                    .clickable(enabled = open) {
                        if (item.kind == "folder") openDirectory(item.path) else read(directory, item.id)
                    }.padding(horizontal = 18.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(13.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(when (item.kind) {
                        "folder" -> ControlIcons.Folder
                        "image" -> ControlIcons.ImageFile
                        "audio" -> ControlIcons.Music
                        "video" -> ControlIcons.Video
                        else -> ControlIcons.TextFile
                    }, null, Modifier.size(26.dp), tint = if (open) Amber else Muted)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (item.kind != "folder") Text(
                            listOf(item.name.substringAfterLast('.', "").uppercase(),
                                android.text.format.Formatter.formatShortFileSize(LocalContext.current, item.size.coerceAtLeast(0)))
                                .filter(String::isNotBlank).joinToString(" · "), color = Muted,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
