package ai.opencode.feature.voice

import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.tuning.AnimationTimeScale
import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.Half
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntSize
import androidx.core.graphics.createBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** What a Living Orb draws. */
data class LivingOrbConfig(
    val mood: FloatingCallMood,
    val isMuted: Boolean,
    val isSpeaking: Boolean,
    val scene: FloatingCallScene? = null,
    /** Where the disc sits when the view is bigger than it (One Shape's card and sheet). Null centres it in the view. */
    val bloom: LivingOrbBloom? = null,
    /** The tool the agent is running, which picks Thinking's choreography. */
    val tool: String? = null,
) {
    /** Wisp's state for this call moment: speech first, then a request, work, and an open, listening call. */
    fun wispState(userLevel: Float): WispOrbState {
        if (scene != null) {
            return when (scene) {
                FloatingCallScene.idle, FloatingCallScene.listening -> WispOrbState.listening
                FloatingCallScene.agentSpeaking -> WispOrbState.speaking
                FloatingCallScene.bothSpeaking -> if (isMuted) WispOrbState.speaking else WispOrbState.bothSpeaking
                FloatingCallScene.thinking -> WispOrbState.thinking
                FloatingCallScene.needsInput -> WispOrbState.confirming
            }
        }
        if (mood == FloatingCallMood.connecting) return WispOrbState.connecting
        if (mood == FloatingCallMood.ended) return WispOrbState.sleeping
        val talking = !isMuted && userLevel > 0.06f
        if (isSpeaking) return if (talking) WispOrbState.bothSpeaking else WispOrbState.speaking
        if (mood == FloatingCallMood.needsInput) return WispOrbState.confirming
        if (mood == FloatingCallMood.thinking) return WispOrbState.thinking
        return WispOrbState.listening
    }
}

/** The disc inside a bigger field, in the view's dp. */
data class LivingOrbBloom(
    val center: Offset,
    val radius: Float,
    /** The dots below this fade out over [fade] dp above it. */
    val bottom: Float = Float.MAX_VALUE,
    val fade: Float = 0.5f,
    /** The glass the disc sits in, which it feathers into (the card or sheet). */
    val visible: Rect? = null,
) {
    /** What the placed dots feather into: the visible shape (or the disc), its corner, and how far in they fade. */
    data class Edge(val shape: Rect, val corner: Float, val feather: Float)

    fun edge(feather: Double): Edge {
        val shape = visible ?: Rect(center.x - radius, center.y - radius, center.x + radius, center.y + radius)
        val half = min(shape.width, shape.height) / 2
        val corner = FloatingCallStageTunables.cardRadius.value.toFloat()
        return Edge(shape, if (visible == null) radius else min(corner, half), min(feather.toFloat(), 0.18f * half))
    }
}

/**
 * The call's voice orb: Wisp's glass lens and phosphor dots ([WispOrbSim], [WispOrbShaders]).
 *
 * Android: an AGSL shader on API 33+ or Canvas dots, drawn by a Compose [Canvas]; a
 * `withFrameNanos` loop steps the plain-object [WispOrbRenderer] only while it shows. Under
 * Reduce Motion it draws once whenever its inputs change. Wisp's glass looks the same in light
 * and dark.
 *
 * @param isHidden faded out behind the panel: no drawing.
 * @param bloom where the bloom is this frame, read as each frame renders (overrides `config.bloom`).
 */
