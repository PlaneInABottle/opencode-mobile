package ai.opencode.feature.settings.connection

import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.ui.OpenCodeTheme
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The connection card's EKG, an LED dot matrix drawing one beat per health check as a monitor
 * sweep, with an erase gap ahead of the pen and older beats fading. Green while connected, orange
 * while slow or unstable, pearl or ink while reconnecting or switching, and red only while offline.
 *
 * One AGSL rect ([ConnectionScopeShaders]) over the CPU-lit field on API 33+, or Canvas dots on
 * older devices, ticked at 30 fps. It stops drawing off screen and when the app isn't resumed;
 * under reduce motion it's a still trace redrawn only when the status changes.
 */
@Composable
fun ConnectionScopeView(monitor: ConnectionMonitor, isHidden: Boolean, modifier: Modifier = Modifier) {
    val reduceMotion = rememberReduceMotion()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isPaused = isHidden || !lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val isDark = OpenCodeTheme.colors.isDark
    val highContrast = OpenCodeTheme.colors.highContrast
    val renderer = remember { ConnectionScopeRenderer() }
    var frame by remember { mutableLongStateOf(0L) }

    LaunchedEffect(isPaused, reduceMotion) {
        if (isPaused || reduceMotion) return@LaunchedEffect
        // After a pause the afterglow starts fresh instead of smearing the gap.
        renderer.resetClock()
        var last = 0L
        while (true) {
            withFrameNanos { now ->
                // The pen moves under a column per frame at 30 fps; afterglow is per frame.
                if (now - last >= FRAME_NANOS - FRAME_SLACK_NANOS) {
                    last = now
                    frame = now
                }
            }
        }
    }

    Canvas(modifier) {
        // Animated: each tick redraws. Still: only a status change (or a resize) does.
        if (reduceMotion) monitor.display else frame
        renderer.isDark = isDark
        renderer.isStill = reduceMotion
        renderer.highContrast = highContrast
        renderer.draw(this, monitor)
    }
}

private const val FRAME_NANOS = 1_000_000_000L / 30
private const val FRAME_SLACK_NANOS = 4_000_000L

/** The LED grid in device pixels. */
internal data class DotScopeGrid(
    /** Device pixels per dp. */
    val scale: Float,
    /** The box in dp. */
    val width: Float,
    val height: Float,
    /** Device pixels between dot centres. */
    val pitch: Float,
    val columns: Int,
    val rows: Int,
    /** The first dot cell's corner, in device pixels. */
    val originX: Float,
    val originY: Float,
) {
    val count: Int get() = columns * rows

    companion object {
        operator fun invoke(pixelWidth: Int, pixelHeight: Int, scale: Float, requestedPitch: Float = 3.5f): DotScopeGrid {
            val pitch = max(3f, (requestedPitch * scale).roundToInt().toFloat())
            val w = pixelWidth.toFloat()
            val h = pixelHeight.toFloat()
            // Odd, so the centre line sits on a row: a flat trace is one dot high, not two.
            val fit = max(5, floor(h / pitch).toInt() - 1)
            val rows = if (fit % 2 == 0) fit - 1 else fit
            val columns = max(1, floor(w / pitch).toInt())
            return DotScopeGrid(
                scale = scale,
                width = w / scale,
                height = h / scale,
                pitch = pitch,
                columns = columns,
                rows = rows,
                originX = floor((w - columns * pitch) / 2),
                originY = floor((h - rows * pitch) / 2),
            )
        }
    }
}

/** An RGBA colour as the shader takes it. */
internal data class ScopeColor(val r: Float, val g: Float, val b: Float, val a: Float = 1f) {
    operator fun plus(o: ScopeColor) = ScopeColor(r + o.r, g + o.g, b + o.b, a + o.a)
    operator fun minus(o: ScopeColor) = ScopeColor(r - o.r, g - o.g, b - o.b, a - o.a)
    operator fun times(k: Float) = ScopeColor(r * k, g * k, b * k, a * k)
}

internal data class ScopePalette(val main: ScopeColor, val mainCore: ScopeColor, val alert: ScopeColor, val alertCore: ScopeColor)

/**
 * Rasterises the trace on the CPU each frame and draws the lit grid. A plain object owned by the
 * view (per-frame motion lives here, not in a reducer).
 */
