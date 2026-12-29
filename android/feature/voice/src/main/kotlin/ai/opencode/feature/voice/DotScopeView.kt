package ai.opencode.feature.voice

import ai.opencode.core.log.AppLog
import ai.opencode.core.diagnostics.PerfTrace
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.ui.OpenCodeTheme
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
import androidx.core.graphics.createBitmap
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Session sets it while the session is covered (a browser page, Catch Up), so every scope
 * underneath stops drawing while keeping its simulation. Covered scopes run no frame loop at all.
 */
val LocalDotScopeCovered = staticCompositionLocalOf { false }

/** Composer's dictation meter, read once per frame. */
fun interface DotScopeLevelSource {
    fun level(): Float
}

sealed interface DotScopeMode {
    /** Both traces render in your warm pearl and follow [level] (Composer's dictation levels). */
    data class Dictation(val leadingInset: Float, val trailingInset: Float, val level: DotScopeLevelSource) : DotScopeMode

    /**
     * Settings → Voice: a simulated conversation, you then the agent, while [active]; at rest
     * otherwise. No microphone or call involved.
     */
    data class Preview(val active: Boolean) : DotScopeMode
}

/**
 * The dictation bar's visual: an LED dot-matrix oscilloscope where your voice (warm
 * pearl) and the agent's (cool pearl) are two braided traces leaving phosphor trails over a
 * soft glow behind each button. In dictation mode both traces render in your warm pearl and
 * follow the dictation level. Under Reduce Motion it is the quiet state, still; in the
 * background it stops drawing.
 *
 * Android: an AGSL shader ([DotScopeShaders]) on API 33+ or Canvas dots, drawn by a Compose
 * [Canvas]; a `withFrameNanos` loop advances the plain-object [DotScopeRenderer] (never reducer actions) only
 * while the scope is visible: not [LocalDotScopeCovered], and the lifecycle resumed. A paused scope
 * keeps its last frame and resumes with a reset clock, so it never fast-forwards. Under Reduce
 * Motion it draws one still frame whenever its inputs change. After [DotScopeRenderer.QUIET_AFTER]
 * of silence only the slow carrier moves, so it draws every other frame.
 */
@Composable
fun DotScopeView(
    mode: DotScopeMode,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = rememberReduceMotion()
    val isDark = OpenCodeTheme.colors.isDark
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isCovered = LocalDotScopeCovered.current
    val scope = remember { DotScopeRenderer.make() } ?: return
    val density = LocalDensity.current.density
    var size by remember { mutableStateOf(IntSize.Zero) }
    var frame by remember { mutableIntStateOf(0) }
    val currentMode by rememberUpdatedState(mode)

    // Each mounted surface owns its configuration: apply it at draw time.
    fun configure() {
        scope.isDark = isDark
        scope.isStill = reduceMotion
        scope.mode = currentMode
    }

    val isPaused = isCovered || !lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    LaunchedEffect(scope, isPaused, reduceMotion, size, density, if (reduceMotion) mode else Unit, isDark) {
        if (size.width <= 0 || size.height <= 0) return@LaunchedEffect
        if (isPaused) return@LaunchedEffect
        scope.resetClock()
        if (reduceMotion) {
            // Still: draw only when something changes.
            configure()
            if (scope.render(nowSeconds = System.nanoTime() / 1e9, pixelWidth = size.width, pixelHeight = size.height, scale = density)) frame++
            return@LaunchedEffect
        }
        var frames = 0L
        while (true) {
            val nanos = withFrameNanos { it }
            frames++
            if (!DotScopeRenderer.drawsFrame(isQuiet = scope.isQuiet, frame = frames)) continue
            configure()
            if (scope.render(nowSeconds = nanos / 1e9, pixelWidth = size.width, pixelHeight = size.height, scale = density)) frame++
        }
    }

    Canvas(
        modifier
            .onSizeChanged { size = it }
            .clearAndSetSemantics {},
    ) {
        @Suppress("UNUSED_EXPRESSION") frame
        scope.draw(this)
    }
}

