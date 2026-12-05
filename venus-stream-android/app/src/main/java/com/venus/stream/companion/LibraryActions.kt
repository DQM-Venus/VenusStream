package com.venus.stream.companion

import android.content.Intent
import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryActions(model: LibraryModel, requestNotifications: () -> Unit,
                            content: @Composable ((List<LibraryEntry>) -> Unit, () -> Unit) -> Unit) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    fun enqueue(entries: List<LibraryEntry>, folder: Uri) {
        val api = model.api ?: return
        if (entries.isEmpty()) return
        model.downloads.enqueue(entries, folder, api)
        model.clearSelection()
        model.downloadsOpen = true
        requestNotifications()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { folder ->
        val pending = model.downloadSelection
        model.downloadSelection = emptyList()
        if (folder != null) {
            try {
                resolver.takePersistableUriPermission(folder,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                model.rememberDownloadLocation(folder)
                enqueue(pending, folder)
            } catch (_: SecurityException) {
                Toast.makeText(context, "无法写入所选文件夹，请重新选择。", Toast.LENGTH_LONG).show()
            }
        }
    }
    val download: (List<LibraryEntry>) -> Unit = {
        val saved = model.downloadLocation
        if (saved != null && resolver.canUseDownloadFolder(saved)) {
            enqueue(it, saved)
        } else {
            model.downloadSelection = it
            picker.launch(null)
        }
    }
    content(download) {
        model.downloadSelection = emptyList()
        picker.launch(model.downloadLocation)
    }
    model.actionsFor?.let { entry ->
        ModalBottomSheet(onDismissRequest = { model.actionsFor = null }) {
            Column(Modifier.fillMaxWidth().widthIn(max = 560.dp).navigationBarsPadding().padding(bottom = 16.dp)) {
                Text(entry.title, Modifier.padding(horizontal = 20.dp, vertical = 9.dp),
                    style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                DropdownMenuItem(text = { Text(if (entry.favorite) "取消收藏" else "收藏") },
                    leadingIcon = { Icon(if (entry.favorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder, null) },
                    enabled = entry.id !in model.changingFavorites,
                    onClick = { model.actionsFor = null; model.favorite(entry) })
                DropdownMenuItem(text = { Text("下载原文件") },
                    leadingIcon = { Icon(ControlIcons.Download, null) }, enabled = entry.available,
                    onClick = { model.actionsFor = null; download(listOf(entry)) })
                DropdownMenuItem(text = { Text("多选") },
                    leadingIcon = { Icon(ControlIcons.Select, null) }, enabled = entry.available,
                    onClick = { model.actionsFor = null; model.toggleSelection(entry) })
                if (!entry.readable) DropdownMenuItem(text = { Text("详情") },
                    leadingIcon = { Icon(ControlIcons.Info, null) },
                    onClick = { model.actionsFor = null; model.details(entry) })
            }
        }
    }
}

internal fun ContentResolver.canUseDownloadFolder(folder: Uri): Boolean =
    persistedUriPermissions.any { it.uri == folder && it.isReadPermission && it.isWritePermission }

@Composable
internal fun DownloadLocationSetting(folder: Uri?, change: () -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val label by produceState(if (folder == null) "未设置" else "正在读取目录", folder) {
        if (folder == null) {
            value = "未设置"
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            if (!resolver.canUseDownloadFolder(folder)) {
                return@withContext "需重新授权"
            }
            runCatching {
                val id = DocumentsContract.getTreeDocumentId(folder)
                if (folder.authority == "com.android.externalstorage.documents") {
                    val path = id.substringAfter(':', "").ifBlank { "根目录" }
                    val volume = id.substringBefore(':')
                    if (volume == "primary") "内部存储 / $path" else "$volume / $path"
                } else {
                    val document = DocumentsContract.buildDocumentUriUsingTree(folder, id)
                    resolver.query(document, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "需重新选择目录"
                }
            }.getOrDefault("目录不可访问")
        }
    }
    Surface(onClick = change, modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth(),
        color = SurfaceRaised, shape = MaterialTheme.shapes.medium) {
        Row(Modifier.padding(horizontal = 13.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(ControlIcons.Download, null, tint = Amber)
            Column(Modifier.weight(1f)) {
                Text("下载目录", style = MaterialTheme.typography.titleSmall)
                Text(label, style = MaterialTheme.typography.bodySmall, color = Muted,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Text("更改", color = Amber, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
internal fun SelectionBar(model: LibraryModel, download: (List<LibraryEntry>) -> Unit) {
    val selected = model.selection.values.toList()
    Surface(color = SurfaceRaised) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconControl(Icons.Default.Close, "退出多选", model::clearSelection)
            Text("已选 ${selected.size} 项", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            IconControl(ControlIcons.Select, "选中已加载文件", model::selectLoaded)
            IconControl(Icons.Default.FavoriteBorder, "批量收藏", {
                selected.filterNot { it.favorite }.forEach { model.favorite(it, true) }
                model.clearSelection()
            })
            IconControl(ControlIcons.Download, "批量下载", { download(selected) }, tint = Amber)
        }
    }
}

@Composable
internal fun EntryActionButton(model: LibraryModel, entry: LibraryEntry) {
    if (entry.kind == "folder") return
    if (model.selection.isNotEmpty()) {
        Checkbox(entry.id in model.selection, { model.toggleSelection(entry) }, enabled = entry.available)
    } else {
        IconControl(Icons.Default.MoreVert, "${entry.title} 的更多操作", { model.actionsFor = entry }, tint = Muted)
    }
}

@Composable
internal fun DownloadsScreen(queue: DownloadQueue, close: () -> Unit) {
    val tasks by queue.tasks.collectAsState()
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconControl(Icons.AutoMirrored.Filled.ArrowBack, "返回媒体库", close)
                Text("下载", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold)
                if (tasks.any { it.state in setOf(DownloadState.Waiting, DownloadState.Running) }) {
                    IconControl(ControlIcons.Pause, "暂停全部下载", { queue.pauseAll() })
                } else if (tasks.any { it.state in setOf(DownloadState.Paused, DownloadState.Failed) }) {
                    IconControl(Icons.Default.Refresh, "继续全部下载", queue::resumeAll)
                }
            }
            HorizontalDivider(color = Hairline)
            if (tasks.isEmpty()) {
                Text("还没有下载", Modifier.padding(24.dp), color = Muted)
            } else {
                LazyColumn(Modifier.widthIn(max = 760.dp).fillMaxSize().align(Alignment.CenterHorizontally),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                    items(tasks, key = { it.key }) { task -> DownloadRow(queue, task) }
                }
            }
        }
    }
}

@Composable
private fun DownloadRow(queue: DownloadQueue, task: DownloadTask) {
    val context = LocalContext.current
    var menu by remember(task.key) { mutableStateOf(false) }
    val percentage = downloadPercent(task.written, task.total)
    val progress = if (task.total > 0 && task.state != DownloadState.Complete) " · $percentage%" else ""
    val speed = task.speedLabel(context)?.let { " · $it" }.orEmpty()
    Row(Modifier.fillMaxWidth().heightIn(min = 72.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(ControlIcons.Download, null, Modifier.padding(start = 4.dp, end = 12.dp),
            tint = if (task.state == DownloadState.Complete) Amber else Muted)
        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
            Text(task.fileName, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(task.error.ifBlank { task.state.label + progress + speed },
                color = if (task.state == DownloadState.Failed) MaterialTheme.colorScheme.error else Muted,
                style = MaterialTheme.typography.bodySmall)
            if (task.state == DownloadState.Running) {
                if (task.total > 0) LinearProgressIndicator(progress = { percentage / 100f },
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp), color = Amber, trackColor = Hairline)
                else LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp), color = Amber, trackColor = Hairline)
            }
        }
        when (task.state) {
            DownloadState.Waiting, DownloadState.Running ->
                IconControl(ControlIcons.Pause, "暂停下载", { queue.pause(task.key) })
            DownloadState.Paused, DownloadState.Failed ->
                IconControl(Icons.Default.Refresh, "继续下载", { queue.retry(task.key) })
            DownloadState.Complete -> IconControl(ControlIcons.External, "打开文件", {
                val ext = task.fileName.substringAfterLast('.', "").lowercase()
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                val open = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(task.document), mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (!runCatching { context.startActivity(open) }.isSuccess) {
                    Toast.makeText(context, "无法打开文件，请在下载位置查看。", Toast.LENGTH_LONG).show()
                }
            })
            DownloadState.Canceled -> Unit
        }
        Box {
            IconControl(Icons.Default.MoreVert, "下载操作", { menu = true })
            DropdownMenu(menu, { menu = false }) {
                val finished = task.state in setOf(DownloadState.Complete, DownloadState.Canceled)
                DropdownMenuItem(text = { Text(if (finished) "移除记录" else "取消下载") }, onClick = {
                    menu = false
                    if (finished) queue.dismiss(task.key) else queue.cancel(task.key)
                })
            }
        }
    }
    HorizontalDivider(color = Hairline)
}