@Composable
fun LivingOrbView(config: LivingOrbConfig, modifier: Modifier = Modifier, isHidden: Boolean = false, bloom: (() -> LivingOrbBloom?)? = null) {
    LaunchedEffect(Unit) { WispOrbTunables.register() }
    val reduceMotion = rememberReduceMotion()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val renderer = remember { WispOrbRenderer.make() } ?: return
    val density = LocalDensity.current.density
    var size by remember { mutableStateOf(IntSize.Zero) }
    var frame by remember { mutableIntStateOf(0) }
    val currentConfig by rememberUpdatedState(config)
    val currentBloom by rememberUpdatedState(bloom)

    fun configure() {
        // A bloom that moves every frame is read here, each frame, rather than recomposing.
        val bloomNow = currentBloom
        renderer.config = if (bloomNow != null) currentConfig.copy(bloom = bloomNow()) else currentConfig
        renderer.tuning = WispOrbTuning.current
        renderer.isStill = reduceMotion
    }

    val isPaused = isHidden || !lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    LaunchedEffect(renderer, isPaused, reduceMotion, size, density, if (reduceMotion) config else Unit) {
        if (size.width <= 0 || size.height <= 0) return@LaunchedEffect
        renderer.resetClock()
        if (isPaused) return@LaunchedEffect
        if (reduceMotion) {
            configure()
            if (renderer.render(System.nanoTime() / 1e9, size.width, size.height, density)) frame++
            return@LaunchedEffect
        }
        while (true) {
            withFrameNanos { nanos ->
                configure()
                if (renderer.render(nanos / 1e9, size.width, size.height, density)) frame++
            }
        }
    }

    Canvas(
        modifier
            .onSizeChanged { size = it }
            .clearAndSetSemantics {},
    ) {
        @Suppress("UNUSED_EXPRESSION") frame
        renderer.draw(this)
    }
}

/**
 * Steps [WispOrbSim] at display rate and draws a frame: [WispOrbCells] lights every LED, then
 * [WispOrbShaders] rasterises the lens. A plain object, one per mounted orb; main thread only.
 *
 * Android: the cell kernel runs on the CPU and its cells reach the shader as a half-float bitmap.
 */
class WispOrbRenderer private constructor() {
    private val shader: WispOrbShader? = newWispOrbShader()
    private val fallback = WispOrbFallback()
    private val sim = WispOrbSim()
    private var columns = 0
    /** Each cell's fast and slow phosphor for both voices, kept between frames. */
    private var phosphor = FloatArray(0)
    /** [WispOrbCells.floatsPerCell] floats per LED, written by the kernel and uploaded for the raster. */
    private var cells = FloatArray(0)
    /** The newest steps of both voices' wave history (`WISP_TRACE`). */
    private val traces = FloatArray(traceCount * 4)
    private var bitmap: Bitmap? = null
    private var pixels: ByteBuffer? = null
    private var tool: String? = null
    private var last: Double? = null
    private var fallbackUniforms = FloatArray(0)
    private var fallbackCells = FloatArray(0)
    private var fallbackColumns = 0
    private var fallbackWidth = 0
    private var fallbackHeight = 0
    private var hasFrame = false

    // Hot loop: the meter resolved once.
    private val levels = VoiceAudioLevels.shared

    var config = LivingOrbConfig(mood = FloatingCallMood.live, isMuted = false, isSpeaking = false)
    var tuning = WispOrbTuning()
    var isStill = false

    /** Draws the last rendered frame: the shader on API 33+, Canvas dots on older devices. */
    fun draw(scope: DrawScope) {
        if (!hasFrame) return
        val backend = shader
        if (backend != null) {
            scope.drawRect(backend.brush())
        } else {
            fallback.draw(scope, fallbackColumns, fallbackUniforms, fallbackCells, fallbackWidth, fallbackHeight)
        }
    }

    fun resetClock() {
        last = null
    }