/** The pearl palette shared by the dot scopes, `AgentActivityOrb` and Catch Up's drift field. */
object DotScopePalette {
    /** Dark-mode cool pearl base and core shared by the dot scopes and `AgentActivityOrb`. */
    val coolPearlDarkBase = floatArrayOf(0.70f, 0.75f, 0.84f)
    val coolPearlDarkCore = floatArrayOf(0.92f, 0.95f, 1.0f)

    data class Pearl(val you: FloatArray, val youCore: FloatArray, val agent: FloatArray, val agentCore: FloatArray)

    /** The pearl palette: warm for you, cool for the agent; cores are where a trace burns brightest. */
    fun pearlPalette(dark: Boolean): Pearl = if (dark) {
        Pearl(
            floatArrayOf(0.86f, 0.83f, 0.77f, 1f),
            floatArrayOf(0.98f, 0.96f, 0.92f, 1f),
            floatArrayOf(coolPearlDarkBase[0], coolPearlDarkBase[1], coolPearlDarkBase[2], 1f),
            floatArrayOf(coolPearlDarkCore[0], coolPearlDarkCore[1], coolPearlDarkCore[2], 1f),
        )
    } else {
        Pearl(
            floatArrayOf(0.62f, 0.53f, 0.40f, 1f),
            floatArrayOf(0.47f, 0.38f, 0.26f, 1f),
            floatArrayOf(0.40f, 0.47f, 0.58f, 1f),
            floatArrayOf(0.24f, 0.31f, 0.43f, 1f),
        )
    }
}

/**
 * Steps the scope's simulation at a fixed rate and draws the lit grid. A plain object, one per
 * mounted scope. Configuration and publication are main thread only; simulation and half-float
 * packing run on Default. The mutex covers both, so frames never advance the simulation or reuse
 * its buffer concurrently.
 */
class DotScopeRenderer private constructor() {
    private var simulation = DotScopeSimulation()
    private var lastFrame: Double? = null
    private val frameMutex = Mutex()
    private var clockGeneration = 0L // Main thread; snapshotted with each request.
    private var simulatedGeneration = -1L // Worker, under frameMutex.

    /** Dictation's window eases to new insets as the bar's buttons come and go. */
    private var insets: ScopeVector2? = null

    var mode: DotScopeMode = DotScopeMode.Preview(active = false)
    var isDark = true
    var isStill = false

    /** When a voice was last above [QUIET_LEVEL]. Worker, under frameMutex. */
    private var lastHeard = Double.NEGATIVE_INFINITY

    /** Nothing on screen moves faster than a slow breath: half the frame rate draws the same picture. */
    @Volatile
    var isQuiet = false
        private set

    private val shader: DotScopeShader? = newDotScopeShader()
    private val fallback = DotScopeFallback()
    private var grid: DotScopeGrid? = null
    private var field = FloatArray(0)
    private var bitmap: Bitmap? = null
    private var publishedBitmap: Bitmap? = null
    private var pixels: ByteBuffer? = null
    private var fallbackFrame: DotScopeFallbackFrame? = null
    private var hasFrame = false

    /** Draws the last rendered frame: the shader on API 33+, Canvas dots on older devices. */
    fun draw(scope: DrawScope) {
        if (!hasFrame) return
        val backend = shader
        if (backend != null) {
            scope.drawRect(backend.brush())
        } else {
            val frame = fallbackFrame ?: return
            fallback.draw(scope, frame)
        }
    }

    /** After a pause the scope resumes where it was instead of fast-forwarding. */
    fun resetClock() {
        clockGeneration++
    }

