package com.venus.stream.companion

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun ComicEnhancementPanel(settings: ComicEnhancement, comparing: Boolean, sharpenUnavailable: String?,
                                   horizontal: Boolean, onChange: (ComicEnhancement) -> Unit, onSave: () -> Unit,
                                   onCompare: (Boolean) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.large, color = SurfaceRaised, contentColor = Color.White,
        border = BorderStroke(1.dp, Hairline)) {
        Column(Modifier.padding(start = 16.dp, top = 4.dp, end = 8.dp, bottom = if (settings.enabled) 8.dp else 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("画面增强", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (settings.enabled && (settings.contrast > 0 || (sharpenUnavailable == null && settings.sharpen > 0))) {
                    CompareComicPicture(comparing, onCompare)
                }
                Switch(checked = settings.enabled, onCheckedChange = { onChange(settings.copy(enabled = it)) },
                    modifier = Modifier.semantics { contentDescription = "画面增强" })
                IconControl(Icons.Default.Close, "关闭画面增强面板", onClose)
            }
            if (settings.enabled) {
                val contrast: @Composable (Modifier) -> Unit = { control ->
                    ComicEnhancementSlider("对比度", settings.contrast, MAX_COMIC_CONTRAST, onSave, control) {
                        onChange(settings.copy(contrast = it))
                    }
                }
                val sharpen: @Composable (Modifier) -> Unit = { control ->
                    if (sharpenUnavailable == null) {
                        ComicEnhancementSlider("锐化", settings.sharpen, MAX_COMIC_SHARPEN, onSave, control) {
                            onChange(settings.copy(sharpen = it))
                        }
                    } else {
                        Text("锐化 · $sharpenUnavailable", control.padding(vertical = 6.dp), color = Muted,
                            style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (horizontal) {
                    Row(Modifier.padding(end = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        contrast(Modifier.weight(1f))
                        sharpen(Modifier.weight(1f))
                    }
                } else {
                    val control = Modifier.fillMaxWidth().padding(end = 8.dp)
                    contrast(control)
                    sharpen(control)
                }
            }
        }
    }
}

@Composable
private fun ComicEnhancementSlider(label: String, value: Int, max: Int, onSave: () -> Unit, modifier: Modifier,
                                  onChange: (Int) -> Unit) {
    Column(modifier) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Text("$value%", color = Amber, style = MaterialTheme.typography.labelMedium)
        }
        Slider(value = value.toFloat(), onValueChange = { onChange(it.roundToInt()) },
            onValueChangeFinished = onSave, valueRange = 0f..max.toFloat(),
            colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label })
    }
}

@Composable
private fun CompareComicPicture(comparing: Boolean, onCompare: (Boolean) -> Unit) {
    val latestCompare by rememberUpdatedState(onCompare)
    Box(Modifier.widthIn(min = 72.dp).heightIn(min = 48.dp).onKeyEvent { event ->
        if (event.key != Key.Enter && event.key != Key.DirectionCenter && event.key != Key.Spacebar) false
        else {
            onCompare(event.type == KeyEventType.KeyDown)
            true
        }
    }.focusable().semantics {
        role = Role.Button
        onClick(label = if (comparing) "显示增强效果" else "显示增强前的画面") {
            onCompare(!comparing)
            true
        }
    }.pointerInput(Unit) {
        detectTapGestures(onPress = {
            latestCompare(true)
            try {
                tryAwaitRelease()
            } finally {
                latestCompare(false)
            }
        })
    }.padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
        Text(if (comparing) "增强前" else "按住对比", color = Amber, style = MaterialTheme.typography.labelLarge)
    }
}
