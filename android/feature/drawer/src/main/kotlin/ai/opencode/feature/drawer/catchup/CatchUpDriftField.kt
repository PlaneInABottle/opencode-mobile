package ai.opencode.feature.drawer.catchup

import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.ui.OpenCodeTheme
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.os.Build
import android.view.accessibility.AccessibilityManager
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The calm dot-matrix Drift field behind the Catch Up stack that blooms as the last card goes, an
 * AGSL shader on API 33+ with a Canvas fallback. Reduce Motion holds one still frame; the field
 * pauses while the screen isn't resumed. Draw it edge to edge: the stage centre comes from the
 * system-bar and cutout insets plus the header and footer.
 */
@Composable
fun CatchUpDriftFieldView(isFinished: Boolean, modifier: Modifier = Modifier) {
    val isStill = rememberReduceMotion() || rememberTouchExplorationEnabled()
    val isDark = OpenCodeTheme.colors.isDark
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isPaused = !lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val density = LocalDensity.current
    val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val safeTop = insets.getTop(density)
    val safeBottom = insets.getBottom(density)

    val renderer = remember { CatchUpDriftRenderer() }
    var finishStart by remember { mutableStateOf<Double?>(null) }
    val now = remember { mutableDoubleStateOf(CatchUpDriftRenderer.clock()) }

    LaunchedEffect(isFinished) {
        finishStart = if (isFinished) CatchUpDriftRenderer.clock() else null
    }
    LaunchedEffect(isStill, isPaused) {
        if (isStill || isPaused) return@LaunchedEffect
        // A slow drift: 30 frames a second look the same as 60, so the field redraws only every
        // other frame or so (a little early, so 60 Hz lands on every second).
        val frameSeconds = 1.0 / CatchUpDriftRenderer.FRAMES_PER_SECOND
        while (true) {
            withFrameNanos { frameNanos ->
                val time = frameNanos / 1e9
                if (time - now.doubleValue >= frameSeconds - FRAME_SLACK_SECONDS) now.doubleValue = time
            }
        }
    }

    Canvas(modifier.clearAndSetSemantics {}) {
        renderer.draw(
            this,
            widthPx = size.width,
            heightPx = size.height,
            scale = density.density,
            now = now.doubleValue,
            finishStart = finishStart,
            isFinished = isFinished,
            isStill = isStill,
            isDark = isDark,
            safeTopPx = safeTop.toFloat(),
            safeBottomPx = safeBottom.toFloat(),
        )
    }
}

private const val FRAME_SLACK_SECONDS = 0.002


@Composable
internal fun rememberTouchExplorationEnabled(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(AccessibilityManager::class.java) }
    var enabled by remember(manager) { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
    DisposableEffect(manager) {
        if (manager == null) return@DisposableEffect onDispose {}
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled = it }
        enabled = manager.isTouchExplorationEnabled
        manager.addTouchExplorationStateChangeListener(listener)
        onDispose { manager.removeTouchExplorationStateChangeListener(listener) }
    }
    return enabled
}
/** Owns the shader and its uniforms. */
internal class CatchUpDriftRenderer {
    private val shader: CatchUpDriftShader? = if (Build.VERSION.SDK_INT >= 33) {
        try { CatchUpDriftGpu() } catch (_: Throwable) { null }
    } else {
        null
    }
    private val fallback = CatchUpDriftFallback()
    private val startTime = clock()

