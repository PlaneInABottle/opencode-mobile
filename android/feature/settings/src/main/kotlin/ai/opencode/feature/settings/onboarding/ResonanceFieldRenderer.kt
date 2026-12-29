package ai.opencode.feature.settings.onboarding

import ai.opencode.core.tuning.AnimationTimeScale
import ai.opencode.core.tuning.TunableSpring
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * A spring in duration and bounce (ω = 2π / duration, ζ = 1 − bounce), stepped at a fixed 480 Hz:
 * a new target keeps the position and velocity it has.
 */
internal class ResonanceSpring(var value: Double) {
    var velocity: Double = 0.0
    var target: Double = value

    val isAtRest: Boolean get() = value == target && velocity == 0.0

    fun step(dt: Double, spring: TunableSpring) {
        step(dt, spring.duration.value, spring.bounce.value)
    }

    fun step(dt: Double, duration: Double, bounce: Double) {
        if (isAtRest) return
        val omega = 2 * PI / max(duration, 0.02)
        val zeta = max(0.05, 1 - bounce)
        var remaining = dt
        val h = 1.0 / 480
        while (remaining > 1e-9) {
            val step = min(h, remaining)
            val acceleration = -omega * omega * (value - target) - 2 * zeta * omega * velocity
            velocity += acceleration * step
            value += velocity * step
            remaining -= step
        }
        if (abs(value - target) < 1e-4 && abs(velocity) < 1e-3) snap()
    }

    fun snap() {
        value = target
        velocity = 0.0
    }
}

/**
 * Springs the field's channels toward the scene and draws it: [ResonanceFieldCells] lights the
 * lattice, the ground shader paints behind it, the needles go in one batch of vertices, and the
 * mark shader draws over them. A plain object, used on the main thread.
 */
internal class ResonanceFieldRenderer {
    var isDark = true
    var reduceMotion = false
    var input: ResonanceFieldInput? = null

    private var state = ResonanceFieldState.idle
    private var enterPairing = -1000.0
    private var enterConnected = -1000.0
    private var enterError = -1000.0
    private val weights = arrayOf(ResonanceSpring(1.0), ResonanceSpring(0.0), ResonanceSpring(0.0), ResonanceSpring(0.0))
    private val mkX = ResonanceSpring(195.0)
    private val mkY = ResonanceSpring(262.0)
    private val vis = ResonanceSpring(0.0)
    private val bx = ResonanceSpring(2.0 * MU)
    private val by = ResonanceSpring(2.5 * MU)
    private val over = ResonanceSpring(0.0)
    private val maskRadius = ResonanceSpring(70.0)
    private val maskTop = ResonanceSpring(58.0)
    private val maskBottom = ResonanceSpring(492.0)
    private val other = ResonanceSpring(0.0)
    private val fin = ResonanceSpring(0.0)
    private val prog = ResonanceSpring(0.0)
    private val press = ResonanceSpring(0.0)
    private val theme = ResonanceSpring(1.0)
    private var dir = 1.0
    private var progress = 0.0
    private var progressChanged = 0.0
    private var markPhase = 0.0
    private var computerPhase = 0.0
    private var breathPhase = 0.0
    private var fingerX = 195.0
    private var fingerY = 400.0
    private var clock = 0.0
    private var hasStarted = false
    private var lastFrame = Double.NaN
    private var highContrast = false

    private val rippleX = DoubleArray(ResonanceFieldCells.MAX_RIPPLES)
    private val rippleY = DoubleArray(ResonanceFieldCells.MAX_RIPPLES)
    private val rippleTime = DoubleArray(ResonanceFieldCells.MAX_RIPPLES)
    private val rippleAmplitude = DoubleArray(ResonanceFieldCells.MAX_RIPPLES)
    private var rippleCount = 0
    private val wakeX = DoubleArray(ResonanceFieldCells.MAX_WAKE)
    private val wakeY = DoubleArray(ResonanceFieldCells.MAX_WAKE)
    private val wakeCos = DoubleArray(ResonanceFieldCells.MAX_WAKE)
    private val wakeSin = DoubleArray(ResonanceFieldCells.MAX_WAKE)
    private val wakeTime = DoubleArray(ResonanceFieldCells.MAX_WAKE)
    private val wakeWeight = DoubleArray(ResonanceFieldCells.MAX_WAKE)
    private var wakeCount = 0

