package com.skytap.mobile.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import com.skytap.core.model.RectPx
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

sealed class OverlayAnnotation {
    data class TapRipple(val x: Float, val y: Float, val label: String = "", val dryRun: Boolean = false) : OverlayAnnotation()
    data class SwipeArrow(val x1: Float, val y1: Float, val x2: Float, val y2: Float) : OverlayAnnotation()
    data class GuideCircle(val x: Float, val y: Float, val radius: Float) : OverlayAnnotation()
    data class GuideHighlight(val x: Float, val y: Float, val w: Float, val h: Float) : OverlayAnnotation()
    data class GuidePointer(val x: Float, val y: Float, val label: String) : OverlayAnnotation()
    data class GuideStepBadge(val step: Int, val x: Float, val y: Float, val label: String = "") : OverlayAnnotation()
    data class GuideBox(val bounds: RectPx, val label: String = "") : OverlayAnnotation()
}

/**
 * Full-screen non-touchable transparent canvas rendering:
 * - Flying companion drop with quadratic Bezier arc + tapered trail + expanding dual-ring tap ripples
 * - Confirmation target preview (drop flight + pulsing amber highlight ring/box)
 * - Animated swipe gesture trails with glowing bead + filled arrowhead + dark contrast halo
 * - Rich Guide Mode annotations (draw-on trim paths, curved arrows, numbered step badges,
 *   SkyTap `S` origin mark on callout pills, dark contrast halos, and smooth 8s auto-fade)
 * - Password-bound suppression so overlays never paint over secure input fields
 *
 * Driven by a demand-only 60fps `postInvalidateOnAnimation()` loop (0% CPU when idle)
 * that honors Reduce Motion (`ValueAnimator.areAnimatorsEnabled()`) and configurable speed.
 */
class OverlayCanvasView(context: Context) : View(context) {

    private enum class EntryKind {
        TAP_FLIGHT,
        SWIPE_TRAIL,
        GUIDE_POINTER,
        GUIDE_CIRCLE,
        GUIDE_HIGHLIGHT,
        GUIDE_ARROW,
        GUIDE_STEP_BADGE
    }

    private class ActiveEntry(
        val kind: EntryKind,
        val createdAtMs: Long,
        val flightDurationMs: Long = 0L,
        val drawOnDurationMs: Long = 0L,
        val ttlMs: Long = 1_600L,
        val fadeDurationMs: Long = 450L,
        val keep: Boolean = false,
        val isGuide: Boolean = false,
        val dryRun: Boolean = false,
        val x: Float = 0f,
        val y: Float = 0f,
        val x2: Float = 0f,
        val y2: Float = 0f,
        val startX: Float = 0f,
        val startY: Float = 0f,
        val ctrlX: Float = 0f,
        val ctrlY: Float = 0f,
        val radius: Float = 0f,
        val w: Float = 0f,
        val h: Float = 0f,
        val step: Int = 0,
        val stepText: String = "",
        val label: String = ""
    )

    private class ConfirmPreviewState(
        val bounds: RectPx?,
        val targetX: Float,
        val targetY: Float,
        val label: String,
        val startedAtMs: Long,
        val flightDurationMs: Long,
        val startX: Float,
        val startY: Float,
        val ctrlX: Float,
        val ctrlY: Float
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val entries = ArrayList<ActiveEntry>(16)
    private var confirmPreview: ConfirmPreviewState? = null
    @Volatile
    private var passwordBounds: List<RectPx> = emptyList()
    private val guideCount = AtomicInteger(0)
    @Volatile
    private var lastNotifiedGuideState: Boolean = false

    /**
     * Optional main-thread listener invoked whenever [hasGuideMarks] transitions between
     * true and false (on new guide mark, 8s auto-fade expiry, [clearGuideMarks], [clearAll], or detach).
     */
    var onGuideMarksChanged: ((Boolean) -> Unit)? = null

    @Volatile
    private var speedMultiplier: Float = 1.0f

    /**
     * Animation speed preset: "slow" (1.4x), "normal" (1.0x), or "fast" (0.65x).
     */
    var animationSpeed: String = "normal"
        set(value) {
            val normalized = value.trim().lowercase()
            field = when (normalized) {
                "slow" -> {
                    speedMultiplier = 1.4f
                    "slow"
                }
                "fast" -> {
                    speedMultiplier = 0.65f
                    "fast"
                }
                else -> {
                    speedMultiplier = 1.0f
                    "normal"
                }
            }
        }

    @Volatile
    private var showGuideDrawings: Boolean = true

    private var anchorX: Float = -1f
    private var anchorY: Float = -1f
    private var lastDropX: Float = -1f
    private var lastDropY: Float = -1f
    private var lastDropAtMs: Long = 0L

    private val wakeRunnable = Runnable {
        invalidate()
    }

    private val notifyGuideStateRunnable = Runnable {
        dispatchGuideMarksChangedIfNeeded()
    }

    // Reusable drawing objects (zero allocations in onDraw)
    private val reusableRect = RectF()
    private val reusablePath = Path()
    private val reusableSegmentPath = Path()
    private val reusableHeadPath = Path()
    private val reusablePathMeasure = PathMeasure()
    private val posBuf = FloatArray(2)
    private val tanBuf = FloatArray(2)

    private val dropPath = Path().apply {
        // Pointed teardrop oriented along +X so canvas.rotate(tangentAngle) tilts into motion
        moveTo(24f, 0f)
        cubicTo(14f, -15f, -14f, -15f, -14f, 0f)
        cubicTo(-14f, 15f, 14f, 15f, 24f, 0f)
        close()
    }

    private val haloStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = COLOR_HALO
    }