    /** New buffers, every LED dark, only when the lattice changes. */
    private fun prepare(next: Int) {
        if (next == columns && (shader == null || bitmap != null)) return
        val count = max(1, next * next)
        phosphor = FloatArray(count * 4)
        cells = FloatArray(count * WispOrbCells.floatsPerCell)
        val backend = shader
        if (backend != null) {
            val texture = createBitmap(max(1, 2 * next), max(1, next), Bitmap.Config.RGBA_F16, hasAlpha = true, colorSpace = ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB))
            bitmap = texture
            pixels = ByteBuffer.allocateDirect(max(1, 2 * next) * max(1, next) * 8).order(ByteOrder.nativeOrder())
            backend.setInputBuffer(texture)
        }
        columns = next
        hasFrame = false
    }

    /** Steps (or stills) the orb for the frame at [nowSeconds] and uploads it. */
    fun render(nowSeconds: Double, pixelWidth: Int, pixelHeight: Int, scale: Float): Boolean {
        if (pixelWidth < 1 || pixelHeight < 1 || scale <= 0f) return false
        val tuning = tuning.clamped()
        prepare(tuning.columns)
        val dt = AnimationTimeScale.shared.scaledDelta(max(0.0, min(0.05, nowSeconds - (last ?: nowSeconds))))
        last = if (isStill) null else nowSeconds

        val (user, agent) = voice(nowSeconds)
        if (config.tool != tool) {
            tool = config.tool
            sim.setWorkingTool(tool)
        }
        sim.setMuted(config.isMuted)
        sim.step(dt.toFloat(), user, agent, config.wispState(user), isStill, tuning)
        val uniforms = sim.frame(tuning, placement(pixelWidth, pixelHeight, scale, tuning))
        config.bloom?.let { bloom ->
            val clip = uniforms[WispOrbUniforms.clipShape]
            if (bloom.visible != null) {
                val edge = bloom.edge(feather = 8.0)
                uniforms[WispOrbUniforms.clipRect] = floatArrayOf(
                    edge.shape.left * scale, edge.shape.top * scale, edge.shape.right * scale, edge.shape.bottom * scale,
                )
                clip[0] = edge.corner * scale
                clip[1] = edge.feather * scale
            }
            clip[2] = min(bloom.bottom, 1e6f) * scale
            clip[3] = max(0.5f, bloom.fade) * scale
            uniforms[WispOrbUniforms.clipShape] = clip
        }
        for (i in 0 until traceCount) {
            traces[i * 4] = sim.userTrace.newestAmplitude(i)
            traces[i * 4 + 1] = sim.userTrace.newestHarmonic(i)
            traces[i * 4 + 2] = sim.agentTrace.newestAmplitude(i)
            traces[i * 4 + 3] = sim.agentTrace.newestHarmonic(i)
        }
        WispOrbCells.evaluate(uniforms.data, phosphor, traces, cells)
        val backend = shader
        if (backend != null) {
            upload()
            for ((name, slot) in WispOrbShaders.rasterSlots) {
                val o = slot * 4
                backend.setFloatUniform(name, uniforms.data[o], uniforms.data[o + 1], uniforms.data[o + 2], uniforms.data[o + 3])
            }
        } else {
            if (fallbackUniforms.size != uniforms.data.size) fallbackUniforms = FloatArray(uniforms.data.size)
            uniforms.data.copyInto(fallbackUniforms)
            if (fallbackCells.size != cells.size) fallbackCells = FloatArray(cells.size)
            cells.copyInto(fallbackCells)
            fallbackColumns = columns
            fallbackWidth = pixelWidth
            fallbackHeight = pixelHeight
        }
        hasFrame = true
        return true
    }

    /**
     * The disc's centre and scale in the drawable. A bloom's circle is the lens (the glass around it
     * clips the shadow); otherwise the lens and its shadow bleed fill the view, as Wisp's window does.
     */
    private fun placement(width: Int, height: Int, scale: Float, tuning: WispOrbTuning): WispOrbPlacement {
        config.bloom?.let { bloom ->
            return WispOrbPlacement(bloom.center.x * scale, bloom.center.y * scale, max(bloom.radius * scale / (0.5f * tuning.diameter), 0.1f))
        }
        val box = tuning.diameter + 2 * WispOrb.bleed
        return WispOrbPlacement(width / 2f, height / 2f, max(min(width, height) / box, 0.1f))
    }

    private fun voice(time: Double): Pair<Float, Float> {
        val scene = config.scene
        var levels: Pair<Float, Float> = if (scene != null) {
            val virtual = AnimationTimeScale.shared.now(time)
            val you = LivingOrbVoiceSignal.sample(virtual, seed = 0.4).level.toFloat()
            val agent = LivingOrbVoiceSignal.sample(virtual, seed = 1.9).level.toFloat()
            when (scene) {
                FloatingCallScene.listening -> you to 0f
                FloatingCallScene.agentSpeaking -> 0f to agent
                FloatingCallScene.bothSpeaking -> you to agent
                FloatingCallScene.idle, FloatingCallScene.thinking, FloatingCallScene.needsInput -> 0f to 0f
            }
        } else {
            val live = levels.snapshot()
            live.user to live.assistant
        }
        if (config.isMuted) levels = 0f to levels.second
        return levels
    }

    // The texture holds raw half-float bits (`Half.toHalf` → `putShort`), read by the shader as data:
    // pixel 2i is (dot radius, dot alpha, halo alpha, 1), pixel 2i + 1 the colour.
    @SuppressLint("HalfFloat")
    private fun upload() {
        val buffer = pixels ?: return
        val texture = bitmap ?: return
        buffer.clear()
        val one = Half.toHalf(1f)
        for (n in 0 until columns * columns) {
            val c = n * WispOrbCells.floatsPerCell
            buffer.putShort(Half.toHalf(cells[c]))
            buffer.putShort(Half.toHalf(cells[c + 2]))
            buffer.putShort(Half.toHalf(cells[c + 3]))
            buffer.putShort(one)
            buffer.putShort(Half.toHalf(cells[c + 4]))
            buffer.putShort(Half.toHalf(cells[c + 5]))
            buffer.putShort(Half.toHalf(cells[c + 6]))
            buffer.putShort(one)
        }
        buffer.rewind()
        texture.copyPixelsFromBuffer(buffer)
    }

    companion object {
        /** `WISP_TRACE`. */
        const val traceCount = 64

        fun make(): WispOrbRenderer? = runCatching { WispOrbRenderer() }.getOrNull()
    }
}

