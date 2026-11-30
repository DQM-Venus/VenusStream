package com.venus.stream.companion

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

private const val BLOCK = 2048
private val encodings = listOf("" to "自动识别", "UTF-8" to "UTF-8", "GB18030" to "GB18030 / GBK",
    "UTF-16LE" to "UTF-16 LE", "UTF-16BE" to "UTF-16 BE", "Big5" to "Big5", "Shift_JIS" to "Shift_JIS")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TextReader(book: ReadManifest, data: ReaderData, saved: ReadPosition?, favorite: Boolean,
                        back: () -> Unit, toggleFavorite: () -> Unit, download: () -> Unit,
                        mark: (ReadPosition) -> Unit) {
    val preferences = LocalContext.current.getSharedPreferences("venus-text-reader", Context.MODE_PRIVATE)
    var font by rememberSaveable { mutableIntStateOf(preferences.getInt("font", 18)) }
    var spacing by rememberSaveable { mutableIntStateOf(preferences.getInt("spacing", 1)) }
    var width by rememberSaveable { mutableIntStateOf(preferences.getInt("width", 1)) }
    var light by rememberSaveable { mutableStateOf(preferences.getBoolean("light", false)) }
    var encoding by rememberSaveable(book.id) { mutableStateOf(saved?.encoding.orEmpty()) }
    var meta by remember(book.id) { mutableStateOf<ReadText?>(null) }
    var issue by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    var seek by rememberSaveable(book.id) { mutableStateOf<Int?>(saved?.offset ?: 0) }
    var settings by remember { mutableStateOf(false) }
    var find by remember { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    var lastMatch by remember { mutableStateOf<Int?>(null) }
    var finding by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf("") }
    val chunks = remember(book.id) { mutableStateMapOf<Int, String>() }
    val layouts = remember(book.id) { mutableStateMapOf<Int, TextLayoutResult>() }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val foreground = if (light) Color(0xFF28231D) else Color(0xFFF0EBE2)
    val background = if (light) Color(0xFFF8F2E8) else Night
    val soft = if (light) Color(0xFF67584B) else Muted
    val offset by remember(list) {
        derivedStateOf {
            val index = list.firstVisibleItemIndex
            val text = chunks[index]
            val layout = layouts[index]
            val local = if (text != null && layout != null && layout.lineCount > 0) {
                val line = layout.getLineForVerticalPosition(list.firstVisibleItemScrollOffset.toFloat())
                text.codePointCount(0, layout.getLineStart(line).coerceIn(0, text.length))
            } else 0
            index * BLOCK + local
        }
    }
    val latestMark by rememberUpdatedState(mark)

    LaunchedEffect(book.id, encoding, retry) {
        meta = null
        issue = ""
        chunks.clear()
        layouts.clear()
        try {
            val first = data.text(book, encoding = encoding, limit = BLOCK)
            chunks[0] = first.text
            meta = first
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            issue = friendly(error)
        }
    }

    LaunchedEffect(meta, seek) {
        val loaded = meta ?: return@LaunchedEffect
        val requested = seek ?: return@LaunchedEffect
        if (loaded.total <= 0) {
            seek = null
            return@LaunchedEffect
        }
        val at = requested.coerceIn(0, loaded.total - 1)
        val block = at / BLOCK
        if (block !in chunks) {
            try {
                chunks[block] = data.text(book, block * BLOCK, loaded.encoding, limit = BLOCK).text
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                issue = friendly(error)
                return@LaunchedEffect
            }
        }
        list.scrollToItem(block)
        val text = chunks[block].orEmpty()
        val local = text.offsetByCodePoints(0, (at % BLOCK).coerceAtMost(text.codePointCount(0, text.length)))
        val layout = withTimeoutOrNull(1800) { snapshotFlow { layouts[block] }.filterNotNull().first() }
        if (layout != null && local > 0 && local <= layout.layoutInput.text.length) {
            val line = layout.getLineForOffset(local)
            list.scrollToItem(block, layout.getLineTop(line).roundToInt())
        }
        latestMark(ReadPosition(book.revision, offset = at, encoding = loaded.encoding))
        seek = null
    }
    LaunchedEffect(offset, seek, meta) {
        val loaded = meta ?: return@LaunchedEffect
        if (seek == null && loaded.total > 0) {
            latestMark(ReadPosition(book.revision, offset = offset.coerceIn(0, loaded.total), encoding = loaded.encoding))
        }
    }

    fun searchNext() {
        val loaded = meta ?: return
        val term = search.trim()
        if (term.isEmpty() || finding) return
        finding = true
        searchError = ""
        scope.launch {
            try {
                val result = data.text(book, lastMatch?.plus(1) ?: offset, loaded.encoding, term, 1).matchOffset
                if (result == null) searchError = "全文未找到匹配内容。"
                else {
                    lastMatch = result
                    seek = result
                    find = false
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                searchError = friendly(error)
            } finally {
                finding = false
            }
        }
    }

    Surface(Modifier.fillMaxSize(), color = background, contentColor = foreground) {
        Column(Modifier.fillMaxSize()) {
            ReaderBar(book.title, back, favorite, toggleFavorite, download) {
                IconButton(onClick = { find = true }, enabled = meta?.total?.let { it > 0 } == true) {
                    Icon(Icons.Default.Search, "全文查找")
                }
                IconButton(onClick = { settings = true }) { Icon(Icons.Default.MoreVert, "文本阅读设置") }
            }
            HorizontalDivider(color = soft.copy(alpha = .24f))
            val loaded = meta
            if (issue.isNotEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    ReaderError(issue) { seek = seek ?: offset; retry++ }
                }
            } else if (loaded == null || loaded.total == 0) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (loaded == null) CircularProgressIndicator(Modifier.size(26.dp))
                    else ReaderError("这个文件没有文字。")
                }
            } else {
                val measure = listOf(460.dp, 650.dp, 850.dp)[width]
                val lineHeight = (font * listOf(1.38f, 1.65f, 1.95f)[spacing]).sp
                LazyColumn(state = list, modifier = Modifier.weight(1f).widthIn(max = measure).fillMaxWidth()
                    .align(Alignment.CenterHorizontally), contentPadding = PaddingValues(22.dp, 16.dp, 22.dp, 44.dp)) {
                    items((loaded.total + BLOCK - 1) / BLOCK, key = { it }) { block ->
                        var blockIssue by remember { mutableStateOf("") }
                        var blockRetry by remember { mutableIntStateOf(0) }
                        LaunchedEffect(block, loaded.encoding, blockRetry) {
                            if (block !in chunks) try {
                                blockIssue = ""
                                chunks[block] = data.text(book, block * BLOCK, loaded.encoding, limit = BLOCK).text
                                val center = list.firstVisibleItemIndex
                                if (chunks.size > 18) chunks.keys.filter { abs(it - center) > 7 && it != block }
                                    .forEach { chunks.remove(it); layouts.remove(it) }
                            } catch (error: Exception) {
                                if (error is CancellationException) throw error
                                blockIssue = friendly(error)
                            }
                        }
                        val text = chunks[block]
                        if (text != null) Text(text, style = MaterialTheme.typography.bodyLarge.copy(
                            color = foreground, fontSize = font.sp, lineHeight = lineHeight),
                            onTextLayout = {
                                layouts[block] = it
                                if (layouts.size > 24) layouts.keys.filter { index ->
                                    abs(index - list.firstVisibleItemIndex) > 7 && index != block
                                }.forEach(layouts::remove)
                            })
                        else if (blockIssue.isNotEmpty()) ReaderError(blockIssue) { blockRetry++ }
                        else Box(Modifier.fillMaxWidth().height(100.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(20.dp))
                        }
                    }
                }
            }
            if (loaded != null) Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text(loaded.encoding, color = soft, style = MaterialTheme.typography.labelMedium)
                val done = if (!list.canScrollForward && loaded.total > 0) 100
                    else if (loaded.total > 0) (offset.toLong() * 100 / loaded.total).coerceIn(0, 100).toInt() else 0
                Text("$done%", color = soft, style = MaterialTheme.typography.labelMedium)
            }
        }
    }

    if (settings) ModalBottomSheet(onDismissRequest = { settings = false }, containerColor = SurfaceRaised) {
        LazyColumn(contentPadding = PaddingValues(22.dp, 0.dp, 22.dp, 22.dp)) {
            item {
                Text("文本阅读设置", style = MaterialTheme.typography.titleLarge)
                Text("字号", Modifier.padding(top = 12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = font > 14, onClick = {
                        seek = offset; font--; preferences.edit { putInt("font", font) }
                    }) { Text("缩小") }
                    Text("$font sp")
                    TextButton(enabled = font < 34, onClick = {
                        seek = offset; font++; preferences.edit { putInt("font", font) }
                    }) { Text("放大") }
                }
                ReaderChoices("行距", listOf("紧凑", "标准", "宽松"), spacing) {
                    seek = offset; spacing = it; preferences.edit { putInt("spacing", it) }
                }
                ReaderChoices("行宽", listOf("窄", "标准", "宽"), width) {
                    seek = offset; width = it; preferences.edit { putInt("width", it) }
                }
                ReaderChoices("主题", listOf("夜间", "日间"), if (light) 1 else 0) {
                    light = it == 1; preferences.edit { putBoolean("light", light) }
                }
                Text("编码", Modifier.padding(top = 9.dp), style = MaterialTheme.typography.titleSmall)
            }
            items(encodings.size) { index ->
                val option = encodings[index]
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(encoding == option.first, onClick = {
                        if (encoding != option.first) {
                            encoding = option.first
                            seek = 0
                            lastMatch = null
                        }
                        settings = false
                    })
                    TextButton(onClick = {
                        if (encoding != option.first) {
                            encoding = option.first
                            seek = 0
                            lastMatch = null
                        }
                        settings = false
                    }) { Text(option.second) }
                }
            }
        }
    }
    if (find) AlertDialog(onDismissRequest = { find = false }, title = { Text("全文查找") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(search, { search = it.take(200); lastMatch = null; searchError = "" },
                label = { Text("要查找的文字") }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { searchNext() }))
            if (searchError.isNotEmpty()) Text(searchError, color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = {
        TextButton(onClick = ::searchNext, enabled = search.isNotBlank() && !finding) {
            Text(if (finding) "正在查找" else "查找下一处")
        }
    }, dismissButton = { TextButton(onClick = { find = false }) { Text("关闭") } })
}

@Composable
private fun ReaderChoices(label: String, choices: List<String>, selected: Int, change: (Int) -> Unit) {
    Text(label, style = MaterialTheme.typography.titleSmall)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        choices.forEachIndexed { index, choice ->
            FilterChip(index == selected, onClick = { change(index) }, label = { Text(choice) })
        }
    }
}