    private val haloFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_HALO
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 7f
        color = COLOR_CYAN
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_CYAN
    }

    private val dropRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = Color.WHITE
    }

    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_PILL_BG
    }

    private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = COLOR_CYAN
    }

    private val badgeDiscPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_CYAN
    }

    private val badgeLetterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_PILL_BG
        textSize = 22f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    private val stepNumberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 32f
        isFakeBoldText = true
    }

    /**
     * Toggle visibility of Guide Mode annotations without discarding state.
     */
    fun setShowGuideDrawings(enabled: Boolean) {
        showGuideDrawings = enabled
        runOnMain { invalidate() }
    }

    /**
     * Update the floating companion orb screen position used as the default flight origin.
     */
    fun setCompanionAnchor(x: Float, y: Float) {
        runOnMain {
            anchorX = x
            anchorY = y
        }
    }

    /**
     * Supply password-field bounding boxes; annotations intersecting any box are skipped.
     */
    fun setPasswordBounds(bounds: List<RectPx>) {
        passwordBounds = bounds.toList()
        runOnMain { invalidate() }
    }

    /**
     * True while at least one Guide Mode mark is currently displayed.
     */
    fun hasGuideMarks(): Boolean = guideCount.get() > 0

    /**
     * Launch the flying companion drop along a quadratic Bezier arc to (x, y),
     * landing with an expanding dual-ring tap ripple (cyan live, amber dry-run).
     */
    fun showTapFlight(x: Float, y: Float, label: String = "", dryRun: Boolean = false) {
        val cleanLabel = label.trim().take(MAX_LABEL_LEN)
        runOnMain {
            val now = SystemClock.uptimeMillis()
            val (sx, sy) = resolveFlightOrigin(now)
            val (cx, cy) = computeArcControl(sx, sy, x, y)
            val flightMs = computeFlightDurationMs(sx, sy, x, y)
            val rippleTtlMs = (RIPPLE_DURATION_MS * speedMultiplier).toLong().coerceIn(700L, 2_200L)

            recordDropPosition(x, y, now + flightMs)
            entries.add(
                ActiveEntry(
                    kind = EntryKind.TAP_FLIGHT,
                    createdAtMs = now,
                    flightDurationMs = flightMs,
                    ttlMs = flightMs + rippleTtlMs,
                    fadeDurationMs = (rippleTtlMs * 0.45f).toLong().coerceAtLeast(250L),
                    dryRun = dryRun,
                    x = x,
                    y = y,
                    startX = sx,
                    startY = sy,
                    ctrlX = cx,
                    ctrlY = cy,
                    label = cleanLabel
                )
            )
            invalidate()
        }
    }

    fun showTapFlight(x: Int, y: Int, label: String = "", dryRun: Boolean = false) {
        showTapFlight(x.toFloat(), y.toFloat(), label, dryRun)
    }

    fun showTap(x: Float, y: Float, label: String = "", dryRun: Boolean = false) {
        showTapFlight(x, y, label, dryRun)
    }

    fun showTap(x: Int, y: Int, label: String = "", dryRun: Boolean = false) {
        showTapFlight(x.toFloat(), y.toFloat(), label, dryRun)
    }

    /**
     * Fly the companion drop to a confirmation target and hold a pulsing amber highlight
     * ring/box on the target until [clearConfirmPreview] is called.
     */
    fun showConfirmPreview(
        bounds: RectPx?,
        pointX: Int?,
        pointY: Int?,
        label: String = ""
    ) {
        val tx = pointX?.toFloat() ?: bounds?.centerX?.toFloat() ?: return
        val ty = pointY?.toFloat() ?: bounds?.centerY?.toFloat() ?: return
        val cleanLabel = label.trim().take(MAX_LABEL_LEN)
        runOnMain {
            val now = SystemClock.uptimeMillis()
            val (sx, sy) = resolveFlightOrigin(now)
            val (cx, cy) = computeArcControl(sx, sy, tx, ty)
            val flightMs = computeFlightDurationMs(sx, sy, tx, ty)
            recordDropPosition(tx, ty, now + flightMs)
            confirmPreview = ConfirmPreviewState(
                bounds = bounds,
                targetX = tx,
                targetY = ty,
                label = cleanLabel,
                startedAtMs = now,
                flightDurationMs = flightMs,
                startX = sx,
                startY = sy,
                ctrlX = cx,
                ctrlY = cy
            )
            invalidate()
        }
    }

    fun clearConfirmPreview() {
        runOnMain {
            if (confirmPreview != null) {
                confirmPreview = null
                invalidate()
            }
        }
    }

    /**
     * Animated swipe gesture trail with glowing traveling bead, filled arrowhead, and dark halo.
     */
    fun showSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        label: String = "",
        dryRun: Boolean = false
    ) {
        val cleanLabel = label.trim().take(MAX_LABEL_LEN)
        runOnMain {
            val now = SystemClock.uptimeMillis()
            val drawMs = if (areAnimatorsEnabledSafe()) {
                (SWIPE_DRAW_MS * speedMultiplier).toLong().coerceIn(240L, 900L)
            } else {
                0L
            }
            val ttlMs = drawMs + (SWIPE_HOLD_MS * speedMultiplier).toLong().coerceIn(800L, 1_800L)
            entries.add(
                ActiveEntry(
                    kind = EntryKind.SWIPE_TRAIL,
                    createdAtMs = now,
                    drawOnDurationMs = drawMs,
                    ttlMs = ttlMs,
                    fadeDurationMs = 420L,
                    dryRun = dryRun,
                    x = x1,
                    y = y1,
                    x2 = x2,
                    y2 = y2,
                    label = cleanLabel
                )
            )
            invalidate()
        }
    }

    fun showSwipe(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        label: String = "",
        dryRun: Boolean = false
    ) {
        showSwipe(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), label, dryRun)
    }

    fun showPointer(x: Float, y: Float, label: String = "", keep: Boolean = false) {
        addGuideEntry(
            kind = EntryKind.GUIDE_POINTER,
            x = x,
            y = y,
            label = label,
            keep = keep
        )
    }

    fun showPointer(x: Int, y: Int, label: String = "", keep: Boolean = false) {
        showPointer(x.toFloat(), y.toFloat(), label, keep)
    }

    fun showCircle(x: Float, y: Float, radius: Float, label: String = "", keep: Boolean = false) {
        addGuideEntry(
            kind = EntryKind.GUIDE_CIRCLE,
            x = x,
            y = y,
            radius = radius.coerceAtLeast(18f),
            label = label,
            keep = keep
        )
    }

    fun showCircle(x: Int, y: Int, radius: Int, label: String = "", keep: Boolean = false) {
        showCircle(x.toFloat(), y.toFloat(), radius.toFloat(), label, keep)
    }

    fun showHighlight(
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        label: String = "",
        keep: Boolean = false
    ) {
        addGuideEntry(
            kind = EntryKind.GUIDE_HIGHLIGHT,
            x = x,
            y = y,
            w = w.coerceAtLeast(16f),
            h = h.coerceAtLeast(16f),
            label = label,
            keep = keep
        )
    }

    fun showHighlight(
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        label: String = "",
        keep: Boolean = false
    ) {
        showHighlight(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat(), label, keep)
    }

    fun showBox(bounds: RectPx, label: String = "", keep: Boolean = false) {
        showHighlight(
            x = bounds.left.toFloat(),
            y = bounds.top.toFloat(),
            w = bounds.width.toFloat(),
            h = bounds.height.toFloat(),
            label = label,
            keep = keep
        )
    }

    fun showArrow(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        label: String = "",
        keep: Boolean = false
    ) {
        addGuideEntry(
            kind = EntryKind.GUIDE_ARROW,
            x = x1,
            y = y1,
            x2 = x2,
            y2 = y2,
            label = label,
            keep = keep
        )
    }

    fun showArrow(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        label: String = "",
        keep: Boolean = false
    ) {
        showArrow(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), label, keep)
    }

    fun showStepBadge(step: Int, x: Int, y: Int, label: String = "", keep: Boolean = false) {
        showStepBadge(step, x.toFloat(), y.toFloat(), label, keep)
    }

    fun showStepBadge(step: Int, x: Float, y: Float, label: String = "", keep: Boolean = false) {
        addGuideEntry(
            kind = EntryKind.GUIDE_STEP_BADGE,
            x = x,
            y = y,
            step = step.coerceAtLeast(1),
            label = label,
            keep = keep
        )
    }

    /**
     * Backwards-compatible transient annotation entry point.
     */
    fun showTransient(annotation: OverlayAnnotation, ttlMs: Long = 1_600L) {
        when (annotation) {
            is OverlayAnnotation.TapRipple ->
                showTapFlight(annotation.x, annotation.y, annotation.label, annotation.dryRun)
            is OverlayAnnotation.SwipeArrow ->
                showSwipe(annotation.x1, annotation.y1, annotation.x2, annotation.y2)
            is OverlayAnnotation.GuideCircle ->
                addGuideEntry(EntryKind.GUIDE_CIRCLE, x = annotation.x, y = annotation.y, radius = annotation.radius, ttlOverrideMs = ttlMs)
            is OverlayAnnotation.GuideHighlight ->
                addGuideEntry(EntryKind.GUIDE_HIGHLIGHT, x = annotation.x, y = annotation.y, w = annotation.w, h = annotation.h, ttlOverrideMs = ttlMs)
            is OverlayAnnotation.GuidePointer ->
                addGuideEntry(EntryKind.GUIDE_POINTER, x = annotation.x, y = annotation.y, label = annotation.label, ttlOverrideMs = ttlMs)
            is OverlayAnnotation.GuideStepBadge ->
                addGuideEntry(EntryKind.GUIDE_STEP_BADGE, x = annotation.x, y = annotation.y, step = annotation.step, label = annotation.label, ttlOverrideMs = ttlMs)
            is OverlayAnnotation.GuideBox ->
                addGuideEntry(
                    EntryKind.GUIDE_HIGHLIGHT,
                    x = annotation.bounds.left.toFloat(),
                    y = annotation.bounds.top.toFloat(),
                    w = annotation.bounds.width.toFloat(),
                    h = annotation.bounds.height.toFloat(),
                    label = annotation.label,
                    ttlOverrideMs = ttlMs
                )
        }
    }

    /**
     * Backwards-compatible Guide annotation entry point.
     * Auto-fades smoothly after 8s unless [keep] is true.
     */
    fun addPersistentGuide(annotation: OverlayAnnotation, keep: Boolean = false) {
        when (annotation) {
            is OverlayAnnotation.GuidePointer ->
                showPointer(annotation.x, annotation.y, annotation.label, keep = keep)
            is OverlayAnnotation.GuideCircle ->
                showCircle(annotation.x, annotation.y, annotation.radius, keep = keep)
            is OverlayAnnotation.GuideHighlight ->
                showHighlight(annotation.x, annotation.y, annotation.w, annotation.h, keep = keep)
            is OverlayAnnotation.SwipeArrow ->
                showArrow(annotation.x1, annotation.y1, annotation.x2, annotation.y2, keep = keep)
            is OverlayAnnotation.GuideStepBadge ->
                showStepBadge(annotation.step, annotation.x, annotation.y, annotation.label, keep = keep)
            is OverlayAnnotation.GuideBox ->
                showBox(annotation.bounds, annotation.label, keep = keep)
            is OverlayAnnotation.TapRipple ->
                showTapFlight(annotation.x, annotation.y, annotation.label, annotation.dryRun)
        }
    }

    /**
     * Clear only Guide Mode annotations while preserving active tap ripples or confirmation previews.
     */
    fun clearGuideMarks() {
        val hadGuideMarks = guideCount.getAndSet(0) > 0
        if (hadGuideMarks) {
            scheduleGuideMarksNotification()
        }
        runOnMain {
            var removed = false
            for (i in entries.size - 1 downTo 0) {
                if (entries[i].isGuide) {
                    entries.removeAt(i)
                    removed = true
                }
            }
            if (removed) invalidate()
        }
    }

    fun clearAll() {
        val hadGuideMarks = guideCount.getAndSet(0) > 0
        mainHandler.removeCallbacksAndMessages(null)
        if (hadGuideMarks || lastNotifiedGuideState) {
            scheduleGuideMarksNotification()
        }
        runOnMain {
            entries.clear()
            confirmPreview = null
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        guideCount.set(0)
        mainHandler.removeCallbacksAndMessages(null)
        entries.clear()
        confirmPreview = null
        dispatchGuideMarksChangedIfNeeded()
        super.onDetachedFromWindow()
    }

    private fun addGuideEntry(
        kind: EntryKind,
        x: Float,
        y: Float,
        x2: Float = 0f,
        y2: Float = 0f,
        radius: Float = 0f,
        w: Float = 0f,
        h: Float = 0f,
        step: Int = 0,
        label: String = "",
        keep: Boolean = false,
        ttlOverrideMs: Long? = null
    ) {
        val cleanLabel = label.trim().take(MAX_LABEL_LEN)
        val stepStr = if (step > 0) step.toString() else ""
        if (guideCount.getAndIncrement() == 0) {
            scheduleGuideMarksNotification()
        }
        runOnMain {
            val now = SystemClock.uptimeMillis()
            val drawMs = if (areAnimatorsEnabledSafe()) {
                (GUIDE_DRAW_ON_MS * speedMultiplier).toLong().coerceIn(180L, 700L)
            } else {
                0L
            }
            val ttlMs = ttlOverrideMs ?: GUIDE_TTL_MS
            val fadeMs = if (areAnimatorsEnabledSafe()) {
                min(GUIDE_FADE_MS, ttlMs / 2L)
            } else {
                0L
            }
            entries.add(
                ActiveEntry(
                    kind = kind,
                    createdAtMs = now,
                    drawOnDurationMs = drawMs,
                    ttlMs = ttlMs,
                    fadeDurationMs = fadeMs,
                    keep = keep,
                    isGuide = true,
                    x = x,
                    y = y,
                    x2 = x2,
                    y2 = y2,
                    radius = radius,
                    w = w,
                    h = h,
                    step = step,
                    stepText = stepStr,
                    label = cleanLabel
                )
            )
            invalidate()
        }
    }

    private fun resolveFlightOrigin(nowMs: Long): Pair<Float, Float> {
        if (lastDropX >= 0f && lastDropY >= 0f && (nowMs - lastDropAtMs) <= RECENT_DROP_WINDOW_MS) {
            return lastDropX to lastDropY
        }
        if (anchorX >= 0f && anchorY >= 0f) {
            return anchorX to anchorY
        }
        val fallbackX = if (width > 0) width - 96f else 900f
        val fallbackY = if (height > 0) height * 0.34f else 620f
        return fallbackX to fallbackY
    }

    private fun recordDropPosition(x: Float, y: Float, arrivedAtMs: Long) {
        lastDropX = x
        lastDropY = y
        lastDropAtMs = arrivedAtMs
    }

    private fun computeArcControl(sx: Float, sy: Float, ex: Float, ey: Float): Pair<Float, Float> {
        val dist = hypot((ex - sx).toDouble(), (ey - sy).toDouble()).toFloat()
        val lift = (dist * 0.28f).coerceIn(56f, 260f)
        val cx = (sx + ex) * 0.5f
        val cy = (min(sy, ey) - lift).coerceAtLeast(48f)
        return cx to cy
    }

    private fun computeFlightDurationMs(sx: Float, sy: Float, ex: Float, ey: Float): Long {
        if (!areAnimatorsEnabledSafe()) return 0L
        val dist = hypot((ex - sx).toDouble(), (ey - sy).toDouble()).toFloat()
        val norm = (dist / 1500f).coerceIn(0f, 1f)
        val baseMs = 280f + norm * 270f
        return (baseMs * speedMultiplier).toLong().coerceIn(180L, 780L)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()
        val animatorsEnabled = areAnimatorsEnabledSafe()
        var needsNextFrame = false
        var nextWakeDelayMs = Long.MAX_VALUE

        // Prune expired entries first (reverse index loop = zero allocation)
        for (i in entries.size - 1 downTo 0) {
            val e = entries[i]
            if (!e.keep && (now - e.createdAtMs) >= e.ttlMs) {
                entries.removeAt(i)
                if (e.isGuide) {
                    decrementGuideCount()
                }
            }
        }

        // Draw active entries
        for (i in 0 until entries.size) {
            val e = entries[i]
            if (e.isGuide && !showGuideDrawings) {
                if (!e.keep) {
                    val remaining = e.ttlMs - (now - e.createdAtMs)
                    if (remaining in 1L until nextWakeDelayMs) nextWakeDelayMs = remaining
                }
                continue
            }

            val elapsed = (now - e.createdAtMs).coerceAtLeast(0L)
            val alphaFrac = computeAlphaFraction(e, elapsed)
            if (alphaFrac <= 0f) continue

            when (e.kind) {
                EntryKind.TAP_FLIGHT -> {
                    val animating = drawTapFlightEntry(canvas, e, elapsed, alphaFrac, animatorsEnabled)
                    if (animating) {
                        needsNextFrame = true
                    } else if (!e.keep) {
                        val remaining = e.ttlMs - elapsed
                        if (remaining in 1L until nextWakeDelayMs) nextWakeDelayMs = remaining
                    }
                }

                EntryKind.SWIPE_TRAIL -> {
                    val animating = drawSwipeTrailEntry(canvas, e, elapsed, alphaFrac, animatorsEnabled)
                    if (animating) {
                        needsNextFrame = true
                    } else if (!e.keep) {
                        val remaining = e.ttlMs - elapsed
                        if (remaining in 1L until nextWakeDelayMs) nextWakeDelayMs = remaining
                    }
                }

                EntryKind.GUIDE_POINTER -> {
                    drawGuidePointerEntry(canvas, e, elapsed, alphaFrac, animatorsEnabled)
                }

                EntryKind.GUIDE_CIRCLE -> {
                    drawGuideCircleEntry(canvas, e, elapsed, alphaFrac, animatorsEnabled)
                }

                EntryKind.GUIDE_HIGHLIGHT -> {
                    drawGuideHighlightEntry(canvas, e, elapsed, alphaFrac, animatorsEnabled)
                }

                EntryKind.GUIDE_ARROW -> {
                    drawGuideArrowEntry(canvas, e, elapsed, alphaFrac, animatorsEnabled)
                }

                EntryKind.GUIDE_STEP_BADGE -> {
                    drawGuideStepBadgeEntry(canvas, e, elapsed, alphaFrac, animatorsEnabled)
                }
            }

            // Schedule scheduling state for Guide entries (draw-on -> sleep -> fade-out)
            if (e.isGuide) {
                val drawActive = animatorsEnabled && e.drawOnDurationMs > 0L && elapsed < e.drawOnDurationMs
                val fadeStartMs = if (e.keep) Long.MAX_VALUE else (e.ttlMs - e.fadeDurationMs).coerceAtLeast(0L)
                val fadeActive = !e.keep && animatorsEnabled && e.fadeDurationMs > 0L && elapsed >= fadeStartMs
                if (drawActive || fadeActive) {
                    needsNextFrame = true
                } else if (!e.keep) {
                    val wakeAt = if (animatorsEnabled && e.fadeDurationMs > 0L) fadeStartMs else e.ttlMs
                    val delay = (wakeAt - elapsed).coerceAtLeast(16L)
                    if (delay < nextWakeDelayMs) nextWakeDelayMs = delay
                }
            }
        }

        // Draw confirmation target preview on top
        val preview = confirmPreview
        if (preview != null) {
            val previewAnimating = drawConfirmPreview(canvas, preview, now, animatorsEnabled)
            if (previewAnimating) {
                needsNextFrame = true
            }
        }

        // Demand-only frame scheduling: 0% CPU when idle
        mainHandler.removeCallbacks(wakeRunnable)
        if (needsNextFrame) {
            postInvalidateOnAnimation()
        } else if (nextWakeDelayMs < Long.MAX_VALUE) {
            mainHandler.postDelayed(wakeRunnable, nextWakeDelayMs)
        }
    }

    private fun computeAlphaFraction(e: ActiveEntry, elapsed: Long): Float {
        if (e.keep) return 1f
        if (elapsed >= e.ttlMs) return 0f
        if (e.fadeDurationMs <= 0L) return 1f
        val fadeStart = (e.ttlMs - e.fadeDurationMs).coerceAtLeast(0L)
        if (elapsed <= fadeStart) return 1f
        return (1f - (elapsed - fadeStart).toFloat() / e.fadeDurationMs.toFloat()).coerceIn(0f, 1f)
    }

    private fun drawTapFlightEntry(
        canvas: Canvas,
        e: ActiveEntry,
        elapsed: Long,
        alphaFrac: Float,
        animatorsEnabled: Boolean
    ): Boolean {
        if (intersectsPassword(e.x - 48f, e.y - 48f, e.x + 48f, e.y + 48f)) {
            return false
        }
        val accent = if (e.dryRun) COLOR_AMBER else COLOR_CYAN
        if (e.flightDurationMs > 0L && elapsed < e.flightDurationMs && animatorsEnabled) {
            val rawT = (elapsed.toFloat() / e.flightDurationMs.toFloat()).coerceIn(0f, 1f)
            val easedT = easeInOutCubic(rawT)
            drawFlyingDropWithTrail(
                canvas = canvas,
                sx = e.startX,
                sy = e.startY,
                cx = e.ctrlX,
                cy = e.ctrlY,
                ex = e.x,
                ey = e.y,
                t = easedT,
                accentColor = accent,
                alphaFrac = 1f
            )
            return true
        }

        // Landing dual-ring ripple
        val rippleElapsed = (elapsed - e.flightDurationMs).coerceAtLeast(0L)
        val rippleDur = (e.ttlMs - e.flightDurationMs).coerceAtLeast(1L)
        val rippleT = if (animatorsEnabled) {
            (rippleElapsed.toFloat() / rippleDur.toFloat()).coerceIn(0f, 1f)
        } else {
            0.35f
        }
        val easedOut = 1f - (1f - rippleT) * (1f - rippleT) * (1f - rippleT)
        val ringAlpha = ((1f - rippleT) * alphaFrac).coerceIn(0f, 1f)

        val outerRadius = 18f + easedOut * 56f
        val innerT = ((rippleT - 0.14f) / 0.86f).coerceIn(0f, 1f)
        val innerEased = 1f - (1f - innerT) * (1f - innerT)
        val innerRadius = 10f + innerEased * 34f

        // Soft fill disc
        fillPaint.color = accent
        fillPaint.alpha = (ringAlpha * 68f).toInt()
        canvas.drawCircle(e.x, e.y, outerRadius * 0.72f, fillPaint)

        // Outer ring with dark contrast halo
        haloStrokePaint.strokeWidth = 11f
        haloStrokePaint.alpha = (ringAlpha * HALO_ALPHA).toInt()
        canvas.drawCircle(e.x, e.y, outerRadius, haloStrokePaint)

        strokePaint.color = accent
        strokePaint.strokeWidth = 7f
        strokePaint.alpha = (ringAlpha * 255f).toInt()
        canvas.drawCircle(e.x, e.y, outerRadius, strokePaint)

        // Secondary inner ring
        if (innerT > 0f || !animatorsEnabled) {
            val innerAlpha = ((1f - innerT) * alphaFrac).coerceIn(0f, 1f)
            strokePaint.strokeWidth = 4.5f
            strokePaint.alpha = (innerAlpha * 220f).toInt()
            canvas.drawCircle(e.x, e.y, innerRadius, strokePaint)
        }

        // Center touch anchor dot
        haloFillPaint.alpha = (alphaFrac * HALO_ALPHA).toInt()
        canvas.drawCircle(e.x, e.y, 10f, haloFillPaint)
        fillPaint.color = accent
        fillPaint.alpha = (alphaFrac * 245f).toInt()
        canvas.drawCircle(e.x, e.y, 7f, fillPaint)

        if (e.label.isNotEmpty()) {
            drawCalloutPill(canvas, e.x, e.y - 72f, e.label, accent, alphaFrac)
        }
        return animatorsEnabled && elapsed < e.ttlMs
    }

    private fun drawConfirmPreview(
        canvas: Canvas,
        preview: ConfirmPreviewState,
        nowMs: Long,
        animatorsEnabled: Boolean
    ): Boolean {
        val bounds = preview.bounds
        val blocked = if (bounds != null) {
            intersectsPassword(
                bounds.left.toFloat(),
                bounds.top.toFloat(),
                bounds.right.toFloat(),
                bounds.bottom.toFloat()
            )
        } else {
            intersectsPassword(
                preview.targetX - 44f,
                preview.targetY - 44f,
                preview.targetX + 44f,
                preview.targetY + 44f
            )
        }
        if (blocked) return false

        val elapsed = (nowMs - preview.startedAtMs).coerceAtLeast(0L)
        if (preview.flightDurationMs > 0L && elapsed < preview.flightDurationMs && animatorsEnabled) {
            val rawT = (elapsed.toFloat() / preview.flightDurationMs.toFloat()).coerceIn(0f, 1f)
            drawFlyingDropWithTrail(
                canvas = canvas,
                sx = preview.startX,
                sy = preview.startY,
                cx = preview.ctrlX,
                cy = preview.ctrlY,
                ex = preview.targetX,
                ey = preview.targetY,
                t = easeInOutCubic(rawT),
                accentColor = COLOR_AMBER,
                alphaFrac = 1f
            )
            return true
        }

        val pulsePhase = if (animatorsEnabled) {
            val cycle = ((elapsed - preview.flightDurationMs) % 1_200L).toFloat() / 1_200f
            (sin(cycle * 2.0 * PI).toFloat() + 1f) * 0.5f
        } else {
            0.5f
        }
        val expand = pulsePhase * 8f
        val strokeAlpha = (185 + (pulsePhase * 70f).toInt()).coerceIn(0, 255)
        val fillAlpha = (36 + (pulsePhase * 32f).toInt()).coerceIn(0, 255)

        if (bounds != null && bounds.width > 0 && bounds.height > 0) {
            val pad = 8f + expand * 0.5f
            reusableRect.set(
                bounds.left - pad,
                bounds.top - pad,
                bounds.right + pad,
                bounds.bottom + pad
            )
            fillPaint.color = COLOR_AMBER
            fillPaint.alpha = fillAlpha
            canvas.drawRoundRect(reusableRect, 22f, 22f, fillPaint)

            haloStrokePaint.strokeWidth = 12f
            haloStrokePaint.alpha = HALO_ALPHA
            canvas.drawRoundRect(reusableRect, 22f, 22f, haloStrokePaint)

            strokePaint.color = COLOR_AMBER
            strokePaint.strokeWidth = 8f
            strokePaint.alpha = strokeAlpha
            canvas.drawRoundRect(reusableRect, 22f, 22f, strokePaint)

            val pillY = (bounds.top - 32f).coerceAtLeast(64f)
            if (preview.label.isNotEmpty()) {
                drawCalloutPill(canvas, preview.targetX, pillY, preview.label, COLOR_AMBER, 1f)
            }
        } else {
            val radius = 42f + expand
            fillPaint.color = COLOR_AMBER
            fillPaint.alpha = fillAlpha
            canvas.drawCircle(preview.targetX, preview.targetY, radius, fillPaint)

            haloStrokePaint.strokeWidth = 12f
            haloStrokePaint.alpha = HALO_ALPHA
            canvas.drawCircle(preview.targetX, preview.targetY, radius, haloStrokePaint)

            strokePaint.color = COLOR_AMBER
            strokePaint.strokeWidth = 8f
            strokePaint.alpha = strokeAlpha
            canvas.drawCircle(preview.targetX, preview.targetY, radius, strokePaint)

            fillPaint.color = COLOR_AMBER
            fillPaint.alpha = 240
            canvas.drawCircle(preview.targetX, preview.targetY, 8f, fillPaint)

            if (preview.label.isNotEmpty()) {
                drawCalloutPill(canvas, preview.targetX, preview.targetY - 68f, preview.label, COLOR_AMBER, 1f)
            }
        }

        return animatorsEnabled
    }

    private fun drawSwipeTrailEntry(
        canvas: Canvas,
        e: ActiveEntry,
        elapsed: Long,
        alphaFrac: Float,
        animatorsEnabled: Boolean
    ): Boolean {
        val left = min(e.x, e.x2) - 24f
        val top = min(e.y, e.y2) - 24f
        val right = max(e.x, e.x2) + 24f
        val bottom = max(e.y, e.y2) + 24f
        if (intersectsPassword(left, top, right, bottom)) return false

        val accent = if (e.dryRun) COLOR_AMBER else COLOR_CYAN
        val progress = if (animatorsEnabled && e.drawOnDurationMs > 0L) {
            easeOutCubic((elapsed.toFloat() / e.drawOnDurationMs.toFloat()).coerceIn(0f, 1f))
        } else {
            1f
        }

        reusablePath.reset()
        reusablePath.moveTo(e.x, e.y)
        reusablePath.lineTo(e.x2, e.y2)
        reusablePathMeasure.setPath(reusablePath, false)
        val totalLen = reusablePathMeasure.length
        if (totalLen <= 1f) return false

        val stopDist = totalLen * progress
        reusableSegmentPath.reset()
        reusablePathMeasure.getSegment(0f, stopDist, reusableSegmentPath, true)

        // Dark contrast halo
        haloStrokePaint.strokeWidth = 12f
        haloStrokePaint.alpha = (alphaFrac * HALO_ALPHA).toInt()
        canvas.drawPath(reusableSegmentPath, haloStrokePaint)

        // Main swipe path
        strokePaint.color = accent
        strokePaint.strokeWidth = 8f
        strokePaint.alpha = (alphaFrac * 245f).toInt()
        canvas.drawPath(reusableSegmentPath, strokePaint)

        // Start anchor dot
        fillPaint.color = accent
        fillPaint.alpha = (alphaFrac * 200f).toInt()
        canvas.drawCircle(e.x, e.y, 9f, fillPaint)

        // Tip arrowhead + glowing traveling dot
        if (reusablePathMeasure.getPosTan(stopDist, posBuf, tanBuf)) {
            val tipX = posBuf[0]
            val tipY = posBuf[1]
            val angle = atan2(tanBuf[1].toDouble(), tanBuf[0].toDouble()).toFloat()
            drawFilledArrowHead(canvas, tipX, tipY, angle, accent, alphaFrac)

            // Glowing traveling bead
            fillPaint.color = accent
            fillPaint.alpha = (alphaFrac * 90f).toInt()
            canvas.drawCircle(tipX, tipY, 22f, fillPaint)

            fillPaint.color = Color.WHITE
            fillPaint.alpha = (alphaFrac * 235f).toInt()
            canvas.drawCircle(tipX, tipY, 7f, fillPaint)
        }

        if (e.label.isNotEmpty()) {
            drawCalloutPill(canvas, (e.x + e.x2) * 0.5f, min(e.y, e.y2) - 48f, e.label, accent, alphaFrac)
        }
        return animatorsEnabled && elapsed < e.ttlMs
    }

    private fun drawGuidePointerEntry(
        canvas: Canvas,
        e: ActiveEntry,
        elapsed: Long,
        alphaFrac: Float,
        animatorsEnabled: Boolean
    ) {
        if (intersectsPassword(e.x - 40f, e.y - 40f, e.x + 40f, e.y + 40f)) return
        val progress = computeDrawOnProgress(e, elapsed, animatorsEnabled)
        val radius = 34f * (0.55f + 0.45f * progress)

        fillPaint.color = COLOR_GUIDE
        fillPaint.alpha = (alphaFrac * 52f).toInt()
        canvas.drawCircle(e.x, e.y, radius, fillPaint)

        drawAnimatedCircleStroke(canvas, e.x, e.y, radius, progress, COLOR_GUIDE, 8f, alphaFrac)

        haloFillPaint.alpha = (alphaFrac * HALO_ALPHA).toInt()
        canvas.drawCircle(e.x, e.y, 11f, haloFillPaint)
        fillPaint.color = COLOR_GUIDE
        fillPaint.alpha = (alphaFrac * 255f).toInt()
        canvas.drawCircle(e.x, e.y, 8f, fillPaint)

        if (e.label.isNotEmpty()) {
            drawCalloutPill(canvas, e.x, e.y - radius - 26f, e.label, COLOR_GUIDE, alphaFrac)
        }
    }

    private fun drawGuideCircleEntry(
        canvas: Canvas,
        e: ActiveEntry,
        elapsed: Long,
        alphaFrac: Float,
        animatorsEnabled: Boolean
    ) {
        val r = e.radius.coerceAtLeast(18f)
        if (intersectsPassword(e.x - r, e.y - r, e.x + r, e.y + r)) return
        val progress = computeDrawOnProgress(e, elapsed, animatorsEnabled)

        fillPaint.color = COLOR_GUIDE
        fillPaint.alpha = (alphaFrac * progress * 46f).toInt()
        canvas.drawCircle(e.x, e.y, r, fillPaint)

        drawAnimatedCircleStroke(canvas, e.x, e.y, r, progress, COLOR_GUIDE, 8f, alphaFrac)

        if (e.label.isNotEmpty()) {
            drawCalloutPill(canvas, e.x, e.y - r - 26f, e.label, COLOR_GUIDE, alphaFrac)
        }
    }

    private fun drawGuideHighlightEntry(
        canvas: Canvas,
        e: ActiveEntry,
        elapsed: Long,
        alphaFrac: Float,
        animatorsEnabled: Boolean
    ) {
        if (intersectsPassword(e.x, e.y, e.x + e.w, e.y + e.h)) return
        val progress = computeDrawOnProgress(e, elapsed, animatorsEnabled)

        reusableRect.set(e.x, e.y, e.x + e.w, e.y + e.h)
        fillPaint.color = COLOR_GUIDE
        fillPaint.alpha = (alphaFrac * progress * 44f).toInt()
        canvas.drawRoundRect(reusableRect, 20f, 20f, fillPaint)

        reusablePath.reset()
        reusablePath.addRoundRect(reusableRect, 20f, 20f, Path.Direction.CW)
        drawAnimatedPathStroke(canvas, reusablePath, progress, COLOR_GUIDE, 8f, alphaFrac)

        if (e.label.isNotEmpty()) {
            drawCalloutPill(canvas, e.x + e.w * 0.5f, e.y - 26f, e.label, COLOR_GUIDE, alphaFrac)
        }
    }

    private fun drawGuideArrowEntry(
        canvas: Canvas,
        e: ActiveEntry,
        elapsed: Long,
        alphaFrac: Float,
        animatorsEnabled: Boolean
    ) {
        val left = min(e.x, e.x2) - 32f
        val top = min(e.y, e.y2) - 32f
        val right = max(e.x, e.x2) + 32f
        val bottom = max(e.y, e.y2) + 32f
        if (intersectsPassword(left, top, right, bottom)) return

        val progress = computeDrawOnProgress(e, elapsed, animatorsEnabled)
        val dx = e.x2 - e.x
        val dy = e.y2 - e.y
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (dist <= 1f) return

        // Curved quadratic Bezier arrow
        val mx = (e.x + e.x2) * 0.5f
        val my = (e.y + e.y2) * 0.5f
        var nx = -dy / dist
        var ny = dx / dist
        if (ny > 0f) {
            nx = -nx
            ny = -ny
        }
        val bow = (dist * 0.16f).coerceIn(18f, 92f)
        val cx = mx + nx * bow
        val cy = my + ny * bow

        reusablePath.reset()
        reusablePath.moveTo(e.x, e.y)
        reusablePath.quadTo(cx, cy, e.x2, e.y2)
        reusablePathMeasure.setPath(reusablePath, false)
        val len = reusablePathMeasure.length
        if (len <= 1f) return

        val stopDist = len * progress
        reusableSegmentPath.reset()
        reusablePathMeasure.getSegment(0f, stopDist, reusableSegmentPath, true)

        haloStrokePaint.strokeWidth = 12f
        haloStrokePaint.alpha = (alphaFrac * HALO_ALPHA).toInt()
        canvas.drawPath(reusableSegmentPath, haloStrokePaint)

        strokePaint.color = COLOR_GUIDE
        strokePaint.strokeWidth = 8f
        strokePaint.alpha = (alphaFrac * 255f).toInt()
        canvas.drawPath(reusableSegmentPath, strokePaint)

        if (reusablePathMeasure.getPosTan(stopDist, posBuf, tanBuf)) {
            val angle = atan2(tanBuf[1].toDouble(), tanBuf[0].toDouble()).toFloat()
            drawFilledArrowHead(canvas, posBuf[0], posBuf[1], angle, COLOR_GUIDE, alphaFrac)
        }

        if (e.label.isNotEmpty()) {
            drawCalloutPill(canvas, cx, cy - 28f, e.label, COLOR_GUIDE, alphaFrac)
        }
    }

    private fun drawGuideStepBadgeEntry(
        canvas: Canvas,
        e: ActiveEntry,
        elapsed: Long,
        alphaFrac: Float,
        animatorsEnabled: Boolean
    ) {
        val badgeRadius = 28f
        if (intersectsPassword(e.x - badgeRadius, e.y - badgeRadius, e.x + badgeRadius, e.y + badgeRadius)) {
            return
        }
        val progress = computeDrawOnProgress(e, elapsed, animatorsEnabled)
        val scaledR = badgeRadius * (0.6f + 0.4f * progress)

        // Dark outer contrast halo
        haloFillPaint.alpha = (alphaFrac * HALO_ALPHA).toInt()
        canvas.drawCircle(e.x, e.y, scaledR + 5f, haloFillPaint)

        // Filled violet badge disc
        fillPaint.color = COLOR_GUIDE
        fillPaint.alpha = (alphaFrac * 245f).toInt()
        canvas.drawCircle(e.x, e.y, scaledR, fillPaint)

        // Crisp white ring
        dropRimPaint.alpha = (alphaFrac * 245f).toInt()
        canvas.drawCircle(e.x, e.y, scaledR, dropRimPaint)

        // Centered step number
        stepNumberPaint.alpha = (alphaFrac * 255f).toInt()
        val textOffsetY = (stepNumberPaint.descent() + stepNumberPaint.ascent()) * 0.5f
        canvas.drawText(e.stepText, e.x, e.y - textOffsetY, stepNumberPaint)

        if (e.label.isNotEmpty()) {
            drawCalloutPill(canvas, e.x, e.y - scaledR - 26f, e.label, COLOR_GUIDE, alphaFrac)
        }
    }

    private fun drawFlyingDropWithTrail(
        canvas: Canvas,
        sx: Float,
        sy: Float,
        cx: Float,
        cy: Float,
        ex: Float,
        ey: Float,
        t: Float,
        accentColor: Int,
        alphaFrac: Float
    ) {
        // Tapered trail dots behind the flying drop
        for (k in TRAIL_DOT_COUNT downTo 1) {
            val trailT = t - k * 0.052f
            if (trailT < 0f) continue
            val tx = quadBezier(sx, cx, ex, trailT)
            val ty = quadBezier(sy, cy, ey, trailT)
            val frac = 1f - (k.toFloat() / (TRAIL_DOT_COUNT + 1).toFloat())
            val dotRadius = 3.5f + frac * 8.5f
            val dotAlpha = (alphaFrac * frac * 0.78f).coerceIn(0f, 1f)

            haloFillPaint.alpha = (dotAlpha * HALO_ALPHA).toInt()
            canvas.drawCircle(tx, ty, dotRadius + 2.5f, haloFillPaint)

            fillPaint.color = accentColor
            fillPaint.alpha = (dotAlpha * 235f).toInt()
            canvas.drawCircle(tx, ty, dotRadius, fillPaint)
        }

        // Current drop position and velocity tangent
        val px = quadBezier(sx, cx, ex, t)
        val py = quadBezier(sy, cy, ey, t)
        val dtx = quadBezierDeriv(sx, cx, ex, t)
        val dty = quadBezierDeriv(sy, cy, ey, t)
        val angleDeg = Math.toDegrees(atan2(dty.toDouble(), dtx.toDouble())).toFloat()

        canvas.save()
        canvas.translate(px, py)
        canvas.rotate(angleDeg)

        haloStrokePaint.strokeWidth = 7f
        haloStrokePaint.alpha = (alphaFrac * HALO_ALPHA).toInt()
        canvas.drawPath(dropPath, haloStrokePaint)

        fillPaint.color = accentColor
        fillPaint.alpha = (alphaFrac * 245f).toInt()
        canvas.drawPath(dropPath, fillPaint)

        dropRimPaint.alpha = (alphaFrac * 240f).toInt()
        canvas.drawPath(dropPath, dropRimPaint)

        fillPaint.color = Color.WHITE
        fillPaint.alpha = (alphaFrac * 200f).toInt()
        canvas.drawCircle(-2f, -3f, 4f, fillPaint)

        canvas.restore()
    }

    private fun drawAnimatedCircleStroke(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        progress: Float,
        color: Int,
        strokeWidth: Float,
        alphaFrac: Float
    ) {
        reusablePath.reset()
        reusablePath.addCircle(cx, cy, radius, Path.Direction.CW)
        drawAnimatedPathStroke(canvas, reusablePath, progress, color, strokeWidth, alphaFrac)
    }

    private fun drawAnimatedPathStroke(
        canvas: Canvas,
        path: Path,
        progress: Float,
        color: Int,
        strokeWidth: Float,
        alphaFrac: Float
    ) {
        reusablePathMeasure.setPath(path, false)
        val len = reusablePathMeasure.length
        if (len <= 0f) return
        reusableSegmentPath.reset()
        reusablePathMeasure.getSegment(0f, len * progress.coerceIn(0f, 1f), reusableSegmentPath, true)

        haloStrokePaint.strokeWidth = strokeWidth + 4f
        haloStrokePaint.alpha = (alphaFrac * HALO_ALPHA).toInt()
        canvas.drawPath(reusableSegmentPath, haloStrokePaint)

        strokePaint.color = color
        strokePaint.strokeWidth = strokeWidth
        strokePaint.alpha = (alphaFrac * 255f).toInt()
        canvas.drawPath(reusableSegmentPath, strokePaint)
    }

    private fun drawFilledArrowHead(
        canvas: Canvas,
        tipX: Float,
        tipY: Float,
        angleRad: Float,
        color: Int,
        alphaFrac: Float
    ) {
        val headLen = 30f
        val spread = (PI / 5.5).toFloat()
        val bx1 = tipX - headLen * cos((angleRad - spread).toDouble()).toFloat()
        val by1 = tipY - headLen * sin((angleRad - spread).toDouble()).toFloat()
        val bx2 = tipX - headLen * cos((angleRad + spread).toDouble()).toFloat()
        val by2 = tipY - headLen * sin((angleRad + spread).toDouble()).toFloat()

        reusableHeadPath.reset()
        reusableHeadPath.moveTo(tipX, tipY)
        reusableHeadPath.lineTo(bx1, by1)
        reusableHeadPath.lineTo(bx2, by2)
        reusableHeadPath.close()

        haloStrokePaint.strokeWidth = 6f
        haloStrokePaint.alpha = (alphaFrac * HALO_ALPHA).toInt()
        canvas.drawPath(reusableHeadPath, haloStrokePaint)

        fillPaint.color = color
        fillPaint.alpha = (alphaFrac * 255f).toInt()
        canvas.drawPath(reusableHeadPath, fillPaint)
    }

    private fun drawCalloutPill(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        text: String,
        accentColor: Int,
        alphaFrac: Float
    ) {
        val textWidth = labelTextPaint.measureText(text)
        val badgeRadius = 15f
        val padLeft = 16f
        val padRight = 22f
        val gap = 12f
        val pillHeight = 56f
        val totalW = padLeft + badgeRadius * 2f + gap + textWidth + padRight
        val halfW = totalW * 0.5f

        val maxW = width.toFloat().coerceAtLeast(totalW + 32f)
        val maxH = height.toFloat().coerceAtLeast(160f)
        val clampedCx = cx.coerceIn(halfW + 16f, (maxW - halfW - 16f).coerceAtLeast(halfW + 16f))
        val clampedCy = cy.coerceIn(pillHeight * 0.5f + 20f, maxH - pillHeight * 0.5f - 24f)

        val left = clampedCx - halfW
        val top = clampedCy - pillHeight * 0.5f
        val right = clampedCx + halfW
        val bottom = clampedCy + pillHeight * 0.5f
        if (intersectsPassword(left, top, right, bottom)) return

        reusableRect.set(left, top, right, bottom)

        // Dark outer halo for contrast on white apps
        haloStrokePaint.strokeWidth = 6f
        haloStrokePaint.alpha = (alphaFrac * HALO_ALPHA).toInt()
        canvas.drawRoundRect(reusableRect, 28f, 28f, haloStrokePaint)

        // Pill glass background
        pillBgPaint.alpha = (alphaFrac * 234f).toInt()
        canvas.drawRoundRect(reusableRect, 28f, 28f, pillBgPaint)

        // Accent hairline border
        pillBorderPaint.color = accentColor
        pillBorderPaint.alpha = (alphaFrac * 180f).toInt()
        canvas.drawRoundRect(reusableRect, 28f, 28f, pillBorderPaint)

        // SkyTap `S` anti-spoofing origin disc badge
        val discCx = left + padLeft + badgeRadius
        val discCy = clampedCy
        badgeDiscPaint.color = accentColor
        badgeDiscPaint.alpha = (alphaFrac * 255f).toInt()
        canvas.drawCircle(discCx, discCy, badgeRadius, badgeDiscPaint)

        badgeLetterPaint.alpha = (alphaFrac * 255f).toInt()
        val sOffsetY = (badgeLetterPaint.descent() + badgeLetterPaint.ascent()) * 0.5f
        canvas.drawText(ORIGIN_BADGE_LETTER, discCx, discCy - sOffsetY, badgeLetterPaint)

        // Pill text
        labelTextPaint.alpha = (alphaFrac * 255f).toInt()
        val textOffsetY = (labelTextPaint.descent() + labelTextPaint.ascent()) * 0.5f
        canvas.drawText(text, discCx + badgeRadius + gap, clampedCy - textOffsetY, labelTextPaint)
    }

    private fun computeDrawOnProgress(
        e: ActiveEntry,
        elapsed: Long,
        animatorsEnabled: Boolean
    ): Float {
        if (!animatorsEnabled || e.drawOnDurationMs <= 0L) return 1f
        return easeOutCubic((elapsed.toFloat() / e.drawOnDurationMs.toFloat()).coerceIn(0f, 1f))
    }

    private fun intersectsPassword(left: Float, top: Float, right: Float, bottom: Float): Boolean {
        val bounds = passwordBounds
        for (i in 0 until bounds.size) {
            val pb = bounds[i]
            if (left <= pb.right && right >= pb.left && top <= pb.bottom && bottom >= pb.top) {
                return true
            }
        }
        return false
    }

    private fun decrementGuideCount() {
        while (true) {
            val cur = guideCount.get()
            if (cur <= 0) return
            val next = cur - 1
            if (guideCount.compareAndSet(cur, next)) {
                if (next == 0) {
                    scheduleGuideMarksNotification()
                }
                return
            }
        }
    }

    private fun scheduleGuideMarksNotification() {
        mainHandler.removeCallbacks(notifyGuideStateRunnable)
        mainHandler.post(notifyGuideStateRunnable)
    }

    private fun dispatchGuideMarksChangedIfNeeded() {
        val current = guideCount.get() > 0
        if (current != lastNotifiedGuideState) {
            lastNotifiedGuideState = current
            onGuideMarksChanged?.invoke(current)
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun areAnimatorsEnabledSafe(): Boolean = try {
        ValueAnimator.areAnimatorsEnabled()
    } catch (_: Throwable) {
        true
    }

    private fun quadBezier(p0: Float, p1: Float, p2: Float, t: Float): Float {
        val inv = 1f - t
        return inv * inv * p0 + 2f * inv * t * p1 + t * t * p2
    }

    private fun quadBezierDeriv(p0: Float, p1: Float, p2: Float, t: Float): Float {
        return 2f * (1f - t) * (p1 - p0) + 2f * t * (p2 - p1)
    }

    private fun easeInOutCubic(t: Float): Float {
        return if (t < 0.5f) {
            4f * t * t * t
        } else {
            val f = -2f * t + 2f
            1f - (f * f * f) * 0.5f
        }
    }

    private fun easeOutCubic(t: Float): Float {
        val inv = 1f - t
        return 1f - inv * inv * inv
    }

    companion object {
        private const val COLOR_CYAN = 0xFF38BDF8.toInt()
        private const val COLOR_AMBER = 0xFFF59E0B.toInt()
        private const val COLOR_GUIDE = 0xFFA855F7.toInt()
        private const val COLOR_HALO = 0x52000000
        private const val COLOR_PILL_BG = 0xEA0F172A.toInt()
        private const val HALO_ALPHA = 0x52
        private const val ORIGIN_BADGE_LETTER = "S"

        private const val TRAIL_DOT_COUNT = 7
        private const val RIPPLE_DURATION_MS = 1_150L
        private const val SWIPE_DRAW_MS = 420L
        private const val SWIPE_HOLD_MS = 1_050L
        private const val GUIDE_DRAW_ON_MS = 380L
        private const val GUIDE_TTL_MS = 8_000L
        private const val GUIDE_FADE_MS = 800L
        private const val RECENT_DROP_WINDOW_MS = 6_000L
        private const val MAX_LABEL_LEN = 64
    }
}
