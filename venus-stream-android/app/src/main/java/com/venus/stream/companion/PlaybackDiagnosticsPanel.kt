package com.venus.stream.companion

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

@Composable
internal fun PlaybackDiagnosticsPanel(now: NowPlaying, diagnostics: PlaybackDiagnostics, back: () -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var notice by rememberSaveable { mutableStateOf("") }
    var exportFailed by rememberSaveable { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val report = pending
        pending = null
        if (uri != null && report != null) {
            scope.launch {
                exporting = true
                try {
                    withContext(Dispatchers.IO) {
                        val stream = resolver.openOutputStream(uri) ?: throw IOException("无法打开输出文件。")
                        stream.bufferedWriter(Charsets.UTF_8).use { it.write(report) }
                    }
                    exportFailed = false
                    notice = "诊断记录已保存"
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    exportFailed = true
                    notice = "保存失败，请换一个位置重试。"
                } finally {
                    exporting = false
                }
            }
        }
    }
    Column(Modifier.fillMaxWidth().heightIn(max = 560.dp).padding(horizontal = 24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回播放设置") }
            Text("播放诊断", style = MaterialTheme.typography.headlineSmall)
        }
        LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(vertical = 4.dp)) {
            item {
                DiagnosticRow("播放方式", "${now.quality.label} · ${now.deliveryLabel}")
                DiagnosticRow("解码器", now.decoderDescription)
                DiagnosticRow("首帧", if (now.firstFrameMs >= 0) "${now.firstFrameMs} 毫秒" else "尚未出画")
                DiagnosticRow("缓冲", "${now.stalls} 次 · ${milliseconds(diagnostics.totalBufferMs())}")
                DiagnosticRow("累计掉帧", "${now.droppedFrames} 帧")
                DiagnosticRow("缓冲余量", milliseconds(now.bufferAhead))
                DiagnosticRow("接收速率", diagnostics.receiveRate.rateLabel("暂无数据传输"))
            }
            item {
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = Hairline)
                DiagnosticRow("片源", diagnostics.source.label)
                DiagnosticRow("片源码率", diagnostics.source.bitrate.rateLabel("未知"))
                DiagnosticRow("解码输入", diagnostics.input.label)
                DiagnosticRow("屏幕刷新率", diagnostics.screen.refreshLabel)
                DiagnosticRow("屏幕 HDR 能力", diagnostics.screen.hdrLabel)
                DiagnosticRow("系统 HDR 转换", diagnostics.screen.outputLabel)
            }
        }
        HorizontalDivider(color = Hairline)
        val message = notice.ifEmpty {
            diagnostics.markedAt?.let { "已标记 ${clock(it)}" }.orEmpty()
        }
        if (message.isNotBlank()) {
            Text(message, Modifier.padding(top = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall,
                color = if (exportFailed) MaterialTheme.colorScheme.error else Muted)
        }
        Row(Modifier.fillMaxWidth().padding(top = 5.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
            TextButton({
                notice = ""
                exportFailed = false
                diagnostics.mark(now.position, now.bufferAhead, now.droppedFrames)
            }) { Text("标记卡顿") }
            OutlinedButton({
                notice = ""
                pending = diagnostics.report(now)
                try {
                    export.launch("VenusStream-播放诊断.txt")
                } catch (_: ActivityNotFoundException) {
                    pending = null
                    exportFailed = true
                    notice = "找不到系统文件选择器。"
                }
            }, enabled = !exporting && pending == null) {
                Text(if (exporting) "正在保存" else "导出记录")
            }
        }
    }
}

@Composable
private fun DiagnosticRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(label, Modifier.weight(0.36f), color = Muted, style = MaterialTheme.typography.bodyMedium)
        Text(value, Modifier.weight(0.64f), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
    }
}
