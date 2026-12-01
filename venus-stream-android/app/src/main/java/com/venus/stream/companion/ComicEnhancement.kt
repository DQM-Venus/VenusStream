package com.venus.stream.companion

import android.content.SharedPreferences
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.core.content.edit

internal const val MAX_COMIC_CONTRAST = 20
internal const val MAX_COMIC_SHARPEN = 100

internal data class ComicEnhancement(val enabled: Boolean = false, val contrast: Int = 8, val sharpen: Int = 15)

internal fun SharedPreferences.comicEnhancement(bookId: String): ComicEnhancement = ComicEnhancement(
    enabled = getBoolean("$bookId:enhancement", false),
    contrast = getInt("$bookId:contrast", 8).coerceIn(0, MAX_COMIC_CONTRAST),
    sharpen = getInt("$bookId:sharpen", 15).coerceIn(0, MAX_COMIC_SHARPEN),
)

internal fun SharedPreferences.saveComicEnhancement(bookId: String, settings: ComicEnhancement) = edit {
    putBoolean("$bookId:enhancement", settings.enabled)
    putInt("$bookId:contrast", settings.contrast)
    putInt("$bookId:sharpen", settings.sharpen)
}

internal fun comicContrast(value: Int): ColorMatrixColorFilter? {
    if (value == 0) return null
    val gain = 1f + value / 100f
    val offset = 127.5f * (1f - gain)
    return ColorMatrixColorFilter(floatArrayOf(
        gain, 0f, 0f, 0f, offset,
        0f, gain, 0f, 0f, offset,
        0f, 0f, gain, 0f, offset,
        0f, 0f, 0f, 1f, 0f,
    ))
}

@Composable
internal fun comicSharpen(value: Int): Modifier {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return Modifier
    return runtimeSharpen(value)
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun runtimeSharpen(value: Int): Modifier {
    if (value == 0) return Modifier
    val shader = remember { RuntimeShader(SHARPEN_SHADER) }
    val radius = (LocalDensity.current.density * .72f).coerceIn(1.25f, 2.5f)
    val effect = remember(value, radius) {
        val program = shader
        program.setFloatUniform("strength", value / 100f * 1.65f)
        program.setFloatUniform("radius", radius)
        RenderEffect.createRuntimeShaderEffect(program, "page").asComposeRenderEffect()
    }
    return Modifier.graphicsLayer { renderEffect = effect }
}

// 在阅读视口合成后增强亮度细节，让分块交界共用同一组邻域像素。
private const val SHARPEN_SHADER = """
    uniform shader page;
    uniform float strength;
    uniform float radius;

    half luma(half3 color) {
        return dot(color, half3(0.2126, 0.7152, 0.0722));
    }

    half4 main(float2 position) {
        half4 center = page.eval(position);
        if (center.a < 0.99) return center;
        half4 left = page.eval(position - float2(radius, 0.0));
        half4 right = page.eval(position + float2(radius, 0.0));
        half4 top = page.eval(position - float2(0.0, radius));
        half4 bottom = page.eval(position + float2(0.0, radius));
        if (min(min(left.a, right.a), min(top.a, bottom.a)) < 0.99) return center;

        half mid = luma(center.rgb);
        half horizontalLow = min(luma(left.rgb), luma(right.rgb));
        half verticalLow = min(luma(top.rgb), luma(bottom.rgb));
        half horizontalHigh = max(luma(left.rgb), luma(right.rgb));
        half verticalHigh = max(luma(top.rgb), luma(bottom.rgb));
        half range = max(mid, max(horizontalHigh, verticalHigh)) - min(mid, min(horizontalLow, verticalLow));
        half average = (horizontalLow + horizontalHigh + verticalLow + verticalHigh) * 0.25;
        half edgeGain = 1.0 - 0.55 * smoothstep(0.25, 0.9, range);
        half detail = (mid - average) * half(strength) * edgeGain;
        half limit = min(0.115, range * 0.35);
        return half4(clamp(center.rgb + clamp(detail, -limit, limit), 0.0, center.a), center.a);
    }
"""