    private val frames = arrayOf(ResonanceFieldFrame(), ResonanceFieldFrame())
    private var shown = frames[0]
    private var worker: ResonanceFieldWorker? = null
    private val needlePaint = Paint()
    private val shader: ResonanceFieldShader? = newResonanceFieldShader()
    private val fallback = ResonanceFieldFallback()

    /**
     * Reduce Motion stops time; a field whose springs have settled and whose finger is up draws
     * only when the scene changes. Without it the field breathes and never settles.
     */
    val isSettled: Boolean
        get() {
            if (!hasStarted || !reduceMotion || input?.isDown == true) return false
            for (weight in weights) if (!weight.isAtRest) return false
            return mkX.isAtRest && mkY.isAtRest && vis.isAtRest && bx.isAtRest && by.isAtRest &&
                over.isAtRest && maskRadius.isAtRest && maskTop.isAtRest && maskBottom.isAtRest &&
                other.isAtRest && fin.isAtRest && prog.isAtRest && press.isAtRest && theme.isAtRest
        }

    fun resetClock() {
        lastFrame = Double.NaN
    }

    /** Applies the scene and steps the simulation to [now] (seconds). */
    fun advance(scene: ResonanceFieldScene, now: Double) {
        apply(scene)
        val input = input
        if (input != null) {
            fingerX = input.fingerX
            fingerY = input.fingerY
            press.target = input.pressTarget
            drainTouches(input)
        }
        if (!hasStarted) {
            hasStarted = true
            lastFrame = now
            theme.snap()
            return
        }
        val last = if (lastFrame.isNaN()) now else lastFrame
        val dt = AnimationTimeScale.shared.scaledDelta(min(0.05, max(now - last, 0.0)))
        lastFrame = now
        clock += dt
        update(dt, if (reduceMotion) 0.0 else 1.0)
    }

    private fun apply(scene: ResonanceFieldScene) {
        mkX.target = scene.mark.x.toDouble()
        mkY.target = scene.mark.y.toDouble()
        maskRadius.target = scene.radius.toDouble()
        maskTop.target = scene.maskTop.toDouble()
        maskBottom.target = scene.maskBottom.toDouble()
        val live = scene.isLive
        vis.target = if (live) 0.0 else 1.0
        over.target = if (live) 1.0 else 0.0
        bx.target = if (live) 56.0 else 2.0 * MU
        by.target = if (live) 56.0 else 2.5 * MU
        fin.target = if (live) 124.0 else 0.0
        dir = if (live) -1.0 else 1.0
        other.target = if (scene.showsComputer) 1.0 else 0.0
        theme.target = if (isDark) 1.0 else 0.0
        highContrast = scene.highContrast
        if (scene.state != state) {
            state = scene.state
            for (index in weights.indices) weights[index].target = if (index == state.ordinal) 1.0 else 0.0
            when (state) {
                ResonanceFieldState.idle -> Unit
                ResonanceFieldState.pairing -> enterPairing = clock
                ResonanceFieldState.connected -> enterConnected = clock
                ResonanceFieldState.error -> enterError = clock
            }
        }
        if (scene.progress != progress) {
            progress = scene.progress
            progressChanged = clock
        }
    }

    private fun update(dt: Double, calm: Double) {
        for (weight in weights) weight.step(dt, ResonanceTunables.blend)
        press.step(dt, ResonanceTunables.press)
        other.step(dt, ResonanceTunables.glide)
        fin.step(dt, ResonanceTunables.glide)
        prog.target = progressTarget()
        prog.step(dt, ResonanceTunables.lock)
        mkX.step(dt, ResonanceTunables.glide)
        mkY.step(dt, ResonanceTunables.glide)
        vis.step(dt, ResonanceTunables.glide)
        bx.step(dt, ResonanceTunables.glide)
        by.step(dt, ResonanceTunables.glide)
        over.step(dt, ResonanceTunables.glide)
        maskRadius.step(dt, ResonanceTunables.glide)
        maskTop.step(dt, ResonanceTunables.glide)
        maskBottom.step(dt, ResonanceTunables.glide)
        theme.step(dt, ResonanceTunables.glide)

        val wi = max(weights[0].value, 0.0)
        val wp = max(weights[1].value, 0.0)
        val lock = lock()
        val omega = (1.25 * wi + 3.3 * wp + 0.2) * dir * calm
        markPhase = (markPhase + omega * dt) % (TAU * 100)
        computerPhase += omega * (1 + 0.26 * (1 - lock)) * dt
        var gap = (markPhase - computerPhase) % TAU
        if (gap > PI) gap -= TAU else if (gap < -PI) gap += TAU
        computerPhase += gap * min(1.0, 4 * lock * lock * dt)
        breathPhase = (breathPhase + 1.05 * calm * dt) % TAU

        var kept = 0
        for (index in 0 until rippleCount) {
            if (clock - rippleTime[index] >= 4.5) continue
            copyRipple(index, kept)
            kept++
        }
        rippleCount = kept
        kept = 0
        for (index in 0 until wakeCount) {
            if (clock - wakeTime[index] >= 5) continue
            copyWake(index, kept)
            kept++
        }
        wakeCount = kept
    }

