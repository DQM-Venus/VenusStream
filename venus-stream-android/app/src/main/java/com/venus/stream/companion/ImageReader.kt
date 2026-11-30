package com.venus.stream.companion

import android.content.Context
import android.os.Build
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class PageMode(val label: String) { Single("单页"), Long("条漫 · 连续滚动"), Double("双页") }
private const val PREFETCH_TILES_PER_GROUP = 12

@Composable
internal fun ImageReader(book: ReadManifest, pages: List<ReadEntry>, initial: String, data: ReaderData,
                         favorite: Boolean, back: () -> Unit, toggleFavorite: () -> Unit,
                         download: () -> Unit, mark: (String) -> Unit) {
    if (pages.isEmpty()) {
        Column(Modifier.fillMaxSize()) {
            ReaderBar(book.title, back, favorite, toggleFavorite, download)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { ReaderError("这里没有可读图片。") }
        }
        return
    }
    val comic = book.mode != "image"
    val preferences = LocalContext.current.getSharedPreferences("venus-comic-reader", Context.MODE_PRIVATE)
    val host = LocalActivity.current as? NativeActivity
    val keyName = if (comic) book.id else "gallery"
    val start = remember(pages) { pages.indexOfFirst { it.id == initial }.coerceAtLeast(0) }
    var current by rememberSaveable(pages.first().id, pages.last().id) { mutableIntStateOf(start) }
    var visible by rememberSaveable { mutableStateOf(true) }
    var original by rememberSaveable { mutableStateOf(true) }
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    var jump by remember { mutableStateOf(false) }
    var shortcuts by remember { mutableStateOf(false) }
    var target by remember { mutableIntStateOf(-1) }
    var options by remember { mutableStateOf(false) }
    var enhancementOpen by remember(keyName) { mutableStateOf(false) }
    var comparing by remember(keyName) { mutableStateOf(false) }
    var enhancement by remember(preferences, keyName) { mutableStateOf(preferences.comicEnhancement(keyName)) }
    var mode by remember(keyName) {
        val savedName = preferences.getString("$keyName:mode", "")
        mutableStateOf(PageMode.entries.firstOrNull { it.name == savedName } ?: PageMode.Single)
    }
    var rtl by remember(keyName) { mutableStateOf(preferences.getBoolean("$keyName:rtl", false)) }
    var volumePaging by remember { mutableStateOf(preferences.getBoolean("volume-paging", false)) }
    val long = mode == PageMode.Long
    val latestMark by rememberUpdatedState(mark)
    val enhanced = comic && enhancement.enabled && !comparing
    val contrast = if (enhanced) enhancement.contrast else 0
    val contrastFilter = remember(contrast) { comicContrast(contrast) }
    fun saveEnhancement() = preferences.saveComicEnhancement(keyName, enhancement)
    fun closeEnhancement() {
        comparing = false
        enhancementOpen = false
        saveEnhancement()
    }
    BackHandler(enhancementOpen, onBack = ::closeEnhancement)

    LaunchedEffect(current, pages) {
        pages.getOrNull(current)?.let { latestMark(it.id) }
    }
    DisposableEffect(host, fullscreen) {
        val window = host?.window
        val insets = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val bars = WindowInsetsCompat.Type.systemBars()
        val previous = insets?.systemBarsBehavior
        if (fullscreen && insets != null) {
            insets.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insets.hide(bars)
        }
        onDispose {
            if (fullscreen && insets != null) {
                insets.show(bars)
                if (previous != null) insets.systemBarsBehavior = previous
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xFF0C0F14))) {
        val wide = maxWidth >= 600.dp && maxWidth > maxHeight
        val spread = mode == PageMode.Double && wide
        val sharpenUnavailable = when {
            long || spread -> "仅单页可用"
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> "需要 Android 13 或更高版本"
            else -> null
        }
        val sharpen = if (enhanced && sharpenUnavailable == null) enhancement.sharpen else 0
        val sharpened = comicSharpen(sharpen)
        val viewport = IntSize(constraints.maxWidth, constraints.maxHeight)
        val stripWidth = with(LocalDensity.current) { minOf(maxWidth, 760.dp).roundToPx() }
        key(long, spread, rtl) {
            val scope = rememberCoroutineScope()
            val count = if (spread) 1 + pages.size / 2 else pages.size
            fun firstPage(group: Int) = if (spread && group > 0) group * 2 - 1 else group
            fun pagerIndex(index: Int) = if (spread) (index + 1) / 2 else index
            fun groupPages(group: Int): List<ReadEntry> {
                if (group !in 0 until count) return emptyList()
                val first = firstPage(group)
                val size = if (spread && group > 0) 2 else 1
                return pages.subList(first, minOf(first + size, pages.size))
            }

            val pager = if (long) null else rememberPagerState(pagerIndex(current).coerceIn(0, count - 1)) { count }
            val list = if (long) rememberLazyListState(current.coerceIn(pages.indices)) else null
            var zoomed by remember { mutableStateOf(false) }
            var zoomCommand by remember { mutableStateOf<Pair<Int, ReaderZoom>?>(null) }
            fun zoom(level: ReaderZoom) {
                zoomCommand = ((zoomCommand?.first ?: 0) + 1) to level
            }

            fun goTo(index: Int, animate: Boolean = false) {
                scope.launch {
                    val next = index.coerceIn(pages.indices)
                    if (list != null) list.scrollToItem(next)
                    if (pager != null) {
                        val destination = pagerIndex(next)
                        if (animate && abs(destination - pager.currentPage) == 1) pager.animateScrollToPage(destination)
                        else pager.scrollToPage(destination)
                    }
                    if (next != current) zoomCommand = null
                    current = next
                }
            }

            fun step(direction: Int) {
                if (list != null) {
                    scope.launch {
                        val viewport = list.layoutInfo.viewportSize.height
                        if (viewport > 0) list.animateScrollBy(direction * viewport * .86f)
                    }
                } else if (pager != null) {
                    val group = (pager.targetPage + direction).coerceIn(0, count - 1)
                    if (group != pager.targetPage) goTo(firstPage(group), animate = true)
                }
            }

            val handleKey by rememberUpdatedState<(KeyEvent) -> Boolean> { event ->
                if (enhancementOpen) {
                    if (event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                        if (event.action == KeyEvent.ACTION_UP) closeEnhancement()
                        true
                    } else false
                } else if (options || shortcuts || jump) false
                else when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        val direction = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                        step(if (rtl && !long) -direction else direction)
                        true
                    }
                    KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_UP -> { step(-1); true }
                    KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_DOWN -> { step(1); true }
                    KeyEvent.KEYCODE_SPACE -> { step(if (event.isShiftPressed) -1 else 1); true }
                    KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                        if (volumePaging) step(if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) 1 else -1)
                        volumePaging
                    }
                    KeyEvent.KEYCODE_MOVE_HOME -> { goTo(0); true }
                    KeyEvent.KEYCODE_MOVE_END -> { goTo(pages.lastIndex); true }
                    KeyEvent.KEYCODE_G -> { if (event.repeatCount == 0) jump = true; true }
                    KeyEvent.KEYCODE_F -> {
                        if (event.repeatCount == 0) {
                            fullscreen = !fullscreen
                            visible = !fullscreen
                        }
                        true
                    }
                    KeyEvent.KEYCODE_ESCAPE -> {
                        if (event.repeatCount == 0) {
                            if (fullscreen || !visible) {
                                fullscreen = false
                                visible = true
                            } else back()
                        }
                        true
                    }
                    KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_ADD ->
                        (!long).also { if (it) zoom(ReaderZoom.In) }
                    KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT ->
                        (!long).also { if (it) zoom(ReaderZoom.Out) }
                    KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> (!long).also { if (it) zoom(ReaderZoom.Reset) }
                    else -> false
                }
            }
            DisposableEffect(host) {
                val receiver: (KeyEvent) -> Boolean = { handleKey(it) }
                host?.readerKeyHandler = receiver
                onDispose { if (host?.readerKeyHandler === receiver) host.readerKeyHandler = null }
            }

            LaunchedEffect(target) {
                if (target >= 0) {
                    goTo(target)
                    target = -1
                }
            }
            if (list != null) {
                LaunchedEffect(list) {
                    snapshotFlow {
                        if (list.canScrollBackward && !list.canScrollForward &&
                            list.layoutInfo.visibleItemsInfo.lastOrNull()?.index == pages.lastIndex) pages.lastIndex
                        else list.firstVisibleItemIndex
                    }.collect { current = it.coerceIn(pages.indices) }
                }
                LazyColumn(state = list, modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    itemsIndexed(pages, key = { _, page -> page.id }) { index, page ->
                        val onScreen by remember(list, index) {
                            derivedStateOf { list.layoutInfo.visibleItemsInfo.any { it.index == index } }
                        }
                        ReaderPicture(book, page, data, original, Modifier.widthIn(max = 760.dp).fillMaxWidth(),
                            long = true, playing = onScreen, contrast = contrastFilter, visibleY = {
                                val layout = list.layoutInfo
                                layout.visibleItemsInfo.firstOrNull { it.index == index }?.let { item ->
                                    maxOf(0, layout.viewportStartOffset - item.offset) until
                                        minOf(item.size, layout.viewportEndOffset - item.offset)
                                }
                            }, onTap = { visible = !visible })
                    }
                }
            }
            if (pager != null) {
                LaunchedEffect(pager) {
                    snapshotFlow { pager.settledPage }.collect { value ->
                        val first = firstPage(value)
                        if (current !in first..(first + if (spread && value > 0) 1 else 0)) {
                            current = first.coerceIn(pages.indices)
                        }
                        zoomCommand = null
                        zoomed = false
                    }
                }
                HorizontalPager(state = pager, modifier = Modifier.fillMaxSize(), reverseLayout = rtl,
                    userScrollEnabled = !zoomed) { page ->
                    val rowPages = groupPages(page)
                    val visiblePages = if (rtl) rowPages.asReversed() else rowPages
                    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically) {
                        for (item in visiblePages) {
                            val active = page == pager.settledPage
                            ReaderPicture(book, item, data, original, Modifier.weight(1f).fillMaxHeight(),
                                playing = active && page == pager.currentPage,
                                decodeVisible = page == pager.currentPage,
                                contrast = contrastFilter,
                                sharpened = if (page == pager.currentPage) sharpened else Modifier,
                                zoomCommand = zoomCommand.takeIf { active && item.id == pages.getOrNull(current)?.id },
                                onZoom = { if (page == pager.currentPage) zoomed = it },
                                onTap = { edge ->
                                    if (edge == 0) visible = !visible
                                    else step(if (rtl) -edge else edge)
                                })
                        }
                    }
                }
            }

            val backward = list?.lastScrolledBackward == true
            val anchor by remember(pager, list, backward) {
                derivedStateOf {
                    pager?.settledPage ?: list?.layoutInfo?.visibleItemsInfo?.let { items ->
                        (if (backward) items.firstOrNull() else items.lastOrNull())?.index
                    } ?: current
                }
            }
            LaunchedEffect(book, pages, anchor, backward, original, viewport, stripWidth) {
                if (viewport.width <= 0 || viewport.height <= 0) return@LaunchedEffect
                val next = anchor + if (backward) -1 else 1
                val previous = anchor + if (backward) 1 else -1
                for (group in listOf(next, previous)) {
                    val neighbors = groupPages(group)
                    for (neighbor in neighbors) {
                        try {
                            data.regionTiles.awaitIdle()
                            val image = data.picture(book, neighbor, original)
                            if (!original || group != next || image !is RegionImage) continue
                            val width = if (long) minOf(stripWidth, (MAX_LONG_PAGE_HEIGHT * image.ratio).roundToInt())
                                else viewport.width / neighbors.size
                            if (width <= 0) continue
                            val height = if (long) (width / image.ratio).roundToInt().coerceIn(1, MAX_LONG_PAGE_HEIGHT)
                                else viewport.height
                            val visibleHeight = minOf(height, viewport.height)
                            val range = if (backward) height - visibleHeight until height else 0 until visibleHeight
                            data.regionTiles.preload(image, IntSize(width, height), range,
                                PREFETCH_TILES_PER_GROUP / neighbors.size)
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                        }
                    }
                }
            }
        }

        if (visible) {
            Surface(Modifier.align(Alignment.TopCenter), color = Night.copy(alpha = .94f), contentColor = Color.White) {
                ReaderBar(if (comic) book.title else pages.getOrNull(current)?.name ?: book.title,
                    back, favorite, toggleFavorite, download) {
                    IconToggleButton(checked = original, onCheckedChange = { original = it }) {
                        Icon(ControlIcons.OriginalSize, if (original) "原图 · 切换至省内存模式" else "切换至原图",
                            tint = if (original) Amber else Color.White)
                    }
                    Box {
                        IconButton(onClick = { options = true }) { Icon(Icons.Default.MoreVert, "阅读设置") }
                        DropdownMenu(expanded = options, onDismissRequest = { options = false }) {
                            PageMode.entries.filter { it != PageMode.Double || wide }.forEach { choice ->
                                DropdownMenuItem(text = { Text(choice.label) }, trailingIcon = {
                                    if (mode == choice || (mode == PageMode.Double && !wide && choice == PageMode.Single))
                                        Icon(Icons.Default.Check, null, tint = Amber)
                                }, onClick = {
                                    mode = choice
                                    preferences.edit { putString("$keyName:mode", choice.name) }
                                    options = false
                                })
                            }
                            if (!long) {
                                HorizontalDivider()
                                listOf(false to "从左向右", true to "从右向左").forEach { (direction, label) ->
                                    DropdownMenuItem(text = { Text(label) }, trailingIcon = {
                                        if (rtl == direction) Icon(Icons.Default.Check, null, tint = Amber)
                                    }, onClick = {
                                        rtl = direction
                                        preferences.edit { putBoolean("$keyName:rtl", direction) }
                                        options = false
                                    })
                                }
                            }
                            HorizontalDivider()
                            if (comic) {
                                DropdownMenuItem(text = { Text("画面增强") }, trailingIcon = {
                                    if (enhancement.enabled) Icon(Icons.Default.Check, null, tint = Amber)
                                }, onClick = {
                                    options = false
                                    enhancementOpen = true
                                })
                            }
                            DropdownMenuItem(text = { Text("音量键翻页") }, trailingIcon = {
                                if (volumePaging) Icon(Icons.Default.Check, null, tint = Amber)
                            }, onClick = {
                                volumePaging = !volumePaging
                                preferences.edit { putBoolean("volume-paging", volumePaging) }
                                options = false
                            })
                            DropdownMenuItem(text = { Text(if (fullscreen) "退出全屏" else "进入全屏") }, onClick = {
                                fullscreen = !fullscreen
                                visible = !fullscreen
                                options = false
                            })
                            DropdownMenuItem(text = { Text("快捷键") }, onClick = {
                                shortcuts = true
                                options = false
                            })
                        }
                    }
                }
            }
            if (!enhancementOpen) {
                Surface(Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp), color = Night.copy(alpha = .94f),
                    shape = MaterialTheme.shapes.large, contentColor = Color.White) {
                    TextButton(onClick = { jump = true }) {
                        Text((current + 1).toString() + " / " + pages.size, color = Color.White,
                            style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
        if (enhancementOpen) {
            val horizontal = maxHeight < 420.dp && maxWidth >= 420.dp
            ComicEnhancementPanel(enhancement, comparing, sharpenUnavailable, horizontal, onChange = { updated ->
                val toggled = updated.enabled != enhancement.enabled
                enhancement = updated
                comparing = false
                if (toggled) saveEnhancement()
            }, onSave = ::saveEnhancement, onCompare = { comparing = it }, onClose = ::closeEnhancement,
                modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 8.dp, vertical = 8.dp)
                    .widthIn(max = if (horizontal) 548.dp else 420.dp).fillMaxWidth())
        }
    }
    if (jump) {
        val focus = remember { FocusRequester() }
        var input by remember {
            val page = (current + 1).toString()
            mutableStateOf(TextFieldValue(page, TextRange(0, page.length)))
        }
        val requested = input.text.toIntOrNull()?.takeIf { it in 1..pages.size }
        fun submit() {
            if (requested != null) {
                target = requested - 1
                jump = false
            }
        }
        AlertDialog(onDismissRequest = { jump = false }, title = { Text("跳到指定页") }, text = {
            OutlinedTextField(value = input, onValueChange = { value ->
                if (value.text.length <= 5 && value.text.all(Char::isDigit)) input = value
            }, modifier = Modifier.focusRequester(focus).onPreviewKeyEvent { event ->
                if (event.key != Key.Enter && event.key != Key.NumPadEnter) false
                else {
                    if (event.type == KeyEventType.KeyUp) submit()
                    true
                }
            },
                label = { Text("页码（1–" + pages.size + "）") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }))
            LaunchedEffect(focus) { focus.requestFocus() }
        }, confirmButton = {
            TextButton(enabled = requested != null, onClick = ::submit) { Text("跳转") }
        }, dismissButton = { TextButton(onClick = { jump = false }) { Text("取消") } })
    }
    if (shortcuts) {
        AlertDialog(onDismissRequest = { shortcuts = false }, title = { Text("阅读快捷键") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("方向键、Page Up / Down  翻页或滚动")
                Text("空格 / Shift + 空格  下一页或上一页")
                Text("Home / End  首页或末页")
                Text("+ / − / 0  放大、缩小或重置（翻页模式）")
                Text("G  跳页    F  全屏    Esc  返回")
            }
        }, confirmButton = { TextButton(onClick = { shortcuts = false }) { Text("关闭") } })
    }
}