/**
 * A made-up voice for scripted orbs (the Orb settings preview, the lab): phrases of syllables with
 * pauses between them, stressed syllables that make onsets, and a falling intonation with bright
 * consonants for Voice Tone. Levels only: nothing plays.
 */
object LivingOrbVoiceSignal {
    data class Sample(val level: Double, val tone: Double)

    fun sample(time: Double, seed: Double): Sample {
        val period = 3.6
        val clock = time + seed * 1.7
        val phrase = floor(clock / period)
        val local = clock - phrase * period
        val length = 1.7 + 1.1 * hash(phrase, seed)
        val contour = 0.62 - 0.3 * min(1.0, local / length) + 0.12 * sin(local * 2.3 + seed)
        if (local >= length) return Sample(0.0, contour)
        val edges = smooth(local / 0.12) * smooth((length - local) / 0.25)
        val beat = local * (4.2 + 0.8 * hash(phrase + 9, seed))
        val syllable = floor(beat)
        val within = beat - syllable
        val shape = sin(PI * within).pow(1.5)
        val stress = 0.5 + 0.5 * hash(syllable + phrase * 31, seed)
        val hiss = if (hash(syllable * 7 + phrase, seed + 3) > 0.72) 0.35 * (1 - shape) else 0.0
        val level = edges * (0.15 + 0.75 * shape * stress)
        return Sample(level, min(1.0, max(0.0, contour + hiss + 0.15 * (stress - 0.5))))
    }

    private fun hash(n: Double, seed: Double): Double {
        val x = sin(n * 12.9898 + seed * 78.233) * 43758.5453
        return x - floor(x)
    }

    private fun smooth(x: Double): Double {
        val t = max(0.0, min(1.0, x))
        return t * t * (3 - 2 * t)
    }
}

private class WispBucket(val layer: Int, val color: Int, val radiusDp: Float) {
    var count = 0
    var points = FloatArray(64)

    fun add(x: Float, y: Float) {
        if (count + 2 > points.size) points = points.copyOf(points.size * 2)
        points[count] = x
        points[count + 1] = y
        count += 2
    }
}

private class WispOrbFallback {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private val path = Path()
    private val lensPath = Path()
    private val buckets = HashMap<Int, WispBucket>()

    fun draw(
        scope: DrawScope,
        columns: Int,
        uniforms: FloatArray,
        cells: FloatArray,
        widthPx: Int,
        heightPx: Int,
    ) {
        val slots = WispOrbUniforms.count * 4
        if (columns <= 1 || uniforms.size < slots || cells.size < columns * columns * WispOrbCells.floatsPerCell) return
        scope.drawIntoCanvas { canvas ->
            drawOrb(canvas.nativeCanvas, columns, uniforms, cells)
        }
    }