    private fun prepareGrid(pixelWidth: Int, pixelHeight: Int, scale: Float): DotScopeGrid? {
        if (pixelWidth < 1 || pixelHeight < 1 || scale <= 0f) return null
        val next = DotScopeGrid(pixelWidth = pixelWidth, pixelHeight = pixelHeight, scale = scale, requestedPitch = 3.5f)
        if (next != grid) {
            grid = next
            field = FloatArray(max(1, next.count) * 4)
            publishedBitmap = null
            if (shader != null) {
                val texture = createBitmap(next.columns, next.rows, Bitmap.Config.RGBA_F16, hasAlpha = true, colorSpace = ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB))
                bitmap = texture
                pixels = ByteBuffer.allocateDirect(next.columns * next.rows * 8).order(ByteOrder.nativeOrder())
            }
        }
        return grid
    }

    private data class FrameState(
        val live: Float, val glow: ScopeVector2, val breath: Float, val insets: ScopeVector2?,
    )

    /** One awaited request per display frame, not a queue of work that can outlive its view. */
    suspend fun render(nowSeconds: Double, pixelWidth: Int, pixelHeight: Int, scale: Float): Boolean {
        // Snapshot this surface before waiting for the previous frame. No worker reads Compose
        // state, a level source, or mutable main-thread configuration.
        val mode = mode
        val isStill = isStill
        val isDark = isDark
        val generation = clockGeneration
        val snapshot = if (isStill) VoiceAudioLevels.Snapshot(0f, 0f) else when (mode) {
            is DotScopeMode.Dictation -> mode.level.level().let { VoiceAudioLevels.Snapshot(it, it * 0.85f) }
            is DotScopeMode.Preview -> (if (mode.active) previewLevels(nowSeconds) else 0f to 0f)
                .let { VoiceAudioLevels.Snapshot(it.first, it.second) }
        }
        return frameMutex.withLock {
            if (generation != clockGeneration) return@withLock false
            val grid = prepareGrid(pixelWidth, pixelHeight, scale) ?: return@withLock false
            val state = withContext(Dispatchers.Default) {
                PerfTrace.section("dot_scope_compute") {
                    if (simulatedGeneration != generation) {
                        lastFrame = null
                        simulatedGeneration = generation
                    }
                    simulate(grid, nowSeconds, mode, isStill, snapshot)
                    if (shader != null) pack(grid)
                    FrameState(simulation.live, simulation.glow, simulation.breath, insets)
                }
            }
            // Cancellation of the owning LaunchedEffect prevents publication on return from
            // withContext. A handoff/reset also rejects an old surface's completed frame.
            if (generation != clockGeneration) return@withLock false
            PerfTrace.section("dot_scope_publish") {
                val backend = shader
                if (backend != null) {
                    pixels?.let { bitmap?.copyPixelsFromBuffer(it) }
                    if (bitmap !== publishedBitmap) {
                        backend.setInputBuffer(checkNotNull(bitmap))
                        publishedBitmap = bitmap
                    }
                    setUniforms(backend, grid, mode, isDark, state)
                } else {
                    val dictation = mode is DotScopeMode.Dictation
                    val eased = when (mode) {
                        is DotScopeMode.Preview -> null
                        is DotScopeMode.Dictation -> state.insets ?: ScopeVector2(mode.leadingInset, mode.trailingInset)
                    }
                    fallbackFrame = DotScopeFallbackFrame(
                        grid = grid,
                        field = field.copyOf(),
                        isDark = isDark,
                        dictation = dictation,
                        windowLeft = if (dictation) eased!!.x else DotScopeSimulation.windowInset,
                        windowRight = if (dictation) eased!!.y else 0f,
                        windowFade = if (dictation) 24f else DotScopeSimulation.windowFade,
                        live = state.live,
                        glowX = state.glow.x,
                        glowY = state.glow.y,
                        breath = state.breath,
                    )
                }
                hasFrame = true
            }
            true
        }
    }

    private fun simulate(
        grid: DotScopeGrid, nowSeconds: Double, mode: DotScopeMode, isStill: Boolean,
        snapshot: VoiceAudioLevels.Snapshot,
    ) {
        val target = when (mode) {
            is DotScopeMode.Preview -> ScopeVector2(DotScopeSimulation.windowInset, DotScopeSimulation.windowInset)
            is DotScopeMode.Dictation -> ScopeVector2(mode.leadingInset, mode.trailingInset)
        }
        if (isStill) {
            val connected = when (mode) {
                is DotScopeMode.Preview -> mode.active
                is DotScopeMode.Dictation -> true
            }
            simulation = DotScopeSimulation.still(connected)
            isQuiet = true
            insets = target
            simulation.windowInsets = target
        } else {
            val rawElapsed = (nowSeconds - (lastFrame ?: nowSeconds)).coerceIn(0.0, 0.1)
            // Real time here.
            val elapsed = rawElapsed
            lastFrame = nowSeconds
            val eased = insets?.let {
                val k = min(1f, elapsed.toFloat() * 12)
                ScopeVector2(it.x + (target.x - it.x) * k, it.y + (target.y - it.y) * k)
            } ?: target
            insets = eased
            simulation.windowInsets = eased
            val loudest: Float
            when (mode) {
                is DotScopeMode.Dictation -> {
                    loudest = snapshot.user
                    simulation.advance(elapsed, you = snapshot.user, agent = snapshot.assistant, connected = true)
                }
                is DotScopeMode.Preview -> {
                    val carrier = if (mode.active) 1f else 0f
                    // Connecting or disconnecting eases the carrier in and out.
                    loudest = if (abs(simulation.live - carrier) > 0.01f) 1f else max(snapshot.user, snapshot.assistant)
                    simulation.advance(elapsed, you = snapshot.user, agent = snapshot.assistant, connected = mode.active)
                }
            }
            if (loudest > QUIET_LEVEL) lastHeard = nowSeconds
            isQuiet = isQuiet(lastHeard = lastHeard, now = nowSeconds)
        }
        simulation.render(grid, field)
    }

    // The texture holds raw half-float bits (`Half.toHalf` → `putShort`), read by the shader as data.
    @SuppressLint("HalfFloat")
    private fun pack(grid: DotScopeGrid) {
        val buffer = pixels ?: return
        buffer.clear()
        val one = Half.toHalf(1f)
        for (n in 0 until grid.count) {
            val i = n * 4
            buffer.putShort(Half.toHalf(field[i]))
            buffer.putShort(Half.toHalf(field[i + 1]))
            buffer.putShort(Half.toHalf(field[i + 2]))
            buffer.putShort(one)
        }
        buffer.rewind()
    }

    private fun setUniforms(shader: DotScopeShader, grid: DotScopeGrid, mode: DotScopeMode, isDark: Boolean, state: FrameState) {
        val palette = DotScopePalette.pearlPalette(isDark)
        val isDictation: Boolean
        val window: FloatArray
        val bar = floatArrayOf(0f, grid.width, 0f, 0f)
        val shape = floatArrayOf(grid.height / 2, 0f, 0f, 0f)
        when (mode) {
            is DotScopeMode.Preview -> {
                isDictation = false
                window = floatArrayOf(DotScopeSimulation.windowInset, DotScopeSimulation.windowFade, 0f, 0f)
            }
            is DotScopeMode.Dictation -> {
                isDictation = true
                val eased = state.insets ?: ScopeVector2(mode.leadingInset, mode.trailingInset)
                window = floatArrayOf(eased.x, 24f, eased.y, 0f)
            }
        }
        val glow = state.glow
        shader.setFloatUniform("grid", grid.pitch, grid.columns.toFloat(), grid.rows.toFloat(), grid.scale)
        shader.setFloatUniform("origin", grid.originX, grid.originY, grid.width, grid.height)
        shader.setFloatUniform("state", state.live, if (isDark) 1f else 0f, 1f, 1f)
        shader.setFloatUniform("window", window)
        shader.setFloatUniform("glow", glow.x, glow.y, state.breath, state.live)
        shader.setFloatUniform("you", palette.you)
        shader.setFloatUniform("youCore", palette.youCore)
        shader.setFloatUniform("agent", if (isDictation) palette.you else palette.agent)
        shader.setFloatUniform("agentCore", if (isDictation) palette.youCore else palette.agentCore)
        shader.setFloatUniform("bar", bar)
        shader.setFloatUniform("shape", shape)
    }

    companion object {
        /**
         * Builds the shader once off the main thread, so the first scope (a held mic's bar) appears
         * at once. Android compiles AGSL lazily per program; this warms the process's shader cache,
         * at most once a launch.
         */
        fun prepare() {
            if (prepared) return
            prepared = true
            warmDotScopeShader()
        }

        @Volatile
        private var prepared = false

        const val QUIET_LEVEL = 0.02f

        /** Long enough for the last syllable's trails to fade. */
        const val QUIET_AFTER = 1.5

        /** Silent long enough that only the slow carrier moves. */
        fun isQuiet(lastHeard: Double, now: Double): Boolean = now - lastHeard > QUIET_AFTER

        /** Whether display frame [frame] draws: all of them, or every other one while quiet. */
        fun drawsFrame(isQuiet: Boolean, frame: Long): Boolean = !isQuiet || frame % 2 == 0L

        fun make(): DotScopeRenderer? = runCatching { DotScopeRenderer() }
            .onFailure { AppLog.voice.error("dot_scope_shader_failed type=${it.javaClass.simpleName}") }
            .getOrNull()

        /**
         * A 6.4 s exchange: you speak, a beat, the agent answers, a beat. Each voice is a
         * syllable-paced envelope, like speech rather than a tone.
         */
        fun previewLevels(time: Double): Pair<Float, Float> {
            val cycle = time % 6.4
            fun turn(start: Double, length: Double, seed: Double): Float {
                val t = cycle - start
                if (t <= 0 || t >= length) return 0f
                val edge = min(1.0, min(t / 0.25, (length - t) / 0.35))
                val syllables = abs(sin(time * 8.3 + seed)) * (0.55 + 0.45 * abs(sin(time * 3.1 + seed * 2)))
                return (edge * (0.18 + 0.62 * syllables)).toFloat()
            }
            return turn(0.2, 2.3, 0.7) to turn(2.9, 3.0, 2.1)
        }
    }
}