    fun draw(
        scope: DrawScope,
        widthPx: Float,
        heightPx: Float,
        scale: Float,
        now: Double,
        finishStart: Double?,
        isFinished: Boolean,
        isStill: Boolean,
        isDark: Boolean,
        safeTopPx: Float,
        safeBottomPx: Float,
    ) {
        if (widthPx < 1 || heightPx < 1 || scale <= 0) return
        val widthPt = widthPx / scale
        val heightPt = heightPx / scale
        val cols = floor(widthPt / PITCH_PT).toInt()
        val rows = floor(heightPt / PITCH_PT).toInt()
        val originXPt = (widthPt - cols * PITCH_PT) * 0.5f
        val originYPt = (heightPt - rows * PITCH_PT) * 0.5f

        val time = if (isStill) STILL_TIME else max(0.0, now - startTime).toFloat()
        val level: Float
        val swell: Float
        val finishTime: Float
        if (isFinished) {
            if (isStill) {
                level = FINISH_LEVEL
                swell = 0.65f
                finishTime = 0.6f
            } else {
                val tf = max(0.0, now - (finishStart ?: now)).toFloat()
                val k = min(1f, tf / 0.65f)
                val smooth = k * k * (3 - 2 * k)
                level = STACK_LEVEL + (FINISH_LEVEL - STACK_LEVEL) * smooth
                swell = min(1f, tf / 0.55f)
                finishTime = tf
            }
        } else {
            level = STACK_LEVEL
            swell = 0f
            finishTime = -1f
        }

        val stageTop = safeTopPx / scale + CatchUpMetrics.headerHeight.value
        val stageBottom = heightPt - (safeBottomPx / scale + CatchUpMetrics.footerHeight.value)
        val centreX = widthPt * 0.5f
        val centreY = (stageTop + stageBottom) * 0.5f

        val frame = CatchUpDriftFrame(
            widthPx = widthPx,
            heightPx = heightPx,
            scale = scale,
            pitchPx = PITCH_PT * scale,
            cols = cols,
            rows = rows,
            originX = originXPt * scale,
            originY = originYPt * scale,
            time = time,
            level = level,
            swell = swell,
            finishTime = finishTime,
            centreX = centreX,
            centreY = centreY,
            isDark = isDark,
            isStill = isStill,
            palette = if (isDark) DARK else LIGHT,
        )
        val backend = shader
        if (backend != null) {
            backend.draw(scope, frame)
        } else {
            fallback.draw(scope, frame)
        }
    }

    companion object {
        /**
         * The field drifts over seconds, so it's drawn 30 times a second. Android draws it at the
         * screen's own density: a [RuntimeShader] brush has no cheaper lower-resolution target
         * short of an offscreen hardware renderer.
         */
        const val FRAMES_PER_SECOND = 30
        const val STACK_LEVEL = 0.28f
        const val FINISH_LEVEL = 0.56f
        const val STILL_TIME = 1.3f
        const val PITCH_PT = 3.5f

        /** The frame clock's base (`System.nanoTime`) in seconds. */
        fun clock(): Double = System.nanoTime() / 1e9

        /** Warm for you, cool for the agent (base, core). */
        val DARK = floatArrayOf(
            0.86f, 0.83f, 0.77f, 0.98f, 0.96f, 0.92f,
            0.70f, 0.75f, 0.84f, 0.92f, 0.95f, 1.0f,
        )
        val LIGHT = floatArrayOf(
            0.62f, 0.53f, 0.40f, 0.47f, 0.38f, 0.26f,
            0.40f, 0.47f, 0.58f, 0.24f, 0.31f, 0.43f,
        )

        /** `catchUpDriftFragment` (DotScopeShaders.metal), line for line in AGSL. */
        val SHADER = """
            uniform float4 grid;    // pitch (px), columns, rows, scale (px per pt)
            uniform float4 origin;  // first cell (px), view height (px), dark (0 or 1)
            uniform float4 look;    // time (s), level (0…1), swell (0…1), finish time (s, -1 before)
            uniform float4 centre;  // stage centre (pt.x, pt.y), title half-size (pt.w, pt.h)
            uniform float4 you;
            uniform float4 youCore;
            uniform float4 agent;
            uniform float4 agentCore;

            float driftHash(float2 p) {
              return fract(sin(dot(p, float2(127.1, 311.7))) * 43758.5453);
            }

            float driftNoise(float2 p) {
              float2 i = floor(p);
              float2 f = fract(p);
              float2 u = f * f * (3.0 - 2.0 * f);
              float a = driftHash(i);
              float b = driftHash(i + float2(1.0, 0.0));
              float c = driftHash(i + float2(0.0, 1.0));
              float d = driftHash(i + float2(1.0, 1.0));
              return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
            }

            float driftFbm(float2 p) {
              return 0.62 * driftNoise(p) + 0.38 * driftNoise(p * 2.03 + 7.1);
            }

            half4 main(float2 position) {
              float pitch = grid.x;
              float cols = grid.y;
              float rows = grid.z;
              float sc = grid.w;
              float2 g = (position - origin.xy) / pitch;
              float2 cell = floor(g);
              if (cell.x < 0.0 || cell.y < 0.0 || cell.x >= cols || cell.y >= rows) return half4(0.0);
              float2 ctr = origin.xy + (cell + 0.5) * pitch;
              float d = length(position - ctr);
              if (d > (look.w < 0.0 ? 0.36 : 0.52) * pitch + 0.5) return half4(0.0);
              bool dark = origin.w > 0.5;

              float2 pt = ctr / sc - centre.xy;
              float dist = length(pt);
              float t = look.x;
              float level = look.y;
              float swell = look.z;
              float tf = look.w;
              float breath = 0.5 + 0.5 * sin(6.2831853 * t / 3.8);

              // Offset from (0, 0) so the stage centre never sits in sin(0) = 0's trough.
              float2 q = pt / 105.0 + float2(3.7, 1.9);
              float2 w = float2(driftFbm(q + float2(0.0, t * 0.04)), driftFbm(q + float2(5.2, -t * 0.035)));
              float n = driftFbm(q + 1.4 * w + float2(t * 0.045, -t * 0.025));
              float I = 0.05 + 0.28 * pow(max(n, 0.0), 2.0) * (0.85 + 0.15 * breath);

              // A calm, gently pulsating radial aura on the All Caught Up screen.
              float pulse = swell * (0.55 + 0.45 * breath) * exp(-dist * dist / (2.0 * 195.0 * 195.0));
              I += 0.24 * pulse;

              float clearStrength = tf < 0.0 ? 0.0 : clamp(tf / 0.3, 0.0, 1.0);
              float e = length(pt / (centre.zw + float2(32.0, 24.0)));
              float clearing = mix(1.0, mix(0.55, 1.0, smoothstep(0.45, 1.15, e)), clearStrength);
              float P = clamp(I * level * clearing, 0.0, 1.0);
              float ratio = clamp(mix(w.x, 0.68, clamp(pulse * 0.8, 0.0, 0.55)), 0.0, 1.0);

              float a0 = dark ? 0.022 : 0.032;
              float top = dark ? 0.36 : 0.40;
              float alpha = a0 + (top - a0) * pow(max(P, 1e-5), dark ? 1.05 : 0.95);
              float rad = (0.24 + 0.13 * pow(max(P, 1e-5), 0.65)) * pitch;
              float cov = clamp((rad - d) + 0.5, 0.0, 1.0);
              float halo = 0.10 * P * P * exp(-max(d - rad, 0.0) / (0.12 * pitch)) * (1.0 - cov);
              alpha = alpha * cov + halo;

              float core = clamp(P * P * 1.1, 0.0, 0.9) * 0.5;
              float3 cy = mix(you.rgb, youCore.rgb, core);
              float3 ca = mix(agent.rgb, agentCore.rgb, core);
              float3 col = clamp(mix(ca, cy, ratio), 0.0, 1.0);
              return half4(half3(col * alpha), half(alpha));
            }
        """.trimIndent()
    }
}