    private fun drawOrb(native: android.graphics.Canvas, columns: Int, uniforms: FloatArray, cells: FloatArray) {
        fun u(slot: Int, index: Int): Float = uniforms[slot * 4 + index]
        val cx = u(WispOrbUniforms.view, 0)
        val cy = u(WispOrbUniforms.view, 1)
        val ppp = u(WispOrbUniforms.view, 2)
        val radiusDp = u(WispOrbUniforms.grid, 2)
        val pitchDp = u(WispOrbUniforms.grid, 1)
        if (ppp <= 0f || radiusDp <= 0f || pitchDp <= 0f) return
        val radiusPx = radiusDp * ppp
        val tintBaseR = u(WispOrbUniforms.tintBase, 0)
        val tintBaseG = u(WispOrbUniforms.tintBase, 1)
        val tintBaseB = u(WispOrbUniforms.tintBase, 2)
        val tintCoreR = u(WispOrbUniforms.tintCore, 0)
        val tintCoreG = u(WispOrbUniforms.tintCore, 1)
        val tintCoreB = u(WispOrbUniforms.tintCore, 2)
        val glowStrength = u(WispOrbUniforms.glow, 0)
        val glowReach = u(WispOrbUniforms.glow, 1)
        val shadowDrop = u(WispOrbUniforms.glow, 3)
        val confirm = u(WispOrbUniforms.mixB, 0)
        val muted = u(WispOrbUniforms.mixB, 1)
        val clipCorner = u(WispOrbUniforms.clipShape, 0)
        val clipBottom = u(WispOrbUniforms.clipShape, 2)
        val clipFade = u(WispOrbUniforms.clipShape, 3)
        val clipActive = clipCorner >= 0f
        val clipLeft = u(WispOrbUniforms.clipRect, 0)
        val clipTop = u(WispOrbUniforms.clipRect, 1)
        val clipRight = u(WispOrbUniforms.clipRect, 2)
        val clipBottomRect = u(WispOrbUniforms.clipRect, 3)
        val dropPx = shadowDrop * ppp
        val bleedPx = (radiusDp + 12f) * ppp
        val contentLeft = cx - bleedPx
        val contentTop = cy - bleedPx
        val contentRight = cx + bleedPx
        val contentBottom = max(cy + bleedPx, cy + dropPx + (radiusDp + 11f) * ppp)
        val bottomFade = clipBottom < contentBottom
        val clipPath: Path? = if (clipActive && clipRight > clipLeft && clipBottomRect > clipTop) {
            path.reset()
            path.addRoundRect(
                RectF(clipLeft, clipTop, clipRight, clipBottomRect),
                max(clipCorner, 0f), max(clipCorner, 0f), Path.Direction.CW,
            )
            path
        } else null
        val saved = native.save()
        if (clipPath != null) native.clipPath(clipPath)
        val layerLeft: Float
        val layerTop: Float
        val layerRight: Float
        val layerBottom: Float
        if (bottomFade) {
            var l = contentLeft
            var t = contentTop
            var r = contentRight
            var b = contentBottom
            if (clipActive) {
                l = max(l, clipLeft)
                t = max(t, clipTop)
                r = min(r, clipRight)
                b = min(b, clipBottomRect)
            }
            layerLeft = l
            layerTop = t
            layerRight = r
            layerBottom = b
        } else {
            layerLeft = 0f
            layerTop = 0f
            layerRight = 0f
            layerBottom = 0f
        }
        val layerSave = if (bottomFade && layerRight > layerLeft && layerBottom > layerTop) {
            native.saveLayer(layerLeft, layerTop, layerRight, layerBottom, null)
        } else -1

        val shadowOuter = (radiusDp + 10f) * ppp
        if (shadowOuter > 0f) {
            val inner = max(radiusDp - 14.4f, 0f)
            if (inner > 0f) {
                val innerRatio = (inner * ppp / shadowOuter).coerceIn(0f, 0.98f)
                fillPaint.shader = RadialGradient(
                    cx, cy + dropPx, shadowOuter,
                    intArrayOf(argb(0.42f, 0f, 0f, 0f), argb(0.42f, 0f, 0f, 0f), argb(0f, 0f, 0f, 0f)),
                    floatArrayOf(0f, innerRatio, 1f), Shader.TileMode.CLAMP,
                )
            } else {
                fillPaint.shader = RadialGradient(
                    cx, cy + dropPx, shadowOuter,
                    intArrayOf(argb(0.42f, 0f, 0f, 0f), argb(0f, 0f, 0f, 0f)),
                    floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
                )
            }
            fillPaint.alpha = 255
            native.drawCircle(cx, cy + dropPx, shadowOuter, fillPaint)
            fillPaint.shader = null
        }

        val plateR = mix(mix(15f / 255f, 44f / 255f, confirm * 0.65f), WispOrbCells.MUTED_PLATE.x, muted)
        val plateG = mix(mix(16f / 255f, 16f / 255f, confirm * 0.65f), WispOrbCells.MUTED_PLATE.y, muted)
        val plateB = mix(mix(20f / 255f, 18f / 255f, confirm * 0.65f), WispOrbCells.MUTED_PLATE.z, muted)
        fillPaint.color = argb(0.94f, plateR, plateG, plateB)
        native.drawCircle(cx, cy, radiusPx, fillPaint)

        val lensSave = native.save()
        lensPath.reset()
        lensPath.addCircle(cx, cy, radiusPx, Path.Direction.CW)
        native.clipPath(lensPath)
        if (glowStrength > 0.004f && glowReach > 0f) {
            val reachPx = glowReach * ppp
            val midR = mix(tintBaseR, tintCoreR, 0.5f)
            val midG = mix(tintBaseG, tintCoreG, 0.5f)
            val midB = mix(tintBaseB, tintCoreB, 0.5f)
            val stops = floatArrayOf(0f, 0.35f, 0.65f, 1f)
            val colors = IntArray(4) { i ->
                val t = stops[i]
                val a = (glowStrength * (1f - t) * (1f - t)).coerceIn(0f, 1f)
                argb(a, mix(midR, tintBaseR, t), mix(midG, tintBaseG, t), mix(midB, tintBaseB, t))
            }
            fillPaint.shader = RadialGradient(cx, cy, reachPx, colors, stops, Shader.TileMode.CLAMP)
            fillPaint.alpha = 255
            native.drawCircle(cx, cy, reachPx, fillPaint)
            fillPaint.shader = null
        }

        for (bucket in buckets.values) bucket.count = 0
        if (buckets.size > 12000) buckets.clear()
        val off = (columns - 1) * 0.5f
        val cellCount = columns * columns
        for (idx in 0 until cellCount) {
            val base = idx * WispOrbCells.floatsPerCell
            val dotR = cells[base]
            val haloR = cells[base + 1]
            val dotA = cells[base + 2]
            val haloA = cells[base + 3]
            if (dotA <= 0f && haloA <= 0f) continue
            val gx = idx % columns
            val gy = idx / columns
            val x = cx + (gx - off) * pitchDp * ppp
            val y = cy + (gy - off) * pitchDp * ppp
            val r = cells[base + 4].coerceIn(0f, 1f)
            val g = cells[base + 5].coerceIn(0f, 1f)
            val b = cells[base + 6].coerceIn(0f, 1f)
            if (haloA > 0f && haloR > 0f) addPoint(x, y, haloR, haloA, r, g, b, 0)
            if (dotA > 0f && dotR > 0f) addPoint(x, y, dotR, dotA, r, g, b, 1)
        }
        for (pass in 0..1) {
            for (bucket in buckets.values) {
                if (bucket.count <= 0 || bucket.layer != pass) continue
                pointPaint.color = bucket.color
                pointPaint.strokeWidth = bucket.radiusDp * ppp * 2f
                native.drawPoints(bucket.points, 0, bucket.count, pointPaint)
            }
        }
        native.restoreToCount(lensSave)

        val live = 1f - muted
        if (live > 0.001f) {
            val rimUser = u(WispOrbUniforms.rim, 0).coerceIn(0f, 1f)
            val rimAgent = u(WispOrbUniforms.rim, 1).coerceIn(0f, 1f)
            val leftR = mix(tintBaseR, WispOrbCells.USER_BASE.x, 0.75f * rimUser)
            val leftG = mix(tintBaseG, WispOrbCells.USER_BASE.y, 0.75f * rimUser)
            val leftB = mix(tintBaseB, WispOrbCells.USER_BASE.z, 0.75f * rimUser)
            val rightR = mix(tintBaseR, WispOrbCells.AGENT_BASE.x, 0.75f * rimAgent)
            val rightG = mix(tintBaseG, WispOrbCells.AGENT_BASE.y, 0.75f * rimAgent)
            val rightB = mix(tintBaseB, WispOrbCells.AGENT_BASE.z, 0.75f * rimAgent)
            strokePaint.shader = LinearGradient(
                cx - radiusPx, cy, cx + radiusPx, cy,
                argb(0.45f * live, leftR, leftG, leftB), argb(0.45f * live, rightR, rightG, rightB), Shader.TileMode.CLAMP,
            )
            strokePaint.alpha = 255
            strokePaint.strokeWidth = max(1.2f, 0.55f * ppp)
            native.drawCircle(cx, cy, radiusPx, strokePaint)
            strokePaint.shader = LinearGradient(
                cx - radiusPx, cy, cx + radiusPx, cy,
                argb(0.16f * live, leftR, leftG, leftB), argb(0.16f * live, rightR, rightG, rightB), Shader.TileMode.CLAMP,
            )
            strokePaint.strokeWidth = 2.4f * ppp
            native.drawCircle(cx, cy, max(radiusPx - 1.5f * ppp, 0f), strokePaint)
            strokePaint.shader = null
        }
        if (muted > 0.001f) {
            strokePaint.color = argb(0.55f * muted, WispOrbCells.MUTED_RIM.x, WispOrbCells.MUTED_RIM.y, WispOrbCells.MUTED_RIM.z)
            strokePaint.strokeWidth = 1.8f * ppp
            native.drawCircle(cx, cy, radiusPx, strokePaint)
        }

        if (layerSave >= 0) {
            val fade = max(clipFade, 0.0001f)
            maskPaint.shader = LinearGradient(
                0f, clipBottom - fade, 0f, clipBottom,
                intArrayOf(argb(1f, 1f, 1f, 1f), argb(0f, 1f, 1f, 1f)),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
            )
            maskPaint.alpha = 255
            native.drawRect(layerLeft, layerTop, layerRight, layerBottom, maskPaint)
            maskPaint.shader = null
            native.restoreToCount(layerSave)
        }
        native.restoreToCount(saved)
    }

