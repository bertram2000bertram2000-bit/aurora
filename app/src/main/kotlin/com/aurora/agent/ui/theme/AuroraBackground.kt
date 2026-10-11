package com.aurora.agent.ui.theme

import android.graphics.RuntimeShader
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.flow.first
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ShaderBrush

/**
 * Flowing, glowing mesh-gradient background drawn with an AGSL fragment shader (Android 13+).
 * The app's minSdk is 33, so there is no fallback path.
 * Light on purpose: 20 fps at a quarter of the resolution, and paused entirely while the AI streams.
 */
private const val SHADER_SRC = """
uniform float2 resolution;
uniform float time;
uniform float intensity;

half4 main(float2 fragCoord) {
    float2 uv = fragCoord / resolution;
    float aspect = resolution.x / resolution.y;
    float2 p = (uv - 0.5) * float2(aspect, 1.0) * 2.2;
    float t = time * 0.18;

    // Domain warping gives the liquid, folding look.
    float2 q = p;
    for (int i = 1; i < 4; i++) {
        float fi = float(i);
        q += (0.55 / fi) * float2(
            sin(fi * q.y * 1.7 + t * 1.3 + fi),
            cos(fi * q.x * 1.5 - t * 1.1 + 2.0 * fi)
        );
    }

    float a = 0.5 + 0.5 * sin(q.x * 1.3 + t);
    float b = 0.5 + 0.5 * sin(q.y * 1.6 - t * 1.2 + 1.7);
    float c = 0.5 + 0.5 * sin((q.x + q.y) * 1.1 + t * 0.7 + 3.4);

    float3 deep    = float3(0.030, 0.016, 0.075);
    float3 violet  = float3(0.36, 0.17, 0.95);
    float3 magenta = float3(1.00, 0.16, 0.60);
    float3 cyan    = float3(0.10, 0.78, 0.95);
    float3 peach   = float3(1.00, 0.52, 0.32);

    float3 col = deep;
    col = mix(col, violet, smoothstep(0.25, 0.95, a) * 0.85);
    col = mix(col, magenta, smoothstep(0.35, 1.0, b) * smoothstep(0.2, 0.9, c) * 0.9);
    col = mix(col, cyan, smoothstep(0.65, 1.0, c * (1.0 - a * 0.5)) * 0.55);
    float warm = smoothstep(0.7, 1.0, (a + b) * 0.5);
    col += peach * warm * warm * warm * 0.45;

    // Two soft glows drifting around.
    float2 m1 = float2(sin(t * 1.1) * 0.6 * aspect, cos(t * 0.9) * 0.9);
    float2 m2 = float2(cos(t * 0.8 + 2.0) * 0.7 * aspect, sin(t * 1.3 + 1.0) * 0.8);
    col += magenta * (0.10 / (0.25 + dot(p - m1, p - m1))) * 0.35;
    col += cyan * (0.08 / (0.25 + dot(p - m2, p - m2))) * 0.30;

    // Darken for legibility, add a vignette, dither to hide banding.
    float vig = smoothstep(1.7, 0.2, length(uv - 0.5) * 1.7);
    col *= intensity * (0.45 + 0.55 * vig);
    float grain = fract(sin(dot(fragCoord, float2(12.9898, 78.233))) * 43758.5453);
    col += (grain - 0.5) * 0.012;

    return half4(half3(col), 1.0);
}
"""

/**
 * Lets heavy content (a running artifact, a game) pause the animated background so the GPU is
 * free for it. Each holder adds one; the animation resumes when all are released.
 */
object Backdrop {
    var holds by mutableIntStateOf(0)
}

/** Freezes the animated background while [active]; the picture stays, only the frames stop. */
@Composable
fun PauseBackdropWhile(active: Boolean) {
    androidx.compose.runtime.DisposableEffect(active) {
        if (active) Backdrop.holds++
        onDispose { if (active) Backdrop.holds-- }
    }
}

@Composable
fun AuroraBackground(modifier: Modifier = Modifier, intensity: Float = 0.62f) {
    val shader = remember { RuntimeShader(SHADER_SRC) }
    val brush = remember(shader) { ShaderBrush(shader) }
    var time by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(Unit) {
        var last = -1L
        var elapsed = 0L
        while (true) {
            if (Backdrop.holds > 0) {
                // Paused: no frames requested at all until the holders let go.
                snapshotFlow { Backdrop.holds }.first { it == 0 }
                last = -1L
            }
            androidx.compose.runtime.withFrameNanos { now ->
                if (last < 0) last = now
                val dt = now - last
                if (dt >= FRAME_INTERVAL_NS) {
                    elapsed += minOf(dt, 100_000_000L)
                    last = now
                    time = elapsed / 1_000_000_000f
                }
            }
            // Sleep until the next of the 20 frames a second instead of waking on every display refresh (60 or 120 Hz).
            kotlinx.coroutines.delay(FRAME_INTERVAL_NS / 1_000_000L - 8)
        }
    }

    // The gradient is soft, so it's rendered at a quarter of the screen resolution into its own layer
    // and scaled up: about a sixteenth of the GPU work for the same look.
    BoxWithConstraints(modifier.fillMaxSize()) {
        val w = maxWidth / SCALE
        val h = maxHeight / SCALE
        Canvas(
            Modifier
                .size(w, h)
                .graphicsLayer {
                    scaleX = SCALE
                    scaleY = SCALE
                    transformOrigin = TransformOrigin(0f, 0f)
                    compositingStrategy = CompositingStrategy.Offscreen
                },
        ) {
            shader.setFloatUniform("resolution", size.width, size.height)
            shader.setFloatUniform("time", time)
            shader.setFloatUniform("intensity", intensity)
            drawRect(brush)
        }
    }
}

private const val SCALE = 4f

private const val FRAME_INTERVAL_NS = 50_000_000L