internal data class CatchUpDriftFrame(
    val widthPx: Float,
    val heightPx: Float,
    val scale: Float,
    val pitchPx: Float,
    val cols: Int,
    val rows: Int,
    val originX: Float,
    val originY: Float,
    val time: Float,
    val level: Float,
    val swell: Float,
    val finishTime: Float,
    val centreX: Float,
    val centreY: Float,
    val isDark: Boolean,
    val isStill: Boolean,
    val palette: FloatArray,
)

internal interface CatchUpDriftShader {
    fun draw(scope: DrawScope, frame: CatchUpDriftFrame)
}

@RequiresApi(33)
private class CatchUpDriftGpu : CatchUpDriftShader {
    private val shader = RuntimeShader(CatchUpDriftRenderer.SHADER)

    override fun draw(scope: DrawScope, frame: CatchUpDriftFrame) {
        val p = frame.palette
        shader.setFloatUniform("grid", frame.pitchPx, frame.cols.toFloat(), frame.rows.toFloat(), frame.scale)
        shader.setFloatUniform("origin", frame.originX, frame.originY, frame.heightPx, if (frame.isDark) 1f else 0f)
        shader.setFloatUniform("look", frame.time, frame.level, frame.swell, frame.finishTime)
        shader.setFloatUniform("centre", frame.centreX, frame.centreY, 82f, 42f)
        shader.setFloatUniform("you", p[0], p[1], p[2], 1f)
        shader.setFloatUniform("youCore", p[3], p[4], p[5], 1f)
        shader.setFloatUniform("agent", p[6], p[7], p[8], 1f)
        shader.setFloatUniform("agentCore", p[9], p[10], p[11], 1f)
        scope.drawRect(ShaderBrush(shader))
    }
}

private class CatchUpDriftFallback {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val points = arrayOfNulls<FloatArray>(BUCKETS)
    private val counts = IntArray(BUCKETS)
    private val colors = IntArray(BUCKETS)
    private val widths = FloatArray(BUCKETS)
    private var built = false
    private var lastWidthPx = 0f
    private var lastHeightPx = 0f
    private var lastScale = 0f
    private var lastPitch = 0f
    private var lastCols = 0
    private var lastRows = 0
    private var lastOriginX = 0f
    private var lastOriginY = 0f
    private var lastCentreX = 0f
    private var lastCentreY = 0f
    private var lastTime = 0f
    private var lastLevel = 0f
    private var lastSwell = 0f
    private var lastFinishTime = 0f
    private var lastDark = false
    private var lastPalette = IntArray(12)