    private fun addPoint(x: Float, y: Float, radiusDp: Float, alpha: Float, r: Float, g: Float, b: Float, layer: Int) {
        val qA = (alpha.coerceIn(0f, 1f) * 12f + 0.5f).toInt().coerceIn(0, 12)
        if (qA == 0) return
        val cR = (r * 3f + 0.5f).toInt().coerceIn(0, 3)
        val cG = (g * 3f + 0.5f).toInt().coerceIn(0, 3)
        val cB = (b * 3f + 0.5f).toInt().coerceIn(0, 3)
        val qRad = (radiusDp / 0.25f + 0.5f).toInt().coerceIn(0, 40)
        val key = ((((cR * 4 + cG) * 4 + cB) * 13 + qA) * 41 + qRad) * 2 + layer
        var bucket = buckets[key]
        if (bucket == null) {
            val color = argb(qA / 12f, cR / 3f, cG / 3f, cB / 3f)
            bucket = WispBucket(layer, color, qRad * 0.25f)
            buckets[key] = bucket
        }
        bucket.add(x, y)
    }

    private fun argb(alpha: Float, r: Float, g: Float, b: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        val rr = (r.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        val gg = (g.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        val bb = (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        return android.graphics.Color.argb(a, rr, gg, bb)
    }

    private fun mix(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}