    private fun lock(): Double {
        val p = prog.value.coerceIn(0.0, 1.0)
        return p * p * (3 - 2 * p)
    }

    /** While pairing waits, the lock creeps toward its next step so the field never sits still between them. */
    private fun progressTarget(): Double {
        if (progress <= 0 || progress >= 1) return progress
        val creep = ResonanceTunables.progressCreep.value * (1 - exp(-(clock - progressChanged) / 2.5))
        return min(1.0, progress + creep)
    }

    private fun drainTouches(input: ResonanceFieldInput) {
        for (index in 0 until input.pendingCount) {
            val x = input.pendingX[index].toDouble()
            val y = input.pendingY[index].toDouble()
            if (input.pendingKind[index] == ResonanceFieldInput.RIPPLE) {
                if (rippleCount == ResonanceFieldCells.MAX_RIPPLES) {
                    for (k in 1 until rippleCount) copyRipple(k, k - 1)
                    rippleCount--
                }
                rippleX[rippleCount] = x
                rippleY[rippleCount] = y
                rippleTime[rippleCount] = clock
                rippleAmplitude[rippleCount] = input.pendingA[index].toDouble()
                rippleCount++
            } else {
                if (wakeCount == ResonanceFieldCells.MAX_WAKE) {
                    for (k in 1 until wakeCount) copyWake(k, k - 1)
                    wakeCount--
                }
                val angle = input.pendingA[index].toDouble()
                wakeX[wakeCount] = x
                wakeY[wakeCount] = y
                wakeCos[wakeCount] = kotlin.math.cos(2 * angle)
                wakeSin[wakeCount] = kotlin.math.sin(2 * angle)
                wakeTime[wakeCount] = clock
                wakeWeight[wakeCount] = input.pendingB[index].toDouble()
                wakeCount++
            }
        }
        input.pendingCount = 0
    }

    private fun copyRipple(from: Int, to: Int) {
        rippleX[to] = rippleX[from]
        rippleY[to] = rippleY[from]
        rippleTime[to] = rippleTime[from]
        rippleAmplitude[to] = rippleAmplitude[from]
    }

    private fun copyWake(from: Int, to: Int) {
        wakeX[to] = wakeX[from]
        wakeY[to] = wakeY[from]
        wakeCos[to] = wakeCos[from]
        wakeSin[to] = wakeSin[from]
        wakeTime[to] = wakeTime[from]
        wakeWeight[to] = wakeWeight[from]
    }

    /** What the frame leaves under the finger, for the touch channel's haptics. */
    private fun publishProbe() {
        val probe = input?.published ?: return
        probe.markX = mkX.value
        probe.markY = mkY.value
        probe.halfWidth = bx.value
        probe.halfHeight = by.value
        probe.pitch = PITCH
        probe.phase = markPhase
        probe.radius = maskRadius.value
        probe.top = maskTop.value
        probe.bottom = maskBottom.value
        probe.isSet = true
    }