    fun draw(scope: DrawScope, frame: CatchUpDriftFrame) {
        if (needsBuild(frame)) build(frame)
        scope.drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            for (b in 0 until BUCKETS) {
                val count = counts[b]
                if (count <= 0) continue
                val arr = points[b] ?: continue
                paint.color = colors[b]
                paint.strokeWidth = widths[b]
                native.drawPoints(arr, 0, count, paint)
            }
        }
    }

    private fun needsBuild(frame: CatchUpDriftFrame): Boolean {
        if (!built) return true
        if (frame.widthPx != lastWidthPx || frame.heightPx != lastHeightPx || frame.scale != lastScale ||
            frame.pitchPx != lastPitch || frame.cols != lastCols || frame.rows != lastRows ||
            frame.originX != lastOriginX || frame.originY != lastOriginY ||
            frame.centreX != lastCentreX || frame.centreY != lastCentreY || frame.isDark != lastDark
        ) return true
        for (i in 0 until 12) if (frame.palette[i].toRawBits() != lastPalette[i]) return true
        if (abs(frame.time - lastTime) >= 1f / REBUILD_HZ) return true
        if ((frame.finishTime < 0f) != (lastFinishTime < 0f)) return true
        if (!frame.isStill) return false
        if (abs(frame.level - lastLevel) >= 0.015f) return true
        if (abs(frame.swell - lastSwell) >= 0.03f) return true
        if (abs(frame.finishTime - lastFinishTime) >= 0.03f) return true
        return false
    }

    private fun build(frame: CatchUpDriftFrame) {
        counts.fill(0)
        val palette = frame.palette
        val youR = palette[0]; val youG = palette[1]; val youB = palette[2]
        val youCoreR = palette[3]; val youCoreG = palette[4]; val youCoreB = palette[5]
        val agentR = palette[6]; val agentG = palette[7]; val agentB = palette[8]
        val agentCoreR = palette[9]; val agentCoreG = palette[10]; val agentCoreB = palette[11]
        val dark = frame.isDark
        val coarsePitch = frame.pitchPx * FALLBACK_STRIDE
        val a0 = if (dark) 0.022f else 0.032f
        val top = if (dark) 0.36f else 0.40f
        val exponent = if (dark) 1.05f else 0.95f
        for (qRatio in 0 until RATIOS) {
            val ratio = qRatio.toFloat() / (RATIOS - 1)
            for (qP in 0 until LEVELS) {
                val p = qP.toFloat() / (LEVELS - 1)
                val base = qRatio * LEVELS + qP
                val core = (p * p * 1.1f).coerceAtMost(0.9f) * 0.5f
                val cyR = youR + (youCoreR - youR) * core
                val cyG = youG + (youCoreG - youG) * core
                val cyB = youB + (youCoreB - youB) * core
                val caR = agentR + (agentCoreR - agentR) * core
                val caG = agentG + (agentCoreG - agentG) * core
                val caB = agentB + (agentCoreB - agentB) * core
                val r = (caR + (cyR - caR) * ratio).coerceIn(0f, 1f)
                val g = (caG + (cyG - caG) * ratio).coerceIn(0f, 1f)
                val b = (caB + (cyB - caB) * ratio).coerceIn(0f, 1f)
                val alpha = (a0 + (top - a0) * p.coerceAtLeast(1e-5f).pow(exponent)).coerceIn(0f, 1f)
                colors[base] = android.graphics.Color.argb(
                    (alpha * 255f + 0.5f).toInt().coerceIn(0, 255),
                    (r * 255f + 0.5f).toInt().coerceIn(0, 255),
                    (g * 255f + 0.5f).toInt().coerceIn(0, 255),
                    (b * 255f + 0.5f).toInt().coerceIn(0, 255),
                )
                val rad = (0.24f + 0.13f * p.coerceAtLeast(1e-5f).pow(0.65f)) * coarsePitch
                widths[base] = rad * 2f
            }
        }
        val time = frame.time
        val breath = 0.5f + 0.5f * sin(TAU * time / 3.8f)
        val level = frame.level
        val swell = frame.swell
        val finishTime = frame.finishTime
        val clearStrength = if (finishTime < 0f) 0f else (finishTime / 0.3f).coerceIn(0f, 1f)
        val centreX = frame.centreX
        val centreY = frame.centreY
        val cols = (frame.cols + FALLBACK_STRIDE - 1) / FALLBACK_STRIDE
        val rows = (frame.rows + FALLBACK_STRIDE - 1) / FALLBACK_STRIDE
        val originX = frame.originX
        val originY = frame.originY
        for (row in 0 until rows) {
            val cy = originY + (row + 0.5f) * coarsePitch
            val ptY = cy / frame.scale - centreY
            for (col in 0 until cols) {
                val cx = originX + (col + 0.5f) * coarsePitch
                val ptX = cx / frame.scale - centreX
                val dist = sqrt(ptX * ptX + ptY * ptY)
                val qx = ptX / 105f + 3.7f
                val qy = ptY / 105f + 1.9f
                val wx = driftFbm(qx, qy + time * 0.04f)
                val wy = driftFbm(qx + 5.2f, qy - time * 0.035f)
                val n = driftFbm(qx + 1.4f * wx + time * 0.045f, qy + 1.4f * wy - time * 0.025f)
                var intensity = 0.05f + 0.28f * max(n, 0f).pow(2f) * (0.85f + 0.15f * breath)
                val pulse = swell * (0.55f + 0.45f * breath) * exp(-(dist * dist / (2f * 195f * 195f)).toDouble()).toFloat()
                intensity += 0.24f * pulse
                val ex = ptX / 114f
                val ey = ptY / 66f
                val e = sqrt(ex * ex + ey * ey)
                val clearing = 1f + ((0.55f + (1f - 0.55f) * smoothstep(0.45f, 1.15f, e)) - 1f) * clearStrength
                val p = (intensity * level * clearing).coerceIn(0f, 1f)
                val ratio = (wx + (0.68f - wx) * (pulse * 0.8f).coerceIn(0f, 0.55f)).coerceIn(0f, 1f)
                val qP = (p * (LEVELS - 1) + 0.5f).toInt().coerceIn(0, LEVELS - 1)
                val qRatio = (ratio * (RATIOS - 1) + 0.5f).toInt().coerceIn(0, RATIOS - 1)
                val bucket = qRatio * LEVELS + qP
                add(bucket, cx, cy)
            }
        }
        built = true
        lastWidthPx = frame.widthPx
        lastHeightPx = frame.heightPx
        lastScale = frame.scale
        lastPitch = frame.pitchPx
        lastCols = frame.cols
        lastRows = frame.rows
        lastOriginX = frame.originX
        lastOriginY = frame.originY
        lastCentreX = frame.centreX
        lastCentreY = frame.centreY
        lastTime = frame.time
        lastLevel = frame.level
        lastSwell = frame.swell
        lastFinishTime = frame.finishTime
        lastDark = frame.isDark
        for (i in 0 until 12) lastPalette[i] = frame.palette[i].toRawBits()
    }

    private fun add(bucket: Int, x: Float, y: Float) {
        var array = points[bucket]
        var count = counts[bucket]
        if (array == null) {
            array = FloatArray(64)
            points[bucket] = array
        }
        if (count + 2 > array.size) {
            array = array.copyOf(array.size * 2)
            points[bucket] = array
        }
        array[count] = x
        array[count + 1] = y
        counts[bucket] = count + 2
    }

    private fun driftHash(x: Float, y: Float): Float {
        var h = java.lang.Float.floatToRawIntBits(x * 127.1f + y * 311.7f)
        h = h xor (h ushr 16)
        h *= 0x7feb352d
        h = h xor (h ushr 15)
        h *= 0x2c1b3c6d
        h = h xor (h ushr 12)
        return (h ushr 8).toFloat() / 16777215f
    }

    private fun driftNoise(x: Float, y: Float): Float {
        val ix = floor(x)
        val iy = floor(y)
        val fx = x - ix
        val fy = y - iy
        val ux = fx * fx * (3f - 2f * fx)
        val uy = fy * fy * (3f - 2f * fy)
        val a = driftHash(ix, iy)
        val b = driftHash(ix + 1f, iy)
        val c = driftHash(ix, iy + 1f)
        val d = driftHash(ix + 1f, iy + 1f)
        val top = a + (b - a) * ux
        val bottom = c + (d - c) * ux
        return top + (bottom - top) * uy
    }

    private fun driftFbm(x: Float, y: Float): Float =
        0.62f * driftNoise(x, y) + 0.38f * driftNoise(x * 2.03f + 7.1f, y * 2.03f + 7.1f)

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private companion object {
        const val RATIOS = 8
        const val LEVELS = 32
        const val BUCKETS = RATIOS * LEVELS
        const val TAU = 6.2831853f
        const val FALLBACK_STRIDE = 2
        const val REBUILD_HZ = 10f
    }
}
