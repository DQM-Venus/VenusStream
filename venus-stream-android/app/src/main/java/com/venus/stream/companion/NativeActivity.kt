package com.venus.stream.companion

import android.app.PictureInPictureParams
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Rational
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch

internal val Night = Color(0xFF11141B)
internal val SurfaceRaised = Color(0xFF1C2330)
internal val Amber = Color(0xFFF2C488)
internal val Hairline = Color(0xFF353F4F)
internal val Muted = Color(0xFFACB7C8)

internal enum class VideoOrientation(val label: String, val androidMode: Int) {
    Automatic("跟随重力", ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR),
    Landscape("横屏", ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE),
    Portrait("竖屏", ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT)
}

class NativeActivity : ComponentActivity() {
    private val model by viewModels<LibraryModel>()
    private val updates by viewModels<AppUpdates>()
    internal var readerKeyHandler: ((KeyEvent) -> Boolean)? = null
    private val readerKeysDown = mutableSetOf<Int>()
    private var inPip by mutableStateOf(false)
    private var full by mutableStateOf(false)
    private var videoOrientation by mutableStateOf(VideoOrientation.Automatic)
    private var pendingLink by mutableStateOf<String?>(null)
    private var desktopLyricsFor by mutableStateOf<NowPlaying?>(null)
    private var desktopLyricsRequest: String? = null
    private var backgrounded by mutableStateOf(false)
    private val desktopOverlay by lazy {
        DesktopLyrics(this, dismiss = { desktopLyricsFor = null }, openPlayer = {
            model.player?.takeIf { it.audio }?.let { model.play(it.entry) }
            startActivity(Intent(this, NativeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        })
    }
    private val scanner = registerForActivityResult(ScanContract()) { result ->
        result.contents?.let { pendingLink = it }
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val overlayPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val requested = desktopLyricsRequest
        desktopLyricsRequest = null
        val player = model.player
        if (requested != null && player?.entry?.id == requested && player.audio && Settings.canDrawOverlays(this)) {
            activateDesktopLyrics(player)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        inPip = isInPictureInPictureMode
        full = savedInstanceState?.getBoolean("full") == true
        desktopLyricsRequest = savedInstanceState?.getString("desktopLyricsRequest")
        videoOrientation = VideoOrientation.entries.firstOrNull {
            it.name == savedInstanceState?.getString("videoOrientation")
        } ?: VideoOrientation.Automatic
        setContent {
            VenusTheme {
                LaunchedEffect(Unit) { updates.checkOnLaunch() }
                val favoriteState = rememberSaveableStateHolder()
                val libraryState = rememberSaveableStateHolder()
                val player = model.player
                val videoVisible = model.showPlayer && player?.audio == false && !model.downloadsOpen
                LaunchedEffect(videoVisible, inPip) {
                    if (full && !videoVisible) fullscreen(false)
                }
                BackHandler(model.showPlayer || model.reader != null || model.section != Section.Home ||
                    model.selected != null || model.selection.isNotEmpty() || model.downloadsOpen) {
                    if (full) fullscreen(false) else model.back()
                }
                when {
                    inPip && player != null -> CaptionPicture(player)
                    model.downloadsOpen -> DownloadsScreen(model.downloads) { model.downloadsOpen = false }
                    model.showPlayer && player != null -> PlayerScreen(
                        player, full, { fullscreen(!full) }, videoOrientation, ::changeVideoOrientation,
                        { if (full) fullscreen(false); model.hidePlayer() },
                        { pictureInPicture(player) }, desktopLyricsFor === player,
                        { toggleDesktopLyrics(player) }, model::stopAudio, { openOriginal(player) }
                    )
                    model.reader != null && model.api != null -> {
                        val entry = model.reader!!
                        ReaderScreen(entry, model.api!!, model.sort, model::closeReader, model::favorite,
                            model::saveReading, ::downloadFromReader)
                    }
                    model.api == null -> PairScreen(model, pendingLink,
                        { pendingLink = null }, { scan() }, model::pair)
                    else -> libraryState.SaveableStateProvider("library") {
                        LibraryActions(model, ::requestNotifications) { download, changeDownloadLocation ->
                            LibraryScreen(model, ::play, pendingLink, { pendingLink = null }, favoriteState, download,
                                changeDownloadLocation, updates)
                        }
                    }
                }
                if (!inPip) AppUpdatePrompt(updates)
            }
        }
        val library = model
        lifecycleScope.launch {
            snapshotFlow {
                val player = library.player
                val owner = desktopLyricsFor
                val available = player?.audio == true && player === owner
                val text = if (available && player.captionTrack != null && backgrounded && !inPip) {
                    player.captions.getOrNull(player.audioCaptionFrame().current)?.text ?: player.audioCaptionPlaceholder()
                } else null
                Triple(owner, available, text)
            }.collect { (owner, available, text) ->
                if (owner != null && !available) desktopLyricsFor = null
                if (text == null) desktopOverlay.hide()
                else if (!Settings.canDrawOverlays(this@NativeActivity) || !desktopOverlay.show(text)) {
                    desktopOverlay.hide()
                    desktopLyricsFor = null
                }
            }
        }
        dispatch(intent)
        if (full) fullscreen(true)
    }

    // 在按钮焦点移动与系统音量处理之前，先派发阅读器快捷键。
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP && readerKeysDown.remove(event.keyCode)) return true
        if (event.action == KeyEvent.ACTION_DOWN && !event.isCtrlPressed && !event.isAltPressed &&
            !event.isMetaPressed && readerKeyHandler?.invoke(event) == true) {
            readerKeysDown.add(event.keyCode)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("full", full)
        outState.putString("videoOrientation", videoOrientation.name)
        outState.putString("desktopLyricsRequest", desktopLyricsRequest)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dispatch(intent)
    }

    private fun dispatch(intent: Intent?) {
        if (intent?.action == "com.venus.stream.DOWNLOADS") {
            if (model.showPlayer && model.player?.audio == false) model.hidePlayer()
            model.downloadsOpen = true
        }
        if (intent?.action == Intent.ACTION_VIEW && intent.data?.host == "pair") {
            pendingLink = intent.dataString
        }
        if (intent?.action == "com.venus.stream.OPEN_AUDIO" && model.api != null) {
            val id = intent.getStringExtra("mediaId") ?: return
            if (!id.matches(Regex("[A-Fa-f0-9-]{36}"))) return
            val title = intent.getCharSequenceExtra("title")?.toString().orEmpty().ifBlank { "正在播放" }
            model.play(LibraryEntry(id, title, "audio", "", false, 0, 0, true))
        }
    }

    private fun play(entry: LibraryEntry) {
        model.play(entry)
        if (entry.kind == "audio") requestNotifications()
    }

    private fun downloadFromReader(entry: LibraryEntry): Boolean {
        val api = model.api ?: return false
        val folder = model.downloadLocation?.takeIf(contentResolver::canUseDownloadFolder) ?: return false
        model.downloads.enqueue(listOf(entry), folder, api)
        android.widget.Toast.makeText(this, "已加入下载队列", android.widget.Toast.LENGTH_SHORT).show()
        requestNotifications()
        return true
    }

    private fun requestNotifications() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            val preferences = getSharedPreferences("venus-ui", MODE_PRIVATE)
            if (!preferences.getBoolean("asked-notifications", false)) {
                preferences.edit { putBoolean("asked-notifications", true) }
                notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun scan() {
        scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("扫描电脑显示的 VenusStream 配对二维码")
            .setBeepEnabled(false).setOrientationLocked(false))
    }

    private fun openOriginal(player: NowPlaying) {
        val intent = player.originalPlaybackIntent(this) ?: return
        try {
            startActivity(Intent.createChooser(intent, "用本机播放器打开原片"))
            player.pause()
        } catch (_: ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "没有可打开原片的播放器。", android.widget.Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            android.widget.Toast.makeText(this, "无法把原片交给所选播放器。", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun changeVideoOrientation(mode: VideoOrientation) {
        videoOrientation = mode
        fullscreen(true)
    }

    private fun fullscreen(value: Boolean) {
        full = value
        if (!value) videoOrientation = VideoOrientation.Automatic
        updateVideoOrientation()
        updateSystemBars()
    }

    private fun updateVideoOrientation() {
        val target = if (full && !isInMultiWindowMode) videoOrientation.androidMode
            else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        if (requestedOrientation != target) requestedOrientation = target
    }

    private fun updateSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (full) controller.hide(WindowInsetsCompat.Type.systemBars())
        else controller.show(WindowInsetsCompat.Type.systemBars())
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (full) updateSystemBars()
        if (desktopLyricsFor != null) desktopOverlay.updateLayout()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        updateVideoOrientation()
    }

    private fun pictureInPicture(player: NowPlaying) {
        if (!player.audio || player.captionTrack == null) return
        val entered = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
            runCatching {
                enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(2, 1)).build())
            }.getOrDefault(false)
        if (entered) {
            desktopLyricsFor = null
            player.subtitlePanel = false
        } else player.subtitlePanel = !player.subtitlePanel
    }

    private fun toggleDesktopLyrics(player: NowPlaying) {
        if (desktopLyricsFor === player) {
            desktopLyricsFor = null
        } else if (player.audio && player.captionTrack != null) {
            if (Settings.canDrawOverlays(this)) {
                activateDesktopLyrics(player)
            } else {
                desktopLyricsRequest = player.entry.id
                val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                try {
                    overlayPermission.launch(intent)
                } catch (_: android.content.ActivityNotFoundException) {
                    desktopLyricsRequest = null
                    android.widget.Toast.makeText(this, "这台设备无法打开悬浮窗权限设置。", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun activateDesktopLyrics(player: NowPlaying) {
        player.subtitlePanel = false
        desktopLyricsFor = player
        moveTaskToBack(true)
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
    }

    override fun onStop() {
        super.onStop()
        backgrounded = !isChangingConfigurations
        if (!isChangingConfigurations && !inPip) model.player?.takeUnless { it.audio }?.let {
            it.cancelAutoNext()
            it.pause()
        }
    }

    override fun onStart() {
        super.onStart()
        backgrounded = false
        desktopOverlay.hide()
    }

    override fun onDestroy() {
        desktopOverlay.hide()
        super.onDestroy()
    }
}

@Composable
private fun VenusTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(
        primary = Amber, onPrimary = Color(0xFF302106), secondary = Color(0xFFC1CBE2),
        secondaryContainer = Color(0xFF493822), onSecondaryContainer = Amber,
        background = Night, surface = Night, surfaceContainer = SurfaceRaised,
        surfaceVariant = SurfaceRaised, onBackground = Color(0xFFF2F4F8), onSurface = Color(0xFFF2F4F8),
        onSurfaceVariant = Muted, outline = Hairline, error = Color(0xFFFFB5AC)
    ), content = content)
}

@Composable
private fun PairScreen(
    model: LibraryModel, pending: String?, clearPending: () -> Unit, scan: () -> Unit, pair: (String) -> Unit
) {
    var link by rememberSaveable { mutableStateOf("") }
    var paste by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(pending) {
        if (pending != null) { link = pending; clearPending(); pair(pending); link = "" }
    }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp)
            .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 440.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("VenusStream", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold)
                Text("连接媒体库", style = MaterialTheme.typography.headlineSmall)
                Text("在电脑端生成配对二维码", color = Muted, style = MaterialTheme.typography.bodyMedium)
                if (model.error.isNotEmpty()) Text(model.error, color = MaterialTheme.colorScheme.error)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = scan, enabled = !model.pairing, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(ControlIcons.Scan, contentDescription = null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (model.pairing) "连接中…" else "扫码连接")
                    }
                    IconControl(ControlIcons.Paste, "粘贴配对链接", { paste = !paste }, enabled = !model.pairing)
                }
                if (paste) {
                    OutlinedTextField(link, { link = it }, label = { Text("配对链接") },
                        trailingIcon = { IconControl(Icons.Default.Check, "配对", {
                            val entered = link; link = ""; pair(entered)
                        }, enabled = !model.pairing && link.isNotBlank()) },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

private val homeSections = listOf(Section.Home, Section.Folders, Section.Favorites, Section.Settings)
private fun Section.icon(): ImageVector = when (this) {
    Section.Home -> Icons.Default.Home
    Section.Folders -> ControlIcons.Folder
    Section.Favorites -> Icons.Default.FavoriteBorder
    Section.Settings -> Icons.Default.Settings
    Section.History -> ControlIcons.History
}

@Composable
private fun LibraryScreen(model: LibraryModel, play: (LibraryEntry) -> Unit, pending: String?, clear: () -> Unit,
                          favoriteState: SaveableStateHolder, download: (List<LibraryEntry>) -> Unit,
                          changeDownloadLocation: () -> Unit, updates: AppUpdates) {
    val chosen = model.selected
    val player = model.player
    val showNavigation = chosen == null
    Surface(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val split = maxWidth >= 840.dp
            val content: @Composable () -> Unit = {
                Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                    if (model.selection.isNotEmpty()) SelectionBar(model, download)
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        if (showNavigation || split) {
                            val width = Modifier.weight(if (split && chosen != null) .56f else 1f)
                            if (model.section == Section.Settings) {
                                SettingsScreen(model, Modifier.weight(1f), pending, clear, changeDownloadLocation, updates)
                            } else if (model.section == Section.Favorites) {
                                favoriteState.SaveableStateProvider(model.favoriteCategory.key) {
                                    FavoritesScreen(model, width, play)
                                }
                            } else {
                                favoriteState.SaveableStateProvider(listOf(model.section, model.folder.id, model.search,
                                    model.sort).joinToString("|", prefix = "browse|")) {
                                    BrowseScreen(model, width, play)
                                }
                            }
                        }
                        if (chosen != null && (split || !showNavigation)) {
                            if (split) VerticalDivider(color = Hairline)
                            DetailScreen(model, chosen, play, { download(listOf(chosen)) },
                                Modifier.weight(if (split) .44f else 1f))
                        }
                    }
                    if (player?.audio == true) MiniAudio(player, { model.play(player.entry) }, model::stopAudio)
                }
            }
            if (showNavigation || split) {
                // 导航结构改编自 Google Adaptive JetStream（Apache 2.0）。
                NavigationSuiteScaffold(navigationSuiteItems = {
                    homeSections.forEach { section ->
                        val active = section == model.section || section == Section.Favorites && model.section == Section.History
                        item(selected = active, onClick = { model.navigate(section) },
                            icon = { Icon(section.icon(), contentDescription = section.label) })
                    }
                }, modifier = Modifier.fillMaxSize(), content = content)
            } else content()
        }
    }
    if (pending != null && model.section != Section.Settings) {
        LaunchedEffect(pending) { model.navigate(Section.Settings) }
    }
}

@Composable
private fun BrowseScreen(model: LibraryModel, modifier: Modifier, play: (LibraryEntry) -> Unit) {
    val section = model.section
    val home = section == Section.Home
    var showSearch by rememberSaveable { mutableStateOf(false) }
    var searchText by rememberSaveable { mutableStateOf("") }
    var sortMenu by remember { mutableStateOf(false) }
    LaunchedEffect(model.search) { if (model.search != searchText) searchText = model.search }
    val state = rememberLazyListState()
    BoxWithConstraints(modifier.fillMaxHeight()) {
        val columns = when {
            maxWidth >= 950.dp -> 4
            maxWidth >= 620.dp -> 3
            maxWidth >= 480.dp -> 2
            else -> 1
        }
        LazyColumn(state = state, modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = if (maxWidth > 520.dp) 28.dp else 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (home) "VenusStream" else section.label, modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                    if (section in setOf(Section.Home, Section.Folders)) IconButton(onClick = { showSearch = !showSearch }) {
                        Icon(Icons.Default.Search, "搜索")
                    }
                    IconButton(onClick = model::refresh) { Icon(Icons.Default.Refresh, "刷新") }
                    IconControl(ControlIcons.Download, "下载队列", { model.downloadsOpen = true })
                }
                if (showSearch && section in setOf(Section.Home, Section.Folders)) {
                    OutlinedTextField(searchText, { searchText = it }, label = { Text("搜索媒体库") },
                        trailingIcon = { IconControl(Icons.Default.Search, "提交搜索", { model.search(searchText) }) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { model.search(searchText) }),
                        modifier = Modifier.fillMaxWidth().widthIn(max = 540.dp), singleLine = true)
                }
                if (section == Section.History) {
                    Row {
                        IconControl(Icons.Default.FavoriteBorder, "收藏", { model.navigate(Section.Favorites) },
                            tint = if (section == Section.Favorites) Amber else Muted)
                        IconControl(ControlIcons.History, "历史", { model.navigate(Section.History) },
                            tint = if (section == Section.History) Amber else Muted)
                    }
                }
            }
            if (home && model.continuing.isNotEmpty()) {
                item {
                    Text("继续播放", style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp, bottom = 12.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(model.continuing, key = { it.id }) { entry ->
                            EntryItem(model, entry, Modifier.width(218.dp), true, play)
                        }
                    }
                }
            }
            if (home && model.reading.isNotEmpty()) {
                item {
                    Text("继续阅读", style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp, bottom = 12.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(model.reading, key = { it.id }) { entry ->
                            EntryItem(model, entry, Modifier.width(218.dp), true, play)
                        }
                    }
                }
            }
            if (section in setOf(Section.Home, Section.Folders)) {
                item {
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(when {
                            model.search.isNotBlank() -> "搜索结果"
                            home -> "文件夹"
                            else -> model.folder.name
                        }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Box {
                            IconControl(ControlIcons.Sort, "排序 · ${model.sort.label}", { sortMenu = true })
                            DropdownMenu(sortMenu, { sortMenu = false }) {
                                browseSorts.forEach { sort -> DropdownMenuItem(text = { Text(sort.label) },
                                    trailingIcon = { if (sort == model.sort) Icon(Icons.Default.Check, null, tint = Amber) },
                                    onClick = { sortMenu = false; model.sortBy(sort) }) }
                            }
                        }
                    }
                    if (model.trail.size > 1 && model.search.isEmpty()) {
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            model.trail.forEach { folder -> TextButton({ model.openFolder(folder) }) { Text(folder.name) } }
                        }
                    }
                }
            }
            if (model.error.isNotBlank()) item {
                Text(model.error, color = MaterialTheme.colorScheme.error)
                IconControl(Icons.Default.Refresh, "重试", model::refresh)
            }
            if (model.entries.isEmpty() && !model.loading && model.error.isBlank()) {
                item { Text(if (model.search.isBlank()) "这里还没有媒体" else "没有找到匹配的媒体",
                    color = Muted, modifier = Modifier.padding(vertical = 24.dp)) }
            }
            items(model.entries.chunked(columns)) { rows ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    rows.forEach { item -> EntryItem(model, item, Modifier.weight(1f), columns > 1, play) }
                    repeat(columns - rows.size) { Spacer(Modifier.weight(1f)) }
                }
            }
            if (model.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 14.dp)) }
            if (model.hasMore) item { IconControl(ControlIcons.More, "加载更多", model::nextPage, enabled = !model.loading) }
        }
    }
}