    /** Fills the cell pass's uniforms from the springs. */
    fun prepareCells(c: ResonanceFieldCells) {
        val calm = if (reduceMotion) 0.0 else 1.0
        c.time = (clock * calm).toFloat()
        c.markX = mkX.value.toFloat()
        c.markY = mkY.value.toFloat()
        c.wi = weights[0].value.toFloat()
        c.wp = weights[1].value.toFloat()
        c.wc = weights[2].value.toFloat()
        c.we = weights[3].value.toFloat()
        c.sincePairing = min(clock - enterPairing, 1000.0).toFloat()
        c.sinceConnected = min(clock - enterConnected, 1000.0).toFloat()
        c.sinceError = min(clock - enterError, 1000.0).toFloat()
        c.markPhase = markPhase.toFloat()
        c.computerPhase = (computerPhase % (TAU * 100)).toFloat()
        c.breathPhase = breathPhase.toFloat()
        c.lock = lock().toFloat()
        c.halfX = bx.value.toFloat()
        c.halfY = by.value.toFloat()
        c.computerX = (mkX.value + 176).toFloat()
        c.computerY = (mkY.value - 396).toFloat()
        c.computer = other.value.coerceIn(0.0, 1.0).toFloat()
        c.radius = maskRadius.value.toFloat()
        c.top = maskTop.value.toFloat()
        c.bottom = maskBottom.value.toFloat()
        c.fingerX = fingerX.toFloat()
        c.fingerY = fingerY.toFloat()
        c.press = max(press.value, 0.0).toFloat()
        c.viewfinder = max(fin.value, 0.0).toFloat()
        c.highContrast = if (highContrast) 1f else 0f
        for (index in 0 until rippleCount) {
            c.rippleX[index] = rippleX[index].toFloat()
            c.rippleY[index] = rippleY[index].toFloat()
            c.rippleAge[index] = (clock - rippleTime[index]).toFloat()
            c.rippleAmplitude[index] = rippleAmplitude[index].toFloat()
        }
        c.rippleCount = rippleCount
        for (index in 0 until wakeCount) {
            val age = clock - wakeTime[index]
            val weight = wakeWeight[index] * min(1.0, age / 0.08) * exp(-age / 1.1)
            c.wakeX[index] = wakeX[index].toFloat()
            c.wakeY[index] = wakeY[index].toFloat()
            c.wakeC[index] = (wakeCos[index] * weight).toFloat()
            c.wakeS[index] = (wakeSin[index] * weight).toFloat()
        }
        c.wakeCount = wakeCount
    }

    /** Fills [frame] with this moment's uniforms, for a [width] × [height] dp field. */
    fun prepare(frame: ResonanceFieldFrame, width: Float, height: Float, density: Float) {
        prepareCells(frame.cells)
        frame.width = width
        frame.height = height
        frame.density = density
        frame.dark = theme.value.coerceIn(0.0, 1.0).toFloat()
        frame.over = over.value.coerceIn(0.0, 1.0).toFloat()
        frame.visible = vis.value.coerceIn(0.0, 1.0).toFloat()
    }

    /**
     * Steps to [now] and draws a [width] × [height] px field at [density] px per dp. While the
     * field moves, the lattice for the next frame is lit on a worker thread as this one draws, so
     * the needles, mark and ground show one frame together, a frame behind the springs. Under
     * Reduce Motion, on the first frame and on a resize it's lit here instead.
     */
    fun draw(
        canvas: Canvas,
        scene: ResonanceFieldScene,
        now: Double,
        width: Float,
        height: Float,
        density: Float,
    ) {
        if (density <= 0f || width <= density || height <= density) return
        advance(scene, now)
        publishProbe()
        val w = width / density
        val h = height / density

        val built = worker?.take()
        if (built != null) shown = built
        val spare = if (shown === frames[0]) frames[1] else frames[0]
        val current = shown
        val synchronous = reduceMotion || !current.hasContent || current.width != w || current.height != h || current.density != density
        if (synchronous) {
            val worker = worker
            if (worker == null || worker.isIdle) {
                prepare(spare, w, h, density)
                spare.build()
                shown = spare
            }
        } else {
            val worker = worker ?: ResonanceFieldWorker().also {
                it.start()
                worker = it
            }
            if (worker.isIdle) {
                prepare(spare, w, h, density)
                worker.submit(spare)
            }
        }
        val frame = shown
        if (frame.hasContent) drawFrame(canvas, frame, width, height)
    }

    /** Stops the worker thread. */
    fun release() {
        worker?.shutdown()
        worker = null
    }