internal class ConnectionScopeRenderer {
    companion object {
        /**
         * Where the trace fades in from each side of the box, and over how long (dp): its visible
         * edge meets the card's text column.
         */
        const val windowInset = 7f
        const val windowFade = 10f
        const val cornerRadius = 20f

        /** Light above 1 (the pen's splat reaches ~1.5) packed into a byte channel. */
        const val FIELD_SCALE = 1.6f

        /** Pearl on dark (the call scope's cool pearl), ink on light (the orb's), and red for Offline. */
        fun palette(dark: Boolean, highContrast: Boolean): ScopePalette = when {
            dark && !highContrast -> ScopePalette(
                ScopeColor(0.70f, 0.75f, 0.84f), ScopeColor(0.92f, 0.95f, 1.0f), ScopeColor(1.0f, 0.36f, 0.33f), ScopeColor(1.0f, 0.66f, 0.62f),
            )
            dark -> ScopePalette(
                ScopeColor(0.86f, 0.89f, 0.96f), ScopeColor(1.0f, 1.0f, 1.0f), ScopeColor(1.0f, 0.45f, 0.42f), ScopeColor(1.0f, 0.76f, 0.72f),
            )
            !highContrast -> ScopePalette(
                ScopeColor(0.27f, 0.32f, 0.42f), ScopeColor(0.09f, 0.12f, 0.20f), ScopeColor(0.85f, 0.17f, 0.12f), ScopeColor(0.66f, 0.08f, 0.05f),
            )
            else -> ScopePalette(
                ScopeColor(0.14f, 0.18f, 0.26f), ScopeColor(0.03f, 0.05f, 0.10f), ScopeColor(0.72f, 0.10f, 0.06f), ScopeColor(0.52f, 0.04f, 0.02f),
            )
        }
    }

    var isDark = true
    var isStill = false
    var highContrast = false

    private val raster = ConnectionTraceRaster()
    private val shader: ConnectionScopeShader? = newConnectionScopeShader()
    private val fallback = ConnectionScopeFallback()
    private var grid: DotScopeGrid? = null
    private var pixels = IntArray(0)
    private var lastFrame: Double? = null
    /** The trace's colour now, easing toward the status's ([ConnectionTraceTint]). */
    private var trace: Pair<ScopeColor, ScopeColor>? = null

    /** After a pause the afterglow starts fresh instead of smearing the gap. */
    fun resetClock() {
        lastFrame = null
        raster.reseed()
    }

    private fun prepareGrid(scope: DrawScope): DotScopeGrid? {
        val width = scope.size.width.toInt()
        val height = scope.size.height.toInt()
        if (width < 1 || height < 1 || scope.density <= 0f) return null
        val next = DotScopeGrid(width, height, scope.density)
        if (next != grid) {
            grid = next
            pixels = IntArray(next.count)
            shader?.prepare(next)
        }
        return grid
    }

    fun draw(scope: DrawScope, monitor: ConnectionMonitor) {
        val grid = prepareGrid(scope) ?: return

        val now = monitor.now()
        val elapsed = min(0.1, now - (lastFrame ?: now))
        lastFrame = now

        val palette = palette(isDark, highContrast)
        val target = ConnectionTraceTint.colors(monitor.health.display.status, isDark, highContrast)
            ?: (palette.main to palette.mainCore)
        val current = trace
        trace = if (current != null && !isStill && elapsed > 0) {
            // The whole trace takes the new status's colour over about a third of a second.
            val k = (1 - exp(-elapsed / 0.12)).toFloat()
            (current.first + (target.first - current.first) * k) to (current.second + (target.second - current.second) * k)
        } else {
            target
        }

        raster.render(monitor.health, grid, now, elapsed, isStill, highContrast, pixels)
        val currentTrace = trace!!
        val backend = shader
        if (backend != null) {
            backend.draw(scope, grid, pixels, currentTrace, palette, isDark, highContrast)
        } else {
            fallback.draw(scope, grid, pixels, currentTrace, palette, isDark, highContrast)
        }
    }
}

private class ConnectionScopeFallback {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val points = arrayOfNulls<FloatArray>(BUCKETS)
    private val counts = IntArray(BUCKETS)
    private val rgb = IntArray(COLOR_LAYERS)
    private val radii = FloatArray(RADIUS_LEVELS)