@Composable
private fun EntryItem(model: LibraryModel, item: LibraryEntry, modifier: Modifier, tile: Boolean, play: (LibraryEntry) -> Unit) {
    val chosen = item.id in model.selection || model.selected?.id == item.id
    val shape = RoundedCornerShape(14.dp)
    val base = modifier.clip(shape).background(if (chosen) Color(0xFF283342) else SurfaceRaised)
        .border(1.dp, if (chosen) Amber.copy(alpha = .7f) else Hairline.copy(alpha = .45f), shape)
        .combinedClickable(onClick = { model.open(item, play) },
            onLongClickLabel = "文件操作",
            onLongClick = if (item.kind == "folder") null else ({ model.hold(item) }))
    if (tile && item.kind in setOf("video", "image", "archive")) {
        Column(base) {
            Artwork(model, item, Modifier.fillMaxWidth().aspectRatio(1.85f))
            Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                EntryLabel(item, Modifier.weight(1f).padding(vertical = 9.dp))
                EntryActionButton(model, item)
            }
        }
    } else {
        Row(base.padding(10.dp).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            Artwork(model, item, Modifier.size(62.dp, 42.dp).clip(RoundedCornerShape(7.dp)))
            Spacer(Modifier.width(10.dp))
            EntryLabel(item, Modifier.weight(1f))
            EntryActionButton(model, item)
        }
    }
}