private data class DotScopeFallbackFrame(
    val grid: DotScopeGrid,
    val field: FloatArray,
    val isDark: Boolean,
    val dictation: Boolean,
    val windowLeft: Float,
    val windowRight: Float,
    val windowFade: Float,
    val live: Float,
    val glowX: Float,
    val glowY: Float,
    val breath: Float,
)

private class DotScopeFallback {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private val glowPath = Path()
    private val points = arrayOfNulls<FloatArray>(BUCKETS)
    private val counts = IntArray(BUCKETS)
    private val used = IntArray(BUCKETS)
    private var usedCount = 0
    private val rgb = IntArray(COLOR_LAYERS)
    private val radii = FloatArray(GEOMS * LAYERS)

    fun draw(scope: DrawScope, frame: DotScopeFallbackFrame) {
        begin()
        val grid = frame.grid
        val field = frame.field
        val palette = DotScopePalette.pearlPalette(frame.isDark)
        val you = palette.you
        val youCore = palette.youCore
        val agent = if (frame.dictation) palette.you else palette.agent
        val agentCore = if (frame.dictation) palette.youCore else palette.agentCore
        val pitch = grid.pitch
        val scale = grid.scale
        val width = grid.width
        val height = grid.height
        val r = height * 0.5f
        if (width <= 0f || height <= 0f || pitch <= 0f || scale <= 0f) return
        val glowYou: FloatArray
        val glowAgent: FloatArray
        if (frame.isDark) {
            glowYou = saturate3(mix3(you, youCore, 0.5f), 1.5f)
            glowAgent = saturate3(mix3(agent, agentCore, 0.5f), 1.5f)
        } else {
            glowYou = lighten(saturate3(you, 1.95f), 0.15f)
            glowAgent = lighten(saturate3(agent, 1.95f), 0.15f)
        }
        val glowRest = 0.05f * (0.6f + 0.4f * frame.breath) * frame.live
        val glowPeak = (if (frame.isDark) 0.3f else 0.19f) * 0.55f
        for (qP in 0 until LEVELS) {
            val p = qP.toFloat() / (LEVELS - 1)
            val coreP = p * p * 1.1f
            for (qFresh in 0 until FRESHES) {
                val fresh = qFresh.toFloat() / (FRESHES - 1)
                val core = coreP.coerceAtMost(0.9f) * (0.3f + 0.7f * fresh)
                val cyR = you[0] + (youCore[0] - you[0]) * core
                val cyG = you[1] + (youCore[1] - you[1]) * core
                val cyB = you[2] + (youCore[2] - you[2]) * core
                val caR = agent[0] + (agentCore[0] - agent[0]) * core
                val caG = agent[1] + (agentCore[1] - agent[1]) * core
                val caB = agent[2] + (agentCore[2] - agent[2]) * core
                for (qBlur in 0 until BLURS) {
                    val blur = if (qBlur == 0) 0.25f else 0.75f
                    val geom = geomIndex(qP, qFresh, qBlur)
                    val shrink = 1f + ((0.82f + 0.18f * fresh) - 1f) * smoothstep(0.03f, 0.2f, p)
                    val rad = (0.25f + 0.17f * p.coerceAtLeast(1e-5f).pow(0.6f)) * shrink * pitch * (1f + 0.35f * blur)
                    radii[geom * LAYERS] = rad * 2f
                    radii[geom * LAYERS + 1] = (rad + 0.32f * pitch) * 2f
                    for (qOwn in 0 until OWNS) {
                        val own = qOwn.toFloat() / (OWNS - 1)
                        val mr = caR + (cyR - caR) * own + (cyR - caR) * (own - 0.5f) * 0.4f
                        val mg = caG + (cyG - caG) * own + (cyG - caG) * (own - 0.5f) * 0.4f
                        val mb = caB + (cyB - caB) * own + (cyB - caB) * (own - 0.5f) * 0.4f
                        rgb[geom * OWNS + qOwn] = android.graphics.Color.rgb(
                            (mr.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255),
                            (mg.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255),
                            (mb.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255),
                        ) and 0x00FFFFFF
                    }
                }
            }
        }
        val leftInset = frame.windowLeft
        val rightInset = if (frame.windowRight > 0f) frame.windowRight else frame.windowLeft
        val leftFade = max(frame.windowFade, 1f)
        val rightFade = max(frame.windowFade, 1f)
        val top = if (frame.isDark) 0.96f else 1f
        val a0Factor = if (frame.isDark) 0.06f else 0.075f
        val exponentBase = if (frame.isDark) 0.9f else 0.75f
        val shapeRadius = height * 0.5f
        val cols = grid.columns
        val rows = grid.rows
        for (row in 0 until rows) {
            val cy = grid.originY + (row + 0.5f) * pitch
            val ptY = cy / scale
            val dy = ptY - r
            val yn = abs(dy) / r
            for (col in 0 until cols) {
                val cx = grid.originX + (col + 0.5f) * pitch
                val ptX = cx / scale
                val capEnd = max(abs(ptX - width * 0.5f) - (width * 0.5f - shapeRadius), 0f)
                val cap = shapeRadius - sqrt(capEnd * capEnd + dy * dy)
                val mask = smoothstep(2f, 6.5f, cap)
                if (mask <= 0f) continue
                val tL = ((ptX - leftInset) / leftFade).coerceIn(0f, 1f)
                val tR = (((width - ptX) - rightInset) / rightFade).coerceIn(0f, 1f)
                val tWindow = min(tL, tR)
                val win = tWindow * tWindow * (3f - 2f * tWindow)
                if (win <= 0f) continue
                val base = (row * cols + col) * 4
                val iu = field[base]
                val ia = field[base + 1]
                val fresh = field[base + 2].coerceIn(0f, 1f)
                val tot = iu + ia
                val p = (1f - (1f - min(iu, 1f)) * (1f - min(ia, 1f))).coerceIn(0f, 1f)
                val ratio = iu / max(tot, 1e-4f)
                val side = 1f - smoothstep(0.42f, 0.58f, ptX / width)
                val ownValue = side + (ratio - side) * smoothstep(0.02f, 0.12f, tot)
                val a0 = a0Factor * (1f - 0.7f * smoothstep(0.35f, 0.95f, yn)) * (0.5f + 0.5f * frame.live)
                val exponent = exponentBase * (1.4f - 0.4f * fresh)
                val alphaBase = a0 + (top - a0) * p.coerceAtLeast(1e-5f).pow(exponent)
                val alpha = (alphaBase * mask * win).coerceIn(0f, 1f)
                val blur = 1f - win
                val qP = (p * (LEVELS - 1) + 0.5f).toInt().coerceIn(0, LEVELS - 1)
                val qFresh = (fresh * (FRESHES - 1) + 0.5f).toInt().coerceIn(0, FRESHES - 1)
                val qBlur = if (blur > 0.5f) 1 else 0
                val qOwn = (ownValue.coerceIn(0f, 1f) * (OWNS - 1) + 0.5f).toInt().coerceIn(0, OWNS - 1)
                val colorIdx = geomIndex(qP, qFresh, qBlur) * OWNS + qOwn
                val qA = (alpha * ALPHA_LEVELS + 0.5f).toInt().coerceIn(0, ALPHA_LEVELS)
                if (qA > 0) add(((colorIdx * LAYERS) * ALPHA_BUCKETS) + qA, cx, cy)
                val halo = if (p > 0.05f) 0.22f * p * p * 0.35f * mask * win else 0f
                val qHalo = (halo * ALPHA_LEVELS + 0.5f).toInt().coerceIn(0, ALPHA_LEVELS)
                if (qHalo > 0) add(((colorIdx * LAYERS + 1) * ALPHA_BUCKETS) + qHalo, cx, cy)
            }
        }
        scope.drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            drawGlow(native, grid, frame, glowYou, glowAgent, frame.glowX + glowRest, frame.glowY + glowRest, glowPeak)
            for (pass in 0..1) {
                for (i in 0 until usedCount) {
                    val bucket = used[i]
                    val layerIdx = bucket / ALPHA_BUCKETS
                    val haloLayer = layerIdx and 1
                    if ((pass == 0 && haloLayer == 0) || (pass == 1 && haloLayer == 1)) continue
                    val count = counts[bucket]
                    if (count <= 0) continue
                    val arr = points[bucket] ?: continue
                    val qA = bucket - layerIdx * ALPHA_BUCKETS
                    val colorIdx = layerIdx shr 1
                    val geom = colorIdx / OWNS
                    paint.color = (rgb[colorIdx] and 0x00FFFFFF) or (((qA * 255 + ALPHA_LEVELS / 2) / ALPHA_LEVELS) shl 24)
                    paint.strokeWidth = radii[geom * LAYERS + haloLayer]
                    native.drawPoints(arr, 0, count, paint)
                }
            }
        }
    }

    private fun drawGlow(
        native: android.graphics.Canvas,
        grid: DotScopeGrid,
        frame: DotScopeFallbackFrame,
        you: FloatArray,
        agent: FloatArray,
        gUser: Float,
        gAgent: Float,
        peak: Float,
    ) {
        val width = grid.width
        val height = grid.height
        val scale = grid.scale
        if (width <= 0f || height <= 0f || scale <= 0f || peak <= 0f) return
        val gu = max(0f, gUser)
        val ga = max(0f, gAgent)
        val alphaU = min(1f, gu) * peak
        val alphaA = min(1f, ga) * peak
        if (alphaU <= 1f / 255f && alphaA <= 1f / 255f) return
        val wPx = width * scale
        val hPx = height * scale
        val rDp = height * 0.5f
        val cy = hPx * 0.5f
        val centre = 28f * scale
        val sxU = (34f + 36f * gu) * scale
        val sxA = (34f + 36f * ga) * scale
        val syBase = 0.42f * rDp * scale
        val syU = syBase * (0.85f + 0.15f * gu)
        val syA = syBase * (0.85f + 0.15f * ga)
        val radiusPx = min(rDp, width * 0.5f) * scale
        glowPath.reset()
        glowPath.addRoundRect(RectF(0f, 0f, wPx, hPx), radiusPx, radiusPx, Path.Direction.CW)
        val saved = native.save()
        native.clipPath(glowPath)
        val layer = native.saveLayer(0f, 0f, wPx, hPx, null)
        drawLobe(native, centre, cy, sxU, syU, alphaU, you)
        drawLobe(native, wPx - centre, cy, sxA, syA, alphaA, agent)
        val fade = max(frame.windowFade, 1f)
        val rightInset = if (frame.windowRight > 0f) frame.windowRight else frame.windowLeft
        applyMask(native, width, wPx, hPx, true, frame.windowLeft, fade)
        applyMask(native, width, wPx, hPx, false, rightInset, fade)
        native.restoreToCount(layer)
        native.restoreToCount(saved)
    }

    private fun drawLobe(
        native: android.graphics.Canvas,
        cx: Float,
        cy: Float,
        sx: Float,
        sy: Float,
        alpha: Float,
        color: FloatArray,
    ) {
        if (sx <= 0f || sy <= 0f || alpha <= 0.0005f) return
        val radius = 3.2f * sx
        val stops = floatArrayOf(0f, 0.3125f, 0.625f, 0.9375f, 1f)
        val falloff = floatArrayOf(1f, 0.6065f, 0.1353f, 0.0111f, 0f)
        val colors = IntArray(5) { i -> argb(alpha * falloff[i], color[0], color[1], color[2]) }
        glowPaint.shader = RadialGradient(0f, 0f, radius, colors, stops, Shader.TileMode.CLAMP)
        glowPaint.alpha = 255
        val saved = native.save()
        native.translate(cx, cy)
        native.scale(1f, sy / sx)
        native.drawCircle(0f, 0f, radius, glowPaint)
        native.restoreToCount(saved)
        glowPaint.shader = null
    }

    private fun applyMask(
        native: android.graphics.Canvas,
        widthDp: Float,
        wPx: Float,
        hPx: Float,
        fromLeft: Boolean,
        inset: Float,
        fade: Float,
    ) {
        if (widthDp <= 0f || wPx <= 0f) return
        fun alphaAt(xPt: Float): Float {
            val t = ((if (fromLeft) xPt - inset else (widthDp - xPt) - inset) / fade).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
        val candidates = floatArrayOf(
            0f,
            if (fromLeft) inset else widthDp - inset,
            if (fromLeft) inset + fade * 0.5f else widthDp - inset - fade * 0.5f,
            if (fromLeft) inset + fade else widthDp - inset - fade,
            widthDp,
        )
        val xs = candidates.map { it.coerceIn(0f, widthDp) }.distinct().sorted()
        if (xs.size < 2) return
        val positions = FloatArray(xs.size) { i -> xs[i] / widthDp }
        val colors = IntArray(xs.size) { i -> argb(alphaAt(xs[i]), 1f, 1f, 1f) }
        maskPaint.shader = LinearGradient(0f, 0f, wPx, 0f, colors, positions, Shader.TileMode.CLAMP)
        maskPaint.alpha = 255
        native.drawRect(0f, 0f, wPx, hPx, maskPaint)
        maskPaint.shader = null
    }

    private fun mix3(a: FloatArray, b: FloatArray, t: Float): FloatArray =
        FloatArray(3) { i -> a[i] + (b[i] - a[i]) * t }

    private fun saturate3(c: FloatArray, k: Float): FloatArray {
        val l = c[0] * 0.299f + c[1] * 0.587f + c[2] * 0.114f
        return FloatArray(3) { i -> (l + (c[i] - l) * k).coerceIn(0f, 1f) }
    }

    private fun lighten(c: FloatArray, t: Float): FloatArray =
        FloatArray(3) { i -> c[i] + (1f - c[i]) * t }

    private fun argb(alpha: Float, r: Float, g: Float, b: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        val rr = (r.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        val gg = (g.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        val bb = (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        return android.graphics.Color.argb(a, rr, gg, bb)
    }

    private fun begin() {
        for (i in 0 until usedCount) counts[used[i]] = 0
        usedCount = 0
    }

    private fun add(bucket: Int, x: Float, y: Float) {
        var array = points[bucket]
        var count = counts[bucket]
        if (count == 0) {
            used[usedCount++] = bucket
            if (array == null) {
                array = FloatArray(32)
                points[bucket] = array
            }
        }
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

    private fun geomIndex(qP: Int, qFresh: Int, qBlur: Int): Int = (qP * FRESHES + qFresh) * BLURS + qBlur

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private companion object {
        const val LEVELS = 8
        const val FRESHES = 3
        const val BLURS = 2
        const val GEOMS = LEVELS * FRESHES * BLURS
        const val OWNS = 8
        const val COLOR_LAYERS = GEOMS * OWNS
        const val LAYERS = 2
        const val ALPHA_LEVELS = 12
        const val ALPHA_BUCKETS = ALPHA_LEVELS + 1
        const val BUCKETS = COLOR_LAYERS * LAYERS * ALPHA_BUCKETS
    }
}