    fun draw(
        scope: DrawScope,
        grid: DotScopeGrid,
        pixels: IntArray,
        trace: Pair<ScopeColor, ScopeColor>,
        palette: ScopePalette,
        isDark: Boolean,
        highContrast: Boolean,
    ) {
        counts.fill(0)
        val (mainTint, mainCore) = trace
        val alertTint = palette.alert
        val alertCore = palette.alertCore
        for (qOwn in 0 until OWNS) {
            val own = qOwn.toFloat() / (OWNS - 1)
            for (qFresh in 0 until FRESHES) {
                val fresh = qFresh.toFloat() / (FRESHES - 1)
                for (qP in 0 until LEVELS) {
                    val p = qP.toFloat() / (LEVELS - 1)
                    val index = colorIndex(qOwn, qFresh, qP)
                    val core = min(0.9f, p * p * 1.1f) * (0.3f + 0.7f * fresh)
                    val mr = mainTint.r + (mainCore.r - mainTint.r) * core
                    val mg = mainTint.g + (mainCore.g - mainTint.g) * core
                    val mb = mainTint.b + (mainCore.b - mainTint.b) * core
                    val ar = alertTint.r + (alertCore.r - alertTint.r) * core
                    val ag = alertTint.g + (alertCore.g - alertTint.g) * core
                    val ab = alertTint.b + (alertCore.b - alertTint.b) * core
                    val r = (mr + (ar - mr) * own).coerceIn(0f, 1f)
                    val g = (mg + (ag - mg) * own).coerceIn(0f, 1f)
                    val b = (mb + (ab - mb) * own).coerceIn(0f, 1f)
                    rgb[index] = android.graphics.Color.rgb(
                        (r * 255f + 0.5f).toInt().coerceIn(0, 255),
                        (g * 255f + 0.5f).toInt().coerceIn(0, 255),
                        (b * 255f + 0.5f).toInt().coerceIn(0, 255),
                    ) and 0x00FFFFFF
                }
            }
        }
        val pitch = grid.pitch
        for (qFresh in 0 until FRESHES) {
            val fresh = qFresh.toFloat() / (FRESHES - 1)
            for (qP in 0 until LEVELS) {
                val p = qP.toFloat() / (LEVELS - 1)
                val shrink = 1f + ((0.82f + 0.18f * fresh) - 1f) * smoothstep(0.03f, 0.2f, p)
                val rad = (0.25f + 0.17f * p.coerceAtLeast(1e-5f).pow(0.6f)) * shrink * pitch
                val base = (qFresh * LEVELS + qP) * 2
                radii[base] = rad * 2f
                radii[base + 1] = (rad + 0.32f * pitch) * 2f
            }
        }
        val stateY = if (highContrast) 1.3f else 1f
        val a0Factor = if (isDark) 0.06f else 0.075f
        val top = if (isDark) 0.96f else 1f
        val exponentBase = if (isDark) 0.9f else 0.75f
        val sx = grid.width
        val sy = grid.height
        val halfSx = sx * 0.5f
        val halfSy = sy * 0.5f
        val rr = min(ConnectionScopeRenderer.cornerRadius, min(sx, sy) * 0.5f)
        val scale = grid.scale
        val cols = grid.columns
        val rows = grid.rows
        for (row in 0 until rows) {
            val cy = grid.originY + (row + 0.5f) * pitch
            val pty = cy / scale
            val yn = if (halfSy > 0f) abs(pty - halfSy) / halfSy else 0f
            for (col in 0 until cols) {
                val cx = grid.originX + (col + 0.5f) * pitch
                val ptx = cx / scale
                val qx = abs(ptx - halfSx) - (halfSx - rr)
                val qy = abs(pty - halfSy) - (halfSy - rr)
                val cornerDist = sqrt(max(qx, 0f) * max(qx, 0f) + max(qy, 0f) * max(qy, 0f))
                val cap = rr - cornerDist - min(max(qx, qy), 0f)
                val mask = smoothstep(2f, 6.5f, cap)
                if (mask <= 0f) continue
                val tWindow = ((min(ptx - ConnectionScopeRenderer.windowInset, (sx - ptx) - ConnectionScopeRenderer.windowInset)) / ConnectionScopeRenderer.windowFade).coerceIn(0f, 1f)
                val win = tWindow * tWindow * (3f - 2f * tWindow)
                if (win <= 0f) continue
                val pixel = pixels[row * cols + col]
                val fieldScale = ConnectionScopeRenderer.FIELD_SCALE
                val ia = ((pixel ushr 16) and 0xFF) / 255f * fieldScale
                val im = ((pixel ushr 8) and 0xFF) / 255f * fieldScale
                val fresh = (pixel and 0xFF) / 255f
                val tot = ia + im
                val p = (1f - (1f - min(ia, 1f)) * (1f - min(im, 1f))).coerceIn(0f, 1f)
                val own = if (tot > 0.02f) ia / tot else 0f
                val a0 = a0Factor * (1f - 0.7f * smoothstep(0.35f, 0.95f, yn)) * stateY
                val exponent = exponentBase * (1.4f + (1f - 1.4f) * fresh)
                val baseAlpha = a0 + (top - a0) * p.coerceAtLeast(1e-5f).pow(exponent)
                val alpha = (baseAlpha * mask * win).coerceIn(0f, 1f)
                val qP = (p * (LEVELS - 1) + 0.5f).toInt().coerceIn(0, LEVELS - 1)
                val qFresh = (fresh * (FRESHES - 1) + 0.5f).toInt().coerceIn(0, FRESHES - 1)
                val qOwn = (own.coerceIn(0f, 1f) * (OWNS - 1) + 0.5f).toInt().coerceIn(0, OWNS - 1)
                val colorIdx = colorIndex(qOwn, qFresh, qP)
                val qA = (alpha * ALPHA_LEVELS + 0.5f).toInt().coerceIn(0, ALPHA_LEVELS)
                if (qA > 0) add((colorIdx * 2) * ALPHA_BUCKETS + qA, cx, cy)
                val haloAlpha = if (p > 0.04f) (0.22f * p * p * 0.35f * mask * win).coerceIn(0f, 1f) else 0f
                if (haloAlpha > 0.002f) {
                    val qHalo = (haloAlpha * ALPHA_LEVELS + 0.5f).toInt().coerceIn(0, ALPHA_LEVELS)
                    if (qHalo > 0) add((colorIdx * 2 + 1) * ALPHA_BUCKETS + qHalo, cx, cy)
                }
            }
        }
        scope.drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            for (bucket in 0 until BUCKETS) {
                val count = counts[bucket]
                if (count <= 0) continue
                val arr = points[bucket] ?: continue
                val layer = bucket / ALPHA_BUCKETS
                val qA = bucket - layer * ALPHA_BUCKETS
                val colorIdx = layer shr 1
                val haloLayer = layer and 1
                val qP = colorIdx % LEVELS
                val qFresh = (colorIdx / LEVELS) % FRESHES
                paint.color = (rgb[colorIdx] and 0x00FFFFFF) or (((qA * 255 + 8) / ALPHA_LEVELS) shl 24)
                paint.strokeWidth = radii[(qFresh * LEVELS + qP) * 2 + haloLayer]
                native.drawPoints(arr, 0, count, paint)
            }
        }
    }

    private fun add(bucket: Int, x: Float, y: Float) {
        var array = points[bucket]
        var count = counts[bucket]
        if (array == null) {
            array = FloatArray(32)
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

    private fun colorIndex(qOwn: Int, qFresh: Int, qP: Int): Int =
        (qOwn * FRESHES + qFresh) * LEVELS + qP

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private companion object {
        const val OWNS = 4
        const val FRESHES = 3
        const val LEVELS = 6
        const val COLOR_LAYERS = OWNS * FRESHES * LEVELS
        const val ALPHA_LEVELS = 16
        const val ALPHA_BUCKETS = ALPHA_LEVELS + 1
        const val BUCKETS = COLOR_LAYERS * 2 * ALPHA_BUCKETS
        const val RADIUS_LEVELS = FRESHES * LEVELS * 2
    }
}

/**
 * The monitor sweep on the dot grid (`prototypes/settings-connection/main.js`'s `sweep`): each
 * column is the trace at its moment, the pen at the newest with an erase gap ahead of it, older
 * beats dimmer, and per-dot afterglow.
 */
internal class ConnectionTraceRaster {
    private var grid: DotScopeGrid? = null
    private var light = FloatArray(0)
    private var inst = FloatArray(0)
    private var ys = FloatArray(0)
    private var main = FloatArray(0)
    private var alert = FloatArray(0)
    private var fresh = true
    /** Where Switching's wipe was last frame, so it sweeps every column it passes. */
    private var lastErase = -1.0

    companion object {
        /** Seconds for the phosphor's afterglow. */
        const val afterglow = 0.14

        private fun ease(p: Double): Double = 0.5 - 0.5 * cos(PI * min(1.0, max(0.0, p)))
    }

    fun reseed() {
        fresh = true
    }

    /** Lights [field] (one ARGB pixel per dot: R alert, G main, B fresh, light / [ConnectionScopeRenderer.FIELD_SCALE]). */
    fun render(
        health: ConnectionHealth,
        grid: DotScopeGrid,
        time: Double,
        elapsed: Double,
        still: Boolean,
        highContrast: Boolean,
        field: IntArray,
    ) {
        val t = time
        if (grid != this.grid) {
            this.grid = grid
            light = FloatArray(grid.count * 2)
            inst = FloatArray(grid.count * 2)
            ys = FloatArray(grid.columns)
            main = FloatArray(grid.columns)
            alert = FloatArray(grid.columns)
            fresh = true
        }
        inst.fill(0f)
        val n = grid.columns
        val rows = grid.rows
        val mid = rows * 0.6f
        val amp = rows * 0.42f
        val sweep = ConnectionHealth.sweep
        val span = sweep / n
        val gap = max(3, (n * 0.06f).roundToInt()).toDouble()

        val beats = if (still) {
            ConnectionTrace.stillBeats(health.display, t)
        } else {
            health.beats.filter { it.time > t - sweep * 1.1 - ConnectionTrace.beatLength }
        }
        val showsOffline = health.display.status == ConnectionHealth.Status.offline ||
            health.display.status == ConnectionHealth.Status.signInFailed
        val offline: (Double) -> Boolean = if (still) { _ -> showsOffline } else { x -> health.isOffline(x) }
        val red: (Double) -> Boolean = if (still) { _ -> showsOffline } else { x -> health.isRed(x) }

        var phase = ((t - health.origin(t)) / sweep) % 1.0
        if (phase < 0) phase += 1
        val head = phase * n
        var erase = -1.0
        val eraseStart = health.eraseStart
        if (!still && eraseStart != null && t < health.clearAt) {
            erase = ease((t - eraseStart) / ConnectionHealth.eraseDuration) * n
        }
        val floor = if (highContrast) 0.45 else 0.28

        for (i in 0 until n) {
            val behind = (head - i + n) % n.toDouble()
            val tw = t - behind / n * sweep
            val blank = behind > n - gap || (t >= health.clearAt && tw < health.clearAt) || (erase >= 0 && i < erase)
            ys[i] = mid - amp * (if (blank) 0f else ConnectionTrace.sample(tw, span, beats, offline).toFloat())
            val brightness = if (blank) 0f else (floor + (1 - floor) * exp(-(t - tw) / 2.2)).toFloat()
            val isRed = red(tw)
            main[i] = if (isRed) 0f else brightness
            alert[i] = if (isRed) brightness else 0f
        }
        // The wipe: a bar over every column it crossed since the last frame,
        // left to fade in the afterglow, so it reads as one sweep at any frame rate.
        if (erase >= 0) {
            val from = if (lastErase >= 0 && lastErase <= erase) lastErase else erase - 1
            val lo = max(0, ceil(from).toInt())
            val hi = min(n - 1, erase.toInt())
            if (lo <= hi) {
                for (i in lo..hi) {
                    for (r in (mid - amp * 0.7f).roundToInt()..(mid + amp * 0.3f).roundToInt()) add(i, r, 1, 0.75f)
                }
            }
        }
        lastErase = erase
        stroke(main, 1)
        stroke(alert, 0)
        if (!still && health.link.target == null) {
            val hx = min(n - 1, head.toInt())
            splat(hx.toFloat(), ys[hx], if (alert[hx] > 0) 0 else 1, 1.1f)
        }

        val keep = if (still || fresh) 0f else exp(-elapsed / afterglow).toFloat()
        fresh = false
        for (d in 0 until grid.count) {
            var now = 0f
            var total = 0f
            for (k in 0 until 2) {
                val m = d * 2 + k
                light[m] = max(inst[m], light[m] * keep)
                now += inst[m]
                total += light[m]
            }
            val freshness = min(1f, now / max(total, 1e-4f))
            field[d] = (0xFF shl 24) or
                (channel(light[d * 2]) shl 16) or
                (channel(light[d * 2 + 1]) shl 8) or
                (freshness * 255f).roundToInt().coerceIn(0, 255)
        }
    }

    private fun channel(value: Float): Int = (value / ConnectionScopeRenderer.FIELD_SCALE * 255f).roundToInt().coerceIn(0, 255)

    /** Lights dot (i, j) on [channel] (0 alert, 1 main) to at least [v]. */
    private fun add(i: Int, j: Int, channel: Int, v: Float) {
        val grid = grid ?: return
        if (i < 0 || j < 0 || i >= grid.columns || j >= grid.rows) return
        val m = (j * grid.columns + i) * 2 + channel
        if (v > inst[m]) inst[m] = v
    }

    /** A trace: `ys[i]` is column i's row, [brightness] its light. */
    private fun stroke(brightness: FloatArray, channel: Int) {
        val grid = grid ?: return
        val cols = grid.columns
        val rows = grid.rows
        for (i in 0 until cols) {
            if (brightness[i] <= 0) continue
            val y = ys[i]
            val before = if (i > 0) (y + ys[i - 1]) / 2 else y
            val after = if (i < cols - 1) (y + ys[i + 1]) / 2 else y
            val lo = minOf(y, before, after)
            val hi = maxOf(y, before, after)
            val j0 = max(0, floor(lo).toInt() - 2)
            val j1 = min(rows - 1, ceil(hi).toInt() + 2)
            if (j0 > j1) continue
            for (j in j0..j1) {
                val fj = j.toFloat()
                val d = if (fj < lo) lo - fj else if (fj > hi) fj - hi else 0f
                val v = (exp(-(d * d) / 0.25f) + 0.45f * exp(-d / 0.8f)) * brightness[i]
                add(i, j, channel, min(1.2f, v))
            }
        }
    }

    /** The pen: a soft point at fractional (x, y). */
    private fun splat(x: Float, y: Float, channel: Int, v: Float) {
        val i0 = floor(x - 1).toInt()
        val j0 = floor(y - 1).toInt()
        for (i in i0..(i0 + 3)) {
            for (j in j0..(j0 + 3)) {
                val d2 = (i - x) * (i - x) + (j - y) * (j - y)
                add(i, j, channel, v * (exp(-d2 / 0.3f) + 0.4f * exp(-sqrt(d2) / 0.8f)))
            }
        }
    }
}

/**
 * The trace's colour by status: the system green while connected, orange while slow or unstable;
 * null keeps the neutral pearl or ink (reconnecting, switching), and offline draws in the alert
 * red. On light the colours are the system's increased-contrast variants: plain system green is
 * under 2:1 on the scope's well, too faint for single dots (3.9:1 this way; 9.2:1 on dark).
 */
internal object ConnectionTraceTint {
    // (light, high contrast), (dark), (dark, high contrast).
    private val greenHighContrastLight = ScopeColor(36 / 255f, 138 / 255f, 61 / 255f)
    private val greenDark = ScopeColor(48 / 255f, 209 / 255f, 88 / 255f)
    private val greenHighContrastDark = ScopeColor(48 / 255f, 219 / 255f, 91 / 255f)
    private val orangeHighContrastLight = ScopeColor(201 / 255f, 52 / 255f, 0f)
    private val orangeDark = ScopeColor(255 / 255f, 159 / 255f, 10 / 255f)
    private val orangeHighContrastDark = ScopeColor(255 / 255f, 179 / 255f, 64 / 255f)

    fun colors(status: ConnectionHealth.Status, dark: Boolean, highContrast: Boolean): Pair<ScopeColor, ScopeColor>? {
        val green = when (status) {
            ConnectionHealth.Status.connected -> true
            ConnectionHealth.Status.slow, ConnectionHealth.Status.unstable -> false
            else -> return null
        }
        val main = when {
            !dark -> if (green) greenHighContrastLight else orangeHighContrastLight
            highContrast -> if (green) greenHighContrastDark else orangeHighContrastDark
            else -> if (green) greenDark else orangeDark
        }
        // The pen's hot core: toward white on dark, deeper on light, like the neutral trace's.
        val toward = if (dark) ScopeColor(1f, 1f, 1f, 1f) else ScopeColor(0f, 0f, 0f, 1f)
        val core = main + (toward - main) * (if (dark) 0.45f else 0.3f)
        return main to core
    }
}
