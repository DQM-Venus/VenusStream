package com.venus.stream.companion

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun FavoritesScreen(model: LibraryModel, modifier: Modifier, play: (LibraryEntry) -> Unit) {
    val category = model.favoriteCategory
    val scroll = rememberLazyGridState()
    BoxWithConstraints(modifier.fillMaxHeight()) {
        val tablet = maxWidth >= 600.dp
        val edge = if (tablet) 28.dp else 18.dp
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(start = edge, top = 13.dp, end = edge),
                verticalAlignment = Alignment.CenterVertically) {
                Text("收藏", Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold)
                IconControl(ControlIcons.History, "播放历史", { model.navigate(Section.History) }, tint = Muted)
                IconControl(Icons.Default.Refresh, "刷新收藏", model::refresh, tint = Muted)
                IconControl(ControlIcons.Download, "下载队列", { model.downloadsOpen = true })
            }
            Row(Modifier.padding(horizontal = edge).widthIn(max = 480.dp).fillMaxWidth().selectableGroup()) {
                FavoriteCategory.entries.forEach { tab ->
                    val selected = category == tab
                    Column(Modifier.weight(1f).heightIn(min = 48.dp)
                        .selectable(selected, role = Role.Tab, onClick = { model.filterFavorites(tab) }),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.heightIn(min = 44.dp).padding(horizontal = 1.dp), contentAlignment = Alignment.Center) {
                            Text(tab.label, color = if (selected) Amber else Muted,
                                style = MaterialTheme.typography.labelLarge)
                        }
                        Box(Modifier.width(22.dp).height(2.dp)
                            .background(if (selected) Amber else Color.Transparent, RoundedCornerShape(1.dp)))
                    }
                }
            }
            HorizontalDivider(Modifier.padding(horizontal = edge), color = Hairline)
            LazyVerticalGrid(columns = if (tablet) GridCells.Adaptive(174.dp) else GridCells.Fixed(1), state = scroll,
                modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(edge, 13.dp, edge, 20.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (model.error.isNotBlank()) item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(model.error, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                        IconControl(Icons.Default.Refresh, "重试", model::refresh)
                    }
                }
                if (model.entries.isEmpty() && !model.loading && !model.classifyingFavorites && model.error.isBlank()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(category.empty, Modifier.padding(vertical = 20.dp), color = Muted)
                    }
                }
                items(model.entries, key = { it.id }) { entry ->
                    FavoriteCard(model, entry, tablet, play)
                }
                if (model.loading || model.classifyingFavorites) item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (model.classifyingFavorites) Text("正在识别漫画包", color = Muted,
                            style = MaterialTheme.typography.bodySmall)
                        LinearProgressIndicator(Modifier.fillMaxWidth(), color = Amber, trackColor = Hairline)
                    }
                }
                if (model.hasMore) item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        IconControl(ControlIcons.More, "加载更多", model::nextPage, enabled = !model.loading)
                    }
                }
            }
        }
    }
}