@Composable
internal fun EntryLabel(item: LibraryEntry, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(item.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val summary = when {
            !item.available -> "媒体已移除"
            item.kind == "folder" -> ""
            item.position > 0 -> clock(item.position)
            else -> item.format.uppercase()
        }
        if (summary.isNotBlank()) Text(summary, color = Muted, style = MaterialTheme.typography.bodySmall)
        if (item.position > 0 && item.duration > 0) {
            LinearProgressIndicator(progress = { (item.position.toFloat() / item.duration).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(2.dp), color = Amber, trackColor = Hairline,
                drawStopIndicator = {})
        }
    }
}

@Composable
internal fun Artwork(model: LibraryModel, item: LibraryEntry, modifier: Modifier = Modifier) {
    val bitmap by produceState<android.graphics.Bitmap?>(null, item.id, model.api) {
        value = if (item.kind in setOf("video", "image", "archive")) model.cover(item.id, item.readable) else null
    }
    Box(modifier.background(Color(0xFF252D3A)), contentAlignment = Alignment.Center) {
        val cover = bitmap
        if (cover != null) Image(cover.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(when (item.kind) {
            "folder" -> ControlIcons.Folder
            "audio" -> ControlIcons.Music
            "image" -> ControlIcons.ImageFile
            "archive" -> ControlIcons.ArchiveFile
            "text" -> ControlIcons.TextFile
            else -> ControlIcons.Video
        }, null, tint = if (item.kind == "folder") Amber else Muted)
    }
}

@Composable
private fun DetailScreen(model: LibraryModel, item: LibraryEntry, play: (LibraryEntry) -> Unit,
                         download: () -> Unit, modifier: Modifier) {
    Column(modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        IconButton({ model.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
        if (item.kind == "video") Artwork(model, item, Modifier.fillMaxWidth().aspectRatio(1.78f).clip(RoundedCornerShape(16.dp)))
        Text(item.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Text(listOf(item.format.uppercase(), if (item.duration > 0) clock(item.duration) else "")
            .filter(String::isNotBlank).joinToString(" · "), color = Muted)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            FilledIconButton({ play(item) }, modifier = Modifier.size(56.dp), enabled = item.available) {
                Icon(Icons.Default.PlayArrow, if (item.position > 0) "继续播放" else "播放", Modifier.size(28.dp))
            }
            OutlinedIconButton({ model.favorite(item) }, modifier = Modifier.size(48.dp)) {
                Icon(if (item.favorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                    if (item.favorite) "取消收藏" else "收藏", tint = if (item.favorite) Amber else Muted)
            }
            IconControl(ControlIcons.Download, "下载原文件", download, enabled = item.available)
            if (item.available && item.position > 0) Text(clock(item.position), color = Muted)
        }
        if (!item.available) Text("此文件已移除。", color = Muted)
    }
}

@Composable
private fun SettingsScreen(model: LibraryModel, modifier: Modifier, pending: String?, clear: () -> Unit,
                           changeDownloadLocation: () -> Unit, updates: AppUpdates) {
    val server = model.api?.binding?.server
    var address by remember(server) { mutableStateOf(server?.let { "${it.host}:${it.port}" }.orEmpty()) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    Column(modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("设置", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        OutlinedTextField(address, { address = it }, label = { Text("局域网地址和端口") },
            trailingIcon = { IconControl(Icons.Default.Check, "验证并保存地址", { model.updateAddress(address) },
                enabled = !model.pairing && address.isNotBlank()) },
            singleLine = true, modifier = Modifier.fillMaxWidth().widthIn(max = 480.dp))
        DownloadLocationSetting(model.downloadLocation, changeDownloadLocation)
        AppUpdateSetting(updates)
        if (model.notice.isNotBlank()) Text(model.notice, color = Muted)
        IconControl(ControlIcons.Exit, "移除本机绑定", { confirm = true })
        if (pending != null) {
            Text("要用新链接绑定另一台服务器吗？", color = Muted)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ clear(); model.pair(pending) }, enabled = !model.pairing) { Text("使用新链接") }
                TextButton(clear) { Text("取消") }
            }
        }
        if (model.error.isNotBlank()) Text(model.error, color = MaterialTheme.colorScheme.error)
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text("移除本机绑定？") },
        text = { Text("再次连接时需扫码。") },
        confirmButton = { TextButton({ confirm = false; model.forget() }) { Text("移除绑定") } },
        dismissButton = { TextButton({ confirm = false }) { Text("取消") } })
}

@Composable
private fun MiniAudio(player: NowPlaying, open: () -> Unit, stop: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(SurfaceRaised).heightIn(min = 60.dp).padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable(onClick = open).padding(vertical = 8.dp)) {
            Text(player.entry.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(clock(player.position), style = MaterialTheme.typography.bodySmall, color = Muted)
        }
        IconControl(if (player.playing) ControlIcons.Pause else Icons.Default.PlayArrow,
            if (player.playing) "暂停" else "播放", player::toggle)
        IconControl(ControlIcons.Stop, "停止音频", stop)
    }
}

internal fun clock(time: Long): String {
    val seconds = time.coerceAtLeast(0) / 1000
    val prefix = if (seconds >= 3600) "${seconds / 3600}:" else ""
    return prefix + (seconds / 60 % 60).toString().padStart(2, '0') + ":" + (seconds % 60).toString().padStart(2, '0')
}