    private fun drawFrame(canvas: Canvas, frame: ResonanceFieldFrame, width: Float, height: Float) {
        val backend = shader
        if (frame.over < 1f) {
            if (backend != null) backend.drawGround(canvas, frame, width, height)
            else fallback.drawGround(canvas, frame, width, height)
        }

        if (frame.vertexCount > 0) {
            canvas.drawVertices(
                Canvas.VertexMode.TRIANGLE_STRIP,
                frame.vertexCount * 2,
                frame.verts,
                0,
                null,
                0,
                frame.colors,
                0,
                null,
                0,
                0,
                needlePaint,
            )
        }

        val markAlpha = frame.visible * (1f - frame.over)
        if (markAlpha > 0.002f) {
            if (backend != null) backend.drawMark(canvas, frame, width, height)
            else fallback.drawMark(canvas, frame, width, height)
        }
    }

    companion object {
        private const val TAU = 2 * PI
        const val MU = ResonanceGeometry.MARK_UNIT.toDouble()
        const val PITCH = MU / 3
        const val MARK_GLOW = 150f
    }
}

private class ResonanceFieldFallback {
    private val groundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    fun drawGround(canvas: Canvas, frame: ResonanceFieldFrame, width: Float, height: Float) {
        if (frame.over >= 1f) return
        val k = frame.density
        val dark = frame.dark
        val wc = ResonanceFieldCells.sat(frame.cells.wc)
        val we = ResonanceFieldCells.sat(frame.cells.we)
        val vis = frame.visible
        val groundAlpha = (1f - frame.over).coerceIn(0f, 1f)
        val clipped = groundAlpha < 0.999f
        val layer = if (clipped) canvas.saveLayerAlpha(0f, 0f, width, height, (groundAlpha * 255f + 0.5f).toInt().coerceIn(0, 255)) else -1
        groundPaint.shader = null
        groundPaint.style = Paint.Style.FILL
        groundPaint.alpha = 255
        groundPaint.color = argb(1f, frame.paperR, frame.paperG, frame.paperB)
        canvas.drawRect(0f, 0f, width, height, groundPaint)
        if (vis > 0.001f) {
            val poolR = mix(0.03f, 0.040f, dark) * (1f + 0.5f * wc) * vis
            val poolG = mix(0.03f, 0.040f, dark) * (1f + 0.5f * wc) * vis
            val poolB = mix(0.028f, 0.046f, dark) * (1f + 0.5f * wc) * vis
            val emberMix = we * mix(0.05f, 0.035f, dark)
            val centerR = mix(frame.paperR + poolR, frame.emberR, emberMix)
            val centerG = mix(frame.paperG + poolG, frame.emberG, emberMix)
            val centerB = mix(frame.paperB + poolB, frame.emberB, emberMix)
            val stops = floatArrayOf(1f, 0.57f, 0.106f, 0.0064f, 0f)
            val colors = IntArray(5) { i -> argb(stops[i] * vis, centerR, centerG, centerB) }
            val cx = frame.cells.markX * k
            val cy = frame.cells.markY * k
            val radius = 3f * 165f * k
            groundPaint.shader = RadialGradient(
                cx, cy, radius, colors, floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f), Shader.TileMode.CLAMP,
            )
            groundPaint.color = android.graphics.Color.WHITE
            groundPaint.alpha = 255
            canvas.drawRect(0f, 0f, width, height, groundPaint)
            groundPaint.shader = null
        }
        if (clipped) canvas.restoreToCount(layer)
    }

    fun drawMark(canvas: Canvas, frame: ResonanceFieldFrame, width: Float, height: Float) {
        val c = frame.cells
        val k = frame.density
        val markAlpha = (frame.visible * (1f - frame.over)).coerceIn(0f, 1f)
        if (markAlpha <= 0.002f) return
        val dark = frame.dark
        val wp = ResonanceFieldCells.sat(c.wp)
        val wc = ResonanceFieldCells.sat(c.wc)
        val we = ResonanceFieldCells.sat(c.we)
        val tc = c.sinceConnected
        val te = c.sinceError
        val breath = c.breathPhase
        val phase = c.markPhase
        val mu = ResonanceFieldRenderer.MU.toFloat()
        val uu = mu * (1f + 0.03f * wc * exp((-tc * 6f).toDouble()).toFloat() * sin(tc * 15f))
        val offX = we * 3f * exp((-te * 7f).toDouble()).toFloat() * sin(te * 36f)
        val cx = (c.markX + offX) * k
        val cy = c.markY * k
        val halfW = 2f * uu * k
        val halfH = 2.5f * uu * k
        val flash = exp((-tc * 1.4f).toDouble()).toFloat()
        val bloomAlpha = (wc * (0.085f + 0.2f * flash) * markAlpha).coerceIn(0f, 1f)
        drawGlow(canvas, cx, cy, 4.5f * uu * k, mix(1f, 0.92f, dark), mix(1f, 0.93f, dark), 1f, bloomAlpha)
        drawGlow(canvas, cx, cy, 4f * uu * k, frame.emberR, frame.emberG, frame.emberB, (we * 0.12f * markAlpha).coerceIn(0f, 1f))
        drawGlow(canvas, cx, cy, (3f * mu + 21f) * k, 1f, 1f, 1f, (0.05f * dark * markAlpha).coerceIn(0f, 1f))

        val rest = mix(0.80f, 0.30f, dark) * (1f + 0.05f * sin(breath))
        val silver = mix(0.42f, 0.72f, dark)
        val pbreath = 0.48f + 0.42f * (0.5f + 0.5f * sin(phase * 1.1f))
        val lit = mix(0.067f, 1f, dark)
        var gray = mix(rest, silver, wp * pbreath)
        gray = mix(gray, lit, wc)
        val emberScale = 0.94f + 0.06f * sin(breath * 1.6f)
        val blockR = mix(gray, frame.emberR * emberScale, we)
        val blockG = mix(gray, frame.emberG * emberScale, we)
        val blockB = mix(gray, frame.emberB * emberScale, we)
        markPaint.shader = null
        markPaint.style = Paint.Style.FILL
        markPaint.alpha = 255
        markPaint.color = argb(markAlpha, blockR, blockG, blockB)
        canvas.drawRect(cx - uu * k, cy - 0.5f * uu * k, cx + uu * k, cy + 1.5f * uu * k, markPaint)

        val topR = mix(mix(0.118f, 0.972f, dark), mix(0.26f, 0.70f, dark), wc * 0.6f)
        val topG = mix(mix(0.118f, 0.972f, dark), mix(0.26f, 0.70f, dark), wc * 0.6f)
        val topB = mix(mix(0.129f, 0.98f, dark), mix(0.28f, 0.73f, dark), wc * 0.6f)
        val bottomR = mix(mix(0.067f, 0.875f, dark), mix(0.26f, 0.70f, dark), wc * 0.6f)
        val bottomG = mix(mix(0.067f, 0.875f, dark), mix(0.26f, 0.70f, dark), wc * 0.6f)
        val bottomB = mix(mix(0.075f, 0.9f, dark), mix(0.28f, 0.73f, dark), wc * 0.6f)
        path.reset()
        path.fillType = Path.FillType.EVEN_ODD
        path.addRect(cx - halfW, cy - halfH, cx + halfW, cy + halfH, Path.Direction.CW)
        path.addRect(cx - uu * k, cy - 1.5f * uu * k, cx + uu * k, cy + 1.5f * uu * k, Path.Direction.CW)
        markPaint.shader = LinearGradient(
            0f, cy - halfH, 0f, cy + halfH,
            argb(markAlpha, topR, topG, topB), argb(markAlpha, bottomR, bottomG, bottomB),
            Shader.TileMode.CLAMP,
        )
        markPaint.alpha = 255
        canvas.drawPath(path, markPaint)
        markPaint.shader = null
        markPaint.color = argb(markAlpha, mix(0.30f, 1f, dark), mix(0.30f, 1f, dark), mix(0.33f, 1f, dark))
        canvas.drawRect(cx - halfW, cy - halfH, cx + halfW, cy - halfH + 1f, markPaint)
    }

    private fun drawGlow(canvas: Canvas, cx: Float, cy: Float, radius: Float, r: Float, g: Float, b: Float, alpha: Float) {
        if (radius <= 0f || alpha <= 0.001f) return
        val colors = intArrayOf(
            argb(alpha, r, g, b),
            argb(alpha * 0.65f, r, g, b),
            argb(alpha * 0.25f, r, g, b),
            argb(0f, r, g, b),
        )
        markPaint.shader = RadialGradient(cx, cy, radius, colors, floatArrayOf(0f, 0.55f, 0.80f, 1f), Shader.TileMode.CLAMP)
        markPaint.style = Paint.Style.FILL
        markPaint.alpha = 255
        canvas.drawCircle(cx, cy, radius, markPaint)
        markPaint.shader = null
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