@Composable
private fun FavoriteCard(model: LibraryModel, entry: LibraryEntry, tablet: Boolean, play: (LibraryEntry) -> Unit) {
    val style = entry.favoriteCategory.ifBlank {
        when (entry.kind) {
            "video", "audio" -> entry.kind
            else -> when (entry.format) {
                "cbz" -> "comic"
                "txt" -> "novel"
                else -> "other"
            }
        }
    }
    val shape = RoundedCornerShape(14.dp)
    val open = Modifier.fillMaxWidth().clip(shape).combinedClickable(
        onClick = { model.open(entry, play) }, onLongClickLabel = "文件操作",
        onLongClick = { model.hold(entry) })
    Surface(open, shape = shape, color = if (entry.id in model.selection) Color(0xFF283342) else SurfaceRaised) {
        if (tablet) {
            Column {
                FavoriteArtwork(model, entry, style, Modifier.fillMaxWidth().height(126.dp).padding(10.dp), true)
                Row(Modifier.fillMaxWidth().heightIn(min = 66.dp).padding(start = 12.dp, end = 3.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    EntryLabel(entry, Modifier.weight(1f).padding(vertical = 8.dp))
                    EntryActionButton(model, entry)
                }
            }
        } else {
            Row(Modifier.padding(start = 8.dp, end = 3.dp).heightIn(min = 88.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                FavoriteArtwork(model, entry, style, Modifier.width(88.dp).height(80.dp), false)
                EntryLabel(entry, Modifier.weight(1f).padding(vertical = 10.dp))
                EntryActionButton(model, entry)
            }
        }
    }
}

@Composable
private fun FavoriteArtwork(model: LibraryModel, entry: LibraryEntry, style: String, modifier: Modifier, tablet: Boolean) {
    Box(modifier, contentAlignment = Alignment.Center) {
        when (style) {
            "comic", "novel" -> FavoriteBook(model, entry, style == "comic", tablet)
            "audio" -> FavoriteDisc(Modifier.size(if (tablet) 94.dp else 62.dp))
            "video" -> Artwork(model, entry, Modifier.widthIn(max = 184.dp).fillMaxWidth().aspectRatio(1.78f)
                .clip(RoundedCornerShape(8.dp)))
            else -> Artwork(model, entry, Modifier.size(if (tablet) 84.dp else 62.dp)
                .clip(RoundedCornerShape(8.dp)))
        }
    }
}

@Composable
private fun FavoriteBook(model: LibraryModel, entry: LibraryEntry, comic: Boolean, tablet: Boolean) {
    val cover by produceState<Bitmap?>(null, entry.id, model.api, comic, entry.available) {
        value = if (comic && entry.available) model.cover(entry.id, true) else null
    }
    val front = if (comic) Color(0xFF58404B) else Color(0xFF344943)
    val spine = if (comic) Color(0xFFBE8E8A) else Color(0xFF83A79A)
    Box(Modifier.size(if (tablet) 78.dp else 52.dp, if (tablet) 105.dp else 68.dp)) {
        Canvas(Modifier.fillMaxSize()) {
            val edge = 4.dp.toPx()
            val corner = CornerRadius(5.dp.toPx())
            drawRoundRect(Color(0xFFBFB9AF), topLeft = Offset(edge, edge),
                size = Size(size.width - edge, size.height - edge), cornerRadius = corner)
            drawRoundRect(front, size = Size(size.width - edge, size.height - edge), cornerRadius = corner)
        }
        Box(Modifier.fillMaxSize().padding(start = 5.dp, end = 4.dp, bottom = 4.dp)
            .clip(RoundedCornerShape(topEnd = 5.dp, bottomEnd = 5.dp)), contentAlignment = Alignment.Center) {
            cover?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                ?: Icon(ControlIcons.Book, null, Modifier.size(if (tablet) 30.dp else 21.dp), tint = Color(0xFFECE8E4))
        }
        Box(Modifier.padding(bottom = 4.dp).width(5.dp).fillMaxHeight()
            .background(spine, RoundedCornerShape(topStart = 5.dp, bottomStart = 5.dp)))
    }
}

@Composable
private fun FavoriteDisc(modifier: Modifier) {
    Canvas(modifier) {
        val radius = size.minDimension / 2f
        drawCircle(Color(0xFF11161E), radius)
        drawCircle(Color(0xFF465160), radius - .75.dp.toPx(), style = Stroke(1.dp.toPx()))
        for (ring in listOf(.91f, .83f, .75f, .67f, .59f)) {
            drawCircle(Color(0xFF343E4C), radius * ring, style = Stroke(.7.dp.toPx()))
        }
        drawArc(Color(0xFF6B7786), 215f, 72f, false, Offset(radius * .14f, radius * .14f),
            Size(radius * 1.72f, radius * 1.72f), style = Stroke(.85.dp.toPx()))
        drawCircle(Color(0xFFB18A66), radius * .35f)
        drawCircle(Color(0xFF292B31), radius * .10f)
    }
}
