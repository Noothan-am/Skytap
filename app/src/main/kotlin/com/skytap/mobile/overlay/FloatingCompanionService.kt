package com.skytap.mobile.overlay

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.skytap.core.model.AgentMode
import com.skytap.core.model.CompanionState
import com.skytap.core.model.ProviderVendor
import com.skytap.mobile.MainActivity
import com.skytap.mobile.R
import com.skytap.mobile.SkyTapApplication
import com.skytap.mobile.controller.PendingConfirmation
import com.skytap.mobile.controller.SkyTapController
import com.skytap.mobile.controller.SkyTapUiState
import com.skytap.mobile.service.ProjectionPermissionActivity
import com.skytap.mobile.service.SkyTapQuickSettingsTile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/**
 * Floating SkyTap Companion Overlay Service (Freefall-parity mobile HUD):
 * - Draggable, edge-snapping, idle-dimming status orb with RMS-reactive pulsing voice halo
 *   (short-tap = toggle voice listening; double-tap or long-press = toggle Floating Command Sheet).
 * - Expandable Floating Command Sheet with focus-safe text input, Mic toggle, 4 mode chips
 *   (respecting Touch opt-in), live ticker, Vision/Accessibility dots, 1-tap Screen Vision chip,
 *   quick Stop, and Open App button — without leaving the active app.
 * - Live Status + Partial Transcript Pill anchored beside the orb (auto-flips left/right) with
 *   inline Emergency STOP, Clear Guide chip, and Vision hint chip.
 * - Interactive Floating Answer Card (ScrollView max 240dp, SkyTap `S` badge, non-clickable
 *   URL-stripped plain/bulleted text, Copy, Insert via SafetyGate, Dismiss).
 * - Confirmation Card with 500ms anti-accidental-tap settle guard, custom zero-allocation
 *   CountdownRingView, and fail-closed resolution on timeout/cancel/detach/destroy.
 * - Foreground notification with Talk & Stop actions + Quick Settings tile state sync.
 */
class FloatingCompanionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager

    private var canvasView: OverlayCanvasView? = null

    // Orb host window (contains VoiceHaloView + circular orb TextView)
    private var orbHostView: CompanionOrbHostView? = null
    private var orbHaloView: VoiceHaloView? = null
    private var orbLabelView: TextView? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var currentOrbSizeKey: String = "normal"
    private var orbDiameterPx: Int = 0
    private var orbContainerSizePx: Int = 0
    private var orbScreenLeftPx: Int = 0
    private var orbScreenTopPx: Int = 0
    private var isDraggingOrb: Boolean = false
    private var edgeSnapAnimator: ValueAnimator? = null
    private var pendingSingleTapRunnable: Runnable? = null
    private var idleDimRunnable: Runnable? = null

    // Live floating Status + Transcript Pill
    private var statusPillView: LinearLayout? = null
    private var statusPillParams: WindowManager.LayoutParams? = null
    private var statusDotView: View? = null
    private var statusPillTextView: TextView? = null
    private var statusPillStopBtn: TextView? = null
    private var statusPillClearGuideBtn: TextView? = null
    private var statusPillVisionBtn: TextView? = null

    // Expandable Floating Command Sheet
    private var commandSheetView: CommandSheetContainer? = null
    private var commandSheetParams: WindowManager.LayoutParams? = null
    private var sheetEditText: CommandInputEditText? = null
    private var sheetMicBtn: TextView? = null
    private var sheetSendBtn: TextView? = null
    private var sheetVisionChip: TextView? = null
    private var sheetA11yDot: View? = null
    private var sheetA11yText: TextView? = null
    private var sheetVisionDot: View? = null
    private var sheetVisionText: TextView? = null
    private var sheetTickerText: TextView? = null
    private var sheetStopBtn: TextView? = null
    private var sheetClearGuideBtn: TextView? = null
    private val sheetModeChips = LinkedHashMap<AgentMode, TextView>(4)
    private var isCommandSheetOpen: Boolean = false
    private var isCommandSheetFocused: Boolean = false
    private var transientSheetNotice: String? = null
    private var clearSheetNoticeRunnable: Runnable? = null

    // Interactive Floating Answer Card
    private var answerCardView: LinearLayout? = null
    private var answerCardParams: WindowManager.LayoutParams? = null
    private var answerBodyTextView: TextView? = null
    private var answerCopyBtn: TextView? = null
    private var answerInsertBtn: TextView? = null
    private var answerCardRawText: String = ""
    private var answerCardDisplayText: String = ""
    private var answerCardIsError: Boolean = false
    private var hideAnswerRunnable: Runnable? = null
    private var resetCopyLabelRunnable: Runnable? = null
    private var lastAnswerCardId: Long = -1L
    private var lastDisplayedReply: String = ""

    // Confirmation Card
    private var confirmCardView: LinearLayout? = null
    private var confirmCountdownJob: Job? = null
    private var activeConfirmation: PendingConfirmation? = null

    // State observation
    private var observerJob: Job? = null
    private var rmsObserverJob: Job? = null
    private var latestUiState: SkyTapUiState = SkyTapUiState()
    private var lastObservedCompanionState: CompanionState = CompanionState.IDLE

    private enum class HapticCue {
        CLICK,
        DOUBLE_CLICK,
        CONFIRM,
        ERROR
    }

    private data class SafeBounds(
        val screenWidth: Int,
        val screenHeight: Int,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    )

    private class CompanionOrbHostView(context: Context) : FrameLayout(context) {
        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }

    private class CommandInputEditText(context: Context) : EditText(context) {
        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }

    private class CommandSheetContainer(
        context: Context,
        private val onBackPressed: () -> Unit,
        private val onOutsideTouch: () -> Unit
    ) : LinearLayout(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                onBackPressed()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                onOutsideTouch()
                return true
            }
            if (event.action == MotionEvent.ACTION_UP) {
                performClick()
            }
            return super.onTouchEvent(event)
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }

    private class MaxHeightScrollView(
        context: Context,
        private val maxHeightPx: Int
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cappedHeightSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, cappedHeightSpec)
        }
    }

    /**
     * Zero-allocation RMS-scaled pulsing cyan voice halo drawn behind the companion orb
     * during [CompanionState.LISTENING]. Honors [ValueAnimator.areAnimatorsEnabled].
     */
    private class VoiceHaloView(context: Context) : View(context) {
        private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#38BDF8")
        }
        private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                2.5f,
                context.resources.displayMetrics
            )
            color = Color.parseColor("#7DD3FC")
        }

        private var listening: Boolean = false
        private var targetRmsNorm: Float = 0f
        private var smoothedRmsNorm: Float = 0f
        private var pulsePhase: Float = 0f
        private var orbRadiusPx: Float = 0f
        private var pulseAnimator: ValueAnimator? = null

        fun setOrbDiameter(diameterPx: Int) {
            orbRadiusPx = diameterPx * 0.5f
            if (listening) invalidate()
        }

        fun setListening(active: Boolean) {
            if (listening == active) return
            listening = active
            if (active) {
                startPulseIfAllowed()
            } else {
                stop()
            }
            invalidate()
        }

        fun setRmsDb(rmsDb: Float) {
            targetRmsNorm = ((rmsDb.coerceAtLeast(0f)) / 10f).coerceIn(0f, 1f)
            if (listening && pulseAnimator == null) {
                smoothedRmsNorm = targetRmsNorm
                invalidate()
            }
        }

        fun stop() {
            listening = false
            targetRmsNorm = 0f
            smoothedRmsNorm = 0f
            pulseAnimator?.cancel()
            pulseAnimator = null
            invalidate()
        }

        private fun startPulseIfAllowed() {
            pulseAnimator?.cancel()
            pulseAnimator = null
            if (!areAnimatorsEnabledSafe()) {
                smoothedRmsNorm = targetRmsNorm.coerceAtLeast(0.2f)
                return
            }
            pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1_100L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    pulsePhase = anim.animatedValue as Float
                    smoothedRmsNorm += (targetRmsNorm - smoothedRmsNorm) * 0.28f
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!listening || width <= 0 || height <= 0) return

            val cx = width * 0.5f
            val cy = height * 0.5f
            val maxR = min(cx, cy) - innerRingPaint.strokeWidth
            val baseR = if (orbRadiusPx > 0f) orbRadiusPx else maxR * 0.65f
            val availableExpand = (maxR - baseR).coerceAtLeast(4f)

            val animEnabled = areAnimatorsEnabledSafe()
            val wave = if (animEnabled) {
                (0.5f + 0.5f * sin((pulsePhase * Math.PI * 2.0)).toFloat())
            } else {
                0.5f
            }
            val level = smoothedRmsNorm.coerceIn(0f, 1f)

            val outerRadius = (baseR + availableExpand * (0.28f + 0.44f * level + 0.28f * wave))
                .coerceAtMost(maxR)
            outerRingPaint.alpha = (54 + (72 * level) + (34 * wave)).toInt().coerceIn(40, 165)
            canvas.drawCircle(cx, cy, outerRadius, outerRingPaint)

            val innerRadius = (baseR + availableExpand * (0.14f + 0.56f * level + 0.18f * (1f - wave)))
                .coerceAtMost(maxR)
            innerRingPaint.alpha = (130 + (110 * level)).toInt().coerceIn(110, 245)
            canvas.drawCircle(cx, cy, innerRadius, innerRingPaint)
        }

        override fun onDetachedFromWindow() {
            stop()
            super.onDetachedFromWindow()
        }
    }

    /**
     * Zero-allocation circular countdown progress ring for Confirmation Cards.
     */
    private class CountdownRingView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val strokePx = 3.5f * density
        private val arcRect = RectF()
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            color = Color.parseColor("#334155")
        }
        private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            strokeCap = Paint.Cap.ROUND
            color = Color.parseColor("#F59E0B")
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                13f,
                context.resources.displayMetrics
            )
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }

        private var progress: Float = 1f
        private var lastSec: Int = -1
        private var secondsLabel: String = ""

        fun updateProgress(fraction: Float, remainingSec: Int) {
            val clamped = fraction.coerceIn(0f, 1f)
            val sec = remainingSec.coerceAtLeast(0)
            if (sec != lastSec) {
                lastSec = sec
                secondsLabel = sec.toString()
                progressPaint.color = if (sec <= 3) COLOR_URGENT else COLOR_AMBER
            }
            progress = clamped
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val pad = strokePx * 0.5f + 1f
            arcRect.set(pad, pad, (w - pad).coerceAtLeast(pad), (h - pad).coerceAtLeast(pad))
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (width <= 0 || height <= 0) return
            canvas.drawArc(arcRect, 0f, 360f, false, trackPaint)
            val sweep = 360f * progress
            if (sweep > 0.5f) {
                canvas.drawArc(arcRect, -90f, sweep, false, progressPaint)
            }
            if (secondsLabel.isNotEmpty()) {
                val cx = width * 0.5f
                val cy = height * 0.5f - (textPaint.descent() + textPaint.ascent()) * 0.5f
                canvas.drawText(secondsLabel, cx, cy, textPaint)
            }
        }

        companion object {
            private val COLOR_AMBER = Color.parseColor("#F59E0B")
            private val COLOR_URGENT = Color.parseColor("#EF4444")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instanceRef = WeakReference(this)
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        ensureChannel()
        SkyTapQuickSettingsTile.requestListeningState(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always call startForeground before any early stopSelf() to avoid
        // ForegroundServiceDidNotStartInTimeException when started via startForegroundService().
        val notification = buildForegroundNotification()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        val fgsStarted = runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        }.isSuccess
        if (!fgsStarted) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_STOP || !Settings.canDrawOverlays(this)) {
            stopSelf()
            SkyTapQuickSettingsTile.requestListeningState(this)
            return START_NOT_STICKY
        }

        if (!attachOverlayViews()) {
            stopSelf()
            SkyTapQuickSettingsTile.requestListeningState(this)
            return START_NOT_STICKY
        }
        observeControllerState()
        _isRunning.value = true
        SkyTapQuickSettingsTile.requestListeningState(this)

        if (intent?.action == ACTION_TALK) {
            triggerHaptic(HapticCue.CLICK)
            wakeOrbFromIdle()
            controller()?.toggleVoiceFromOverlay()
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        reclampOrbToCurrentBounds()
        if (statusPillView != null) {
            repositionStatusPill()
        }
        if (isCommandSheetOpen) {
            repositionCommandSheet()
        }
    }

    fun canvas(): OverlayCanvasView? = canvasView

    private fun controller(): SkyTapController? =
        (application as? SkyTapApplication)?.controller

    private fun buildForegroundNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            REQUEST_CODE_OPEN_APP,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val talkPendingIntent = PendingIntent.getService(
            this,
            REQUEST_CODE_TALK,
            Intent(this, FloatingCompanionService::class.java).setAction(ACTION_TALK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQUEST_CODE_STOP,
            Intent(this, FloatingCompanionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val talkAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_btn_speak_now),
            getString(R.string.notif_action_talk),
            talkPendingIntent
        ).build()

        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            getString(R.string.notif_action_stop),
            stopPendingIntent
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_companion_title))
            .setContentText(getString(R.string.notif_companion_text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(talkAction)
            .addAction(stopAction)
            .build()
    }

    private fun attachOverlayViews(): Boolean {
        if (canvasView == null) {
            val cv = OverlayCanvasView(this)
            val canvasParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            if (!addOverlayViewSafe(cv, canvasParams)) return false
            canvasView = cv
        }

        if (orbHostView == null) {
            val cfg = controller()?.uiState?.value?.config
            currentOrbSizeKey = normalizeOrbSizeKey(cfg?.orbSize ?: "normal")
            orbDiameterPx = orbDiameterForKey(currentOrbSizeKey)
            val haloPadPx = dp(ORB_HALO_PAD_DP)
            orbContainerSizePx = orbDiameterPx + haloPadPx * 2

            val halo = VoiceHaloView(this).apply {
                setOrbDiameter(orbDiameterPx)
            }
            val label = TextView(this).apply {
                setText(R.string.overlay_orb_symbol_idle)
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, orbFontSpForKey(currentOrbSizeKey))
                elevation = dp(6).toFloat()
                background = makeCircleBg("#0F172A", "#38BDF8")
            }

            val host = CompanionOrbHostView(this).apply {
                contentDescription = getString(R.string.overlay_orb_content_desc)
                isHapticFeedbackEnabled = true
                clipChildren = false
                clipToPadding = false
                addView(
                    halo,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                addView(
                    label,
                    FrameLayout.LayoutParams(orbDiameterPx, orbDiameterPx, Gravity.CENTER)
                )
            }

            val bounds = currentSafeBounds()
            val edgeMargin = dp(ORB_EDGE_MARGIN_DP)
            val minLeft = bounds.left + edgeMargin
            val maxLeft = (bounds.right - edgeMargin - orbContainerSizePx).coerceAtLeast(minLeft)
            val minTop = bounds.top + dp(8)
            val maxTop = (bounds.bottom - dp(8) - orbContainerSizePx).coerceAtLeast(minTop)

            val savedEdge = cfg?.orbEdge ?: "left"
            val savedYFrac = (cfg?.orbYFraction ?: 0.28f).coerceIn(0.05f, 0.92f)
            orbScreenLeftPx = if (savedEdge.equals("right", ignoreCase = true)) maxLeft else minLeft
            orbScreenTopPx = (
                bounds.top + (bounds.bottom - bounds.top) * savedYFrac - orbContainerSizePx * 0.5f
                ).toInt().coerceIn(minTop, maxTop)

            val params = WindowManager.LayoutParams(
                orbContainerSizePx,
                orbContainerSizePx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = screenLeftToWindowX(orbScreenLeftPx, orbContainerSizePx, bounds.screenWidth)
                y = orbScreenTopPx
            }

            installOrbTouchHandler(host, params)

            if (!addOverlayViewSafe(host, params)) return false
            orbHostView = host
            orbHaloView = halo
            orbLabelView = label
            orbParams = params
            syncCanvasCompanionAnchor()
            scheduleIdleDimIfEligible()
        }
        return true
    }

    private fun installOrbTouchHandler(
        host: CompanionOrbHostView,
        params: WindowManager.LayoutParams
    ) {
        var initialLeft = 0
        var initialTop = 0
        var downRawX = 0f
        var downRawY = 0f
        var moved = false
        var longPressTriggered = false
        val touchSlopPx = dp(8)

        val longPressRunnable = Runnable {
            longPressTriggered = true
            cancelPendingSingleTap()
            triggerHaptic(HapticCue.CLICK)
            toggleCommandSheet()
        }

        host.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    edgeSnapAnimator?.cancel()
                    edgeSnapAnimator = null
                    wakeOrbFromIdle()
                    initialLeft = orbScreenLeftPx
                    initialTop = orbScreenTopPx
                    downRawX = event.rawX
                    downRawY = event.rawY
                    moved = false
                    longPressTriggered = false
                    isDraggingOrb = false
                    mainHandler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (!moved && (abs(dx) > touchSlopPx || abs(dy) > touchSlopPx)) {
                        moved = true
                        isDraggingOrb = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        cancelPendingSingleTap()
                    }
                    if (moved) {
                        val b = currentSafeBounds()
                        val minLeft = b.left
                        val maxLeft = (b.right - orbContainerSizePx).coerceAtLeast(minLeft)
                        val minTop = b.top + dp(4)
                        val maxTop = (b.bottom - dp(4) - orbContainerSizePx).coerceAtLeast(minTop)
                        orbScreenLeftPx = (initialLeft + dx).coerceIn(minLeft, maxLeft)
                        orbScreenTopPx = (initialTop + dy).coerceIn(minTop, maxTop)
                        params.x = screenLeftToWindowX(orbScreenLeftPx, orbContainerSizePx, b.screenWidth)
                        params.y = orbScreenTopPx
                        updateOverlayLayoutSafe(host, params)
                        syncCanvasCompanionAnchor()
                        if (statusPillView != null) repositionStatusPill()
                        if (isCommandSheetOpen) repositionCommandSheet()
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    isDraggingOrb = false
                    if (moved) {
                        snapOrbToNearestEdgeAndPersist()
                    } else if (!longPressTriggered) {
                        view.performClick()
                        handleOrbTap()
                    }
                    scheduleIdleDimIfEligible()
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    isDraggingOrb = false
                    if (moved) {
                        snapOrbToNearestEdgeAndPersist()
                    }
                    scheduleIdleDimIfEligible()
                    true
                }

                else -> false
            }
        }
    }

    private fun handleOrbTap() {
        val existingTap = pendingSingleTapRunnable
        if (existingTap != null) {
            // Double-tap -> toggle Floating Command Sheet
            mainHandler.removeCallbacks(existingTap)
            pendingSingleTapRunnable = null
            triggerHaptic(HapticCue.CLICK)
            toggleCommandSheet()
            return
        }

        val singleTap = Runnable {
            pendingSingleTapRunnable = null
            triggerHaptic(HapticCue.CLICK)
            if (isCommandSheetFocused) {
                setCommandSheetFocusable(false)
            }
            controller()?.toggleVoiceFromOverlay()
        }
        pendingSingleTapRunnable = singleTap
        mainHandler.postDelayed(singleTap, DOUBLE_TAP_WINDOW_MS)
    }

    private fun cancelPendingSingleTap() {
        pendingSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSingleTapRunnable = null
    }

    private fun snapOrbToNearestEdgeAndPersist() {
        val host = orbHostView ?: return
        val params = orbParams ?: return
        val b = currentSafeBounds()
        val edgeMargin = dp(ORB_EDGE_MARGIN_DP)
        val minLeft = b.left + edgeMargin
        val maxLeft = (b.right - edgeMargin - orbContainerSizePx).coerceAtLeast(minLeft)
        val minTop = b.top + dp(8)
        val maxTop = (b.bottom - dp(8) - orbContainerSizePx).coerceAtLeast(minTop)

        val centerX = orbScreenLeftPx + orbContainerSizePx * 0.5f
        val snapRight = centerX >= (b.left + b.right) * 0.5f
        val targetLeft = if (snapRight) maxLeft else minLeft
        val targetTop = orbScreenTopPx.coerceIn(minTop, maxTop)

        val startLeft = orbScreenLeftPx
        val startTop = orbScreenTopPx

        edgeSnapAnimator?.cancel()
        if (areAnimatorsEnabledSafe() && (startLeft != targetLeft || startTop != targetTop)) {
            edgeSnapAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = EDGE_SNAP_DURATION_MS
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    orbScreenLeftPx = (startLeft + (targetLeft - startLeft) * f).toInt()
                    orbScreenTopPx = (startTop + (targetTop - startTop) * f).toInt()
                    params.x = screenLeftToWindowX(orbScreenLeftPx, orbContainerSizePx, b.screenWidth)
                    params.y = orbScreenTopPx
                    updateOverlayLayoutSafe(host, params)
                    syncCanvasCompanionAnchor()
                    if (statusPillView != null) repositionStatusPill()
                    if (isCommandSheetOpen) repositionCommandSheet()
                }
                start()
            }
        } else {
            orbScreenLeftPx = targetLeft
            orbScreenTopPx = targetTop
            params.x = screenLeftToWindowX(orbScreenLeftPx, orbContainerSizePx, b.screenWidth)
            params.y = orbScreenTopPx
            updateOverlayLayoutSafe(host, params)
            syncCanvasCompanionAnchor()
            if (statusPillView != null) repositionStatusPill()
            if (isCommandSheetOpen) repositionCommandSheet()
        }

        val edge = if (snapRight) "right" else "left"
        val span = (b.bottom - b.top).coerceAtLeast(1).toFloat()
        val yFraction = ((targetTop + orbContainerSizePx * 0.5f - b.top) / span).coerceIn(0.05f, 0.92f)
        controller()?.updateOrbPosition(edge, yFraction)
    }

    private fun reclampOrbToCurrentBounds() {
        val host = orbHostView ?: return
        val params = orbParams ?: return
        val b = currentSafeBounds()
        val edgeMargin = dp(ORB_EDGE_MARGIN_DP)
        val minLeft = b.left + edgeMargin
        val maxLeft = (b.right - edgeMargin - orbContainerSizePx).coerceAtLeast(minLeft)
        val minTop = b.top + dp(8)
        val maxTop = (b.bottom - dp(8) - orbContainerSizePx).coerceAtLeast(minTop)

        val snapRight = latestUiState.config.orbEdge.equals("right", ignoreCase = true)
        orbScreenLeftPx = if (snapRight) maxLeft else minLeft
        orbScreenTopPx = (
            b.top + (b.bottom - b.top) * latestUiState.config.orbYFraction.coerceIn(0.05f, 0.92f) -
                orbContainerSizePx * 0.5f
            ).toInt().coerceIn(minTop, maxTop)
        params.x = screenLeftToWindowX(orbScreenLeftPx, orbContainerSizePx, b.screenWidth)
        params.y = orbScreenTopPx
        updateOverlayLayoutSafe(host, params)
        syncCanvasCompanionAnchor()
    }

    private fun applyOrbSizeIfChanged(sizeSetting: String) {
        val normalized = normalizeOrbSizeKey(sizeSetting)
        if (normalized == currentOrbSizeKey) return
        val host = orbHostView ?: return
        val label = orbLabelView ?: return
        val params = orbParams ?: return

        currentOrbSizeKey = normalized
        val oldCenterX = orbScreenLeftPx + orbContainerSizePx * 0.5f
        val oldCenterY = orbScreenTopPx + orbContainerSizePx * 0.5f

        orbDiameterPx = orbDiameterForKey(normalized)
        orbContainerSizePx = orbDiameterPx + dp(ORB_HALO_PAD_DP) * 2
        orbHaloView?.setOrbDiameter(orbDiameterPx)

        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, orbFontSpForKey(normalized))
        label.layoutParams = FrameLayout.LayoutParams(orbDiameterPx, orbDiameterPx, Gravity.CENTER)

        val b = currentSafeBounds()
        val edgeMargin = dp(ORB_EDGE_MARGIN_DP)
        val minLeft = b.left + edgeMargin
        val maxLeft = (b.right - edgeMargin - orbContainerSizePx).coerceAtLeast(minLeft)
        val minTop = b.top + dp(8)
        val maxTop = (b.bottom - dp(8) - orbContainerSizePx).coerceAtLeast(minTop)

        val onRight = oldCenterX >= (b.left + b.right) * 0.5f
        orbScreenLeftPx = if (onRight) maxLeft else minLeft
        orbScreenTopPx = (oldCenterY - orbContainerSizePx * 0.5f).toInt().coerceIn(minTop, maxTop)

        params.width = orbContainerSizePx
        params.height = orbContainerSizePx
        params.x = screenLeftToWindowX(orbScreenLeftPx, orbContainerSizePx, b.screenWidth)
        params.y = orbScreenTopPx
        updateOverlayLayoutSafe(host, params)
        syncCanvasCompanionAnchor()
        if (statusPillView != null) repositionStatusPill()
        if (isCommandSheetOpen) repositionCommandSheet()
    }

    private fun syncCanvasCompanionAnchor() {
        val cx = orbScreenLeftPx + orbContainerSizePx * 0.5f
        val cy = orbScreenTopPx + orbContainerSizePx * 0.5f
        canvasView?.setCompanionAnchor(cx, cy)
    }

    private fun wakeOrbFromIdle() {
        idleDimRunnable?.let { mainHandler.removeCallbacks(it) }
        idleDimRunnable = null
        orbHostView?.let { host ->
            host.animate().cancel()
            if (host.alpha != 1.0f) {
                host.alpha = 1.0f
            }
        }
    }

    private fun scheduleIdleDimIfEligible() {
        idleDimRunnable?.let { mainHandler.removeCallbacks(it) }
        idleDimRunnable = null
        val state = latestUiState
        val isIdle = state.companionState == CompanionState.IDLE &&
            !state.isRunning &&
            !state.isListening &&
            state.pendingConfirmation == null &&
            !isCommandSheetOpen &&
            !isDraggingOrb
        if (!isIdle) {
            wakeOrbFromIdle()
            return
        }
        val dimTask = Runnable {
            idleDimRunnable = null
            val current = latestUiState
            val stillIdle = current.companionState == CompanionState.IDLE &&
                !current.isRunning &&
                !current.isListening &&
                current.pendingConfirmation == null &&
                !isCommandSheetOpen &&
                !isDraggingOrb
            if (stillIdle) {
                orbHostView?.let { host ->
                    host.animate().cancel()
                    val dur = if (areAnimatorsEnabledSafe()) 220L else 0L
                    host.animate().alpha(IDLE_ORB_ALPHA).setDuration(dur).start()
                }
            }
        }
        idleDimRunnable = dimTask
        mainHandler.postDelayed(dimTask, IDLE_DIM_DELAY_MS)
    }

    // =========================================================================
    // Controller State Observation
    // =========================================================================

    private fun observeControllerState() {
        val ctrl = controller() ?: return
        observerJob?.cancel()
        observerJob = scope.launch {
            ctrl.uiState.collect { state ->
                val prevState = lastObservedCompanionState
                latestUiState = state
                lastObservedCompanionState = state.companionState

                fireStateTransitionHaptics(prevState, state.companionState)
                applyOrbSizeIfChanged(state.config.orbSize)
                updateOrbVisual(state.companionState)
                orbHaloView?.setListening(state.companionState == CompanionState.LISTENING || state.isListening)

                if (state.companionState == CompanionState.IDLE && !state.isRunning && !state.isListening) {
                    scheduleIdleDimIfEligible()
                } else {
                    wakeOrbFromIdle()
                }

                updateStatusPill(state)
                if (isCommandSheetOpen) {
                    bindCommandSheetState(state)
                }
                updateConfirmationCard(state.pendingConfirmation)
                updateAnswerCard(state)
            }
        }

        rmsObserverJob?.cancel()
        rmsObserverJob = scope.launch {
            ctrl.voiceManager.rmsDb.collect { db ->
                orbHaloView?.setRmsDb(db)
            }
        }
    }

    private fun fireStateTransitionHaptics(prev: CompanionState, curr: CompanionState) {
        if (prev == curr) return
        when (curr) {
            CompanionState.LISTENING -> triggerHaptic(HapticCue.CLICK)
            CompanionState.CONFIRMING -> triggerHaptic(HapticCue.CONFIRM)
            CompanionState.DONE -> triggerHaptic(HapticCue.DOUBLE_CLICK)
            CompanionState.ERROR -> triggerHaptic(HapticCue.ERROR)
            CompanionState.PAUSED -> {
                if (prev == CompanionState.LISTENING || prev == CompanionState.ACTING || prev == CompanionState.THINKING) {
                    triggerHaptic(HapticCue.CLICK)
                }
            }
            else -> Unit
        }
    }

    private fun updateOrbVisual(state: CompanionState) {
        val label = orbLabelView ?: return
        val (symbolRes, fill, stroke) = when (state) {
            CompanionState.IDLE -> Triple(R.string.overlay_orb_symbol_idle, "#0F172A", "#38BDF8")
            CompanionState.LISTENING -> Triple(R.string.overlay_orb_symbol_listening, "#0284C7", "#7DD3FC")
            CompanionState.THINKING -> Triple(R.string.overlay_orb_symbol_thinking, "#4F46E5", "#A5B4FC")
            CompanionState.ACTING -> Triple(R.string.overlay_orb_symbol_acting, "#059669", "#6EE7B7")
            CompanionState.CONFIRMING -> Triple(R.string.overlay_orb_symbol_confirming, "#D97706", "#FDE68A")
            CompanionState.GUIDING -> Triple(R.string.overlay_orb_symbol_guiding, "#7C3AED", "#DDD6FE")
            CompanionState.PAUSED -> Triple(R.string.overlay_orb_symbol_paused, "#B45309", "#FCD34D")
            CompanionState.ERROR -> Triple(R.string.overlay_orb_symbol_error, "#DC2626", "#FCA5A5")
            CompanionState.DONE -> Triple(R.string.overlay_orb_symbol_done, "#15803D", "#86EFAC")
        }
        label.setText(symbolRes)
        label.background = makeCircleBg(fill, stroke)
    }

    // =========================================================================
    // Live Floating Status + Partial Transcript Pill (P0.2, P1.1, P0.6)
    // =========================================================================

    private fun updateStatusPill(state: SkyTapUiState) {
        val isListening = state.companionState == CompanionState.LISTENING || state.isListening
        val isActiveWork = state.isRunning ||
            state.companionState == CompanionState.THINKING ||
            state.companionState == CompanionState.ACTING ||
            state.companionState == CompanionState.GUIDING
        val showGuideChip = state.hasGuideMarks
        val showVisionChip = state.visionHintBanner != null &&
            state.config.providerVendor != ProviderVendor.DEMO &&
            !state.readiness.screenCaptureActive

        val shouldShow = !isCommandSheetOpen &&
            (isListening || isActiveWork || showGuideChip || showVisionChip)

        if (!shouldShow) {
            removeStatusPill()
            return
        }

        ensureStatusPillAttached()
        val dot = statusDotView ?: return
        val text = statusPillTextView ?: return
        val stopBtn = statusPillStopBtn ?: return
        val clearGuideBtn = statusPillClearGuideBtn ?: return
        val visionBtn = statusPillVisionBtn ?: return

        val dotHex = when {
            isListening -> "#38BDF8"
            state.companionState == CompanionState.GUIDING -> "#A78BFA"
            state.companionState == CompanionState.ACTING -> "#34D399"
            state.companionState == CompanionState.THINKING -> "#818CF8"
            showVisionChip -> "#F59E0B"
            else -> "#38BDF8"
        }
        dot.background = makeCircleBg(dotHex, dotHex)

        val hasMainText = isListening || isActiveWork
        dot.visibility = if (hasMainText) View.VISIBLE else View.GONE
        text.visibility = if (hasMainText) View.VISIBLE else View.GONE

        if (isListening) {
            val transcript = state.liveTranscript.trim()
            if (transcript.isNotEmpty()) {
                text.text = getString(R.string.overlay_quoted_transcript, transcript.take(40))
            } else {
                text.setText(R.string.overlay_listening)
            }
        } else if (isActiveWork) {
            val detail = state.statusDetail.trim()
            if (detail.isNotEmpty()) {
                text.text = detail.take(36)
            } else {
                text.setText(
                    when (state.companionState) {
                        CompanionState.THINKING -> R.string.overlay_state_thinking
                        CompanionState.ACTING -> R.string.overlay_state_acting
                        CompanionState.GUIDING -> R.string.overlay_state_guiding
                        else -> R.string.overlay_state_thinking
                    }
                )
            }
        }

        stopBtn.visibility = if (isListening || isActiveWork) View.VISIBLE else View.GONE
        clearGuideBtn.visibility = if (showGuideChip) View.VISIBLE else View.GONE
        visionBtn.visibility = if (showVisionChip) View.VISIBLE else View.GONE

        repositionStatusPill()
    }

    private fun ensureStatusPillAttached() {
        if (statusPillView != null) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(8), dp(6))
            background = makeRoundedRectBg("#EB0F172A", "#38BDF8", dp(20).toFloat())
            elevation = dp(6).toFloat()
        }

        val dot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(6)
            }
            background = makeCircleBg("#38BDF8", "#38BDF8")
        }

        val statusText = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(168)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
        }

        val stopBtn = TextView(this).apply {
            setText(R.string.overlay_stop_symbol)
            contentDescription = getString(R.string.overlay_stop_short)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            minWidth = dp(32)
            minHeight = dp(30)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = makePillBg("#DC2626", "#FCA5A5")
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(4)
            }
            setOnClickListener {
                triggerHaptic(HapticCue.CLICK)
                controller()?.emergencyStop("Stopped via floating pill")
                canvasView?.clearAll()
            }
        }

        val clearGuideBtn = TextView(this).apply {
            setText(R.string.overlay_clear_guide)
            setTextColor(Color.parseColor("#EDE9FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = makePillBg("#5B21B6", "#C4B5FD")
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(4)
            }
            setOnClickListener {
                triggerHaptic(HapticCue.CLICK)
                controller()?.clearGuideMarks()
            }
        }

        val visionBtn = TextView(this).apply {
            setText(R.string.overlay_vision_chip_short)
            contentDescription = getString(R.string.overlay_vision_enable)
            setTextColor(Color.parseColor("#FEF3C7"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = makePillBg("#92400E", "#F59E0B")
            setOnClickListener {
                triggerHaptic(HapticCue.CLICK)
                launchScreenVisionConsent()
            }
        }

        container.addView(dot)
        container.addView(statusText)
        container.addView(clearGuideBtn)
        container.addView(visionBtn)
        container.addView(stopBtn)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        if (addOverlayViewSafe(container, params)) {
            statusPillView = container
            statusPillParams = params
            statusDotView = dot
            statusPillTextView = statusText
            statusPillStopBtn = stopBtn
            statusPillClearGuideBtn = clearGuideBtn
            statusPillVisionBtn = visionBtn
        }
    }

    private fun repositionStatusPill() {
        val pill = statusPillView ?: return
        val params = statusPillParams ?: return
        val b = currentSafeBounds()
        val orbCenterX = orbScreenLeftPx + orbContainerSizePx * 0.5f
        val orbCenterY = orbScreenTopPx + orbContainerSizePx * 0.5f
        val orbOnRight = orbCenterX >= (b.left + b.right) * 0.5f

        val availableSideSpace = if (orbOnRight) {
            (orbScreenLeftPx - dp(6) - (b.left + dp(8))).coerceAtLeast(dp(140))
        } else {
            (b.right - dp(8) - (orbScreenLeftPx + orbContainerSizePx + dp(6))).coerceAtLeast(dp(140))
        }
        val maxPillWidth = availableSideSpace.coerceAtMost(b.right - b.left - dp(16))

        statusPillTextView?.maxWidth = (maxPillWidth - dp(96)).coerceIn(dp(84), dp(180))

        pill.measure(
            View.MeasureSpec.makeMeasureSpec(maxPillWidth, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val measuredW = pill.measuredWidth.coerceIn(dp(64), maxPillWidth)
        val measuredH = pill.measuredHeight.coerceAtLeast(dp(38))

        val pillLeft = if (orbOnRight) {
            (orbScreenLeftPx - dp(6) - measuredW).coerceAtLeast(b.left + dp(8))
        } else {
            (orbScreenLeftPx + orbContainerSizePx + dp(6))
                .coerceAtMost((b.right - dp(8) - measuredW).coerceAtLeast(b.left + dp(8)))
        }
        val minTop = b.top + dp(8)
        val maxTop = (b.bottom - dp(8) - measuredH).coerceAtLeast(minTop)
        val pillTop = (orbCenterY.toInt() - measuredH / 2).coerceIn(minTop, maxTop)

        params.width = WindowManager.LayoutParams.WRAP_CONTENT
        params.x = screenLeftToWindowX(pillLeft, measuredW, b.screenWidth)
        params.y = pillTop
        updateOverlayLayoutSafe(pill, params)
    }

    private fun removeStatusPill() {
        statusPillView?.let { runCatching { wm.removeView(it) } }
        statusPillView = null
        statusPillParams = null
        statusDotView = null
        statusPillTextView = null
        statusPillStopBtn = null
        statusPillClearGuideBtn = null
        statusPillVisionBtn = null
    }

    // =========================================================================
    // Expandable Floating Command Sheet (P0.1, P0.6)
    // =========================================================================

    private fun toggleCommandSheet() {
        if (isCommandSheetOpen) {
            collapseCommandSheet()
        } else {
            expandCommandSheet()
        }
    }

    private fun expandCommandSheet() {
        if (isCommandSheetOpen) return
        isCommandSheetOpen = true
        isCommandSheetFocused = false
        wakeOrbFromIdle()
        removeStatusPill()

        val b = currentSafeBounds()
        val sheetWidth = (b.right - b.left - dp(24)).coerceIn(dp(260), dp(348))

        val root = CommandSheetContainer(
            context = this,
            onBackPressed = { collapseCommandSheet() },
            onOutsideTouch = { collapseCommandSheet() }
        ).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = makeRoundedRectBg("#F50F172A", "#38BDF8", dp(20).toFloat())
            elevation = dp(12).toFloat()
        }

        // --- Row 1: Header (S badge, title, status dots, Open App, Close) ---
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }

        val badge = makeOriginDiscBadge()
        val titleTv = TextView(this).apply {
            setText(R.string.answer_card_title)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginStart = dp(8)
            }
        }

        val a11yDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                marginEnd = dp(4)
            }
        }
        val a11yTv = TextView(this).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
        }

        val visionDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                marginEnd = dp(4)
            }
        }
        val visionTv = TextView(this).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
        }

        val openAppBtn = TextView(this).apply {
            setText(R.string.overlay_open_app)
            setTextColor(Color.parseColor("#BAE6FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = makePillBg("#1E293B", "#38BDF8")
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                triggerHaptic(HapticCue.CLICK)
                collapseCommandSheet()
                val open = Intent(this@FloatingCompanionService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                runCatching { startActivity(open) }
            }
        }

        val closeBtn = TextView(this).apply {
            setText(R.string.overlay_close_symbol)
            contentDescription = getString(R.string.overlay_close)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            minWidth = dp(28)
            minHeight = dp(28)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = makeCircleBg("#1E293B", "#475569")
            setOnClickListener {
                triggerHaptic(HapticCue.CLICK)
                collapseCommandSheet()
            }
        }

        headerRow.addView(badge)
        headerRow.addView(titleTv)
        headerRow.addView(a11yDot)
        headerRow.addView(a11yTv)
        headerRow.addView(visionDot)
        headerRow.addView(visionTv)
        headerRow.addView(openAppBtn)
        headerRow.addView(closeBtn)
        root.addView(headerRow)

        // --- Row 2: 1-tap "Enable Screen Vision" chip (when non-DEMO & capture inactive) ---
        val visionChip = TextView(this).apply {
            setText(R.string.overlay_vision_enable)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FEF3C7"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = makePillBg("#78350F", "#F59E0B")
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
            setOnClickListener {
                triggerHaptic(HapticCue.CLICK)
                collapseCommandSheet()
                launchScreenVisionConsent()
            }
        }
        root.addView(visionChip)

        // --- Row 3: 4 compact mode chips (Dry-run / Assist / Touch / Guide) ---
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }
        sheetModeChips.clear()
        val modes = listOf(
            AgentMode.DRY_RUN to R.string.overlay_mode_dry_run,
            AgentMode.ASSIST to R.string.overlay_mode_assist,
            AgentMode.TOUCH to R.string.overlay_mode_touch,
            AgentMode.GUIDE to R.string.overlay_mode_guide
        )
        modes.forEachIndexed { idx, (mode, labelRes) ->
            val chip = TextView(this).apply {
                setText(labelRes)
                gravity = Gravity.CENTER
                isSingleLine = true
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(6), dp(6), dp(6), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    if (idx < modes.lastIndex) marginEnd = dp(5)
                }
                setOnClickListener {
                    handleModeChipTap(mode)
                }
            }
            sheetModeChips[mode] = chip
            modeRow.addView(chip)
        }
        root.addView(modeRow)

        // --- Row 4: Mic toggle + Command EditText (IME_ACTION_SEND) + Send ---
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }

        val micBtn = TextView(this).apply {
            setText(R.string.overlay_orb_symbol_listening)
            contentDescription = getString(R.string.overlay_mic)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = makeCircleBg("#0284C7", "#7DD3FC")
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                triggerHaptic(HapticCue.CLICK)
                setCommandSheetFocusable(false)
                controller()?.toggleVoiceFromOverlay()
            }
        }

        val editText = CommandInputEditText(this).apply {
            setHint(R.string.overlay_command_hint)
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = makeRoundedRectBg("#1E293B", "#475569", dp(14).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginEnd = dp(6)
            }
            setOnTouchListener { v, ev ->
                if (ev.action == MotionEvent.ACTION_UP) {
                    v.performClick()
                    setCommandSheetFocusable(true)
                }
                false
            }
            setOnEditorActionListener { _, actionId, keyEvent ->
                val isSend = actionId == EditorInfo.IME_ACTION_SEND ||
                    (keyEvent != null && keyEvent.keyCode == KeyEvent.KEYCODE_ENTER && keyEvent.action == KeyEvent.ACTION_DOWN)
                if (isSend) {
                    submitCommandFromSheet()
                    true
                } else {
                    false
                }
            }
        }

        val sendBtn = TextView(this).apply {
            setText(R.string.overlay_send)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = makePillBg("#38BDF8", "#BAE6FD")
            setOnClickListener {
                submitCommandFromSheet()
            }
        }

        inputRow.addView(micBtn)
        inputRow.addView(editText)
        inputRow.addView(sendBtn)
        root.addView(inputRow)

        // --- Row 5: Live 1-line action/status ticker + Clear Guide + quick Stop ---
        val footerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val tickerTv = TextView(this).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginEnd = dp(8)
            }
        }

        val clearGuideChip = TextView(this).apply {
            setText(R.string.overlay_clear_guide)
            setTextColor(Color.parseColor("#EDE9FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = makePillBg("#5B21B6", "#C4B5FD")
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                triggerHaptic(HapticCue.CLICK)
                controller()?.clearGuideMarks()
            }
        }

        val stopBtn = TextView(this).apply {
            setText(R.string.overlay_stop_pill)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = makePillBg("#DC2626", "#FCA5A5")
            setOnClickListener {
                triggerHaptic(HapticCue.CLICK)
                setCommandSheetFocusable(false)
                controller()?.emergencyStop("Stopped via floating sheet")
                canvasView?.clearAll()
            }
        }

        footerRow.addView(tickerTv)
        footerRow.addView(clearGuideChip)
        footerRow.addView(stopBtn)
        root.addView(footerRow)

        val params = WindowManager.LayoutParams(
            sheetWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        commandSheetView = root
        commandSheetParams = params
        sheetEditText = editText
        sheetMicBtn = micBtn
        sheetSendBtn = sendBtn
        sheetVisionChip = visionChip
        sheetA11yDot = a11yDot
        sheetA11yText = a11yTv
        sheetVisionDot = visionDot
        sheetVisionText = visionTv
        sheetTickerText = tickerTv
        sheetStopBtn = stopBtn
        sheetClearGuideBtn = clearGuideChip

        bindCommandSheetState(latestUiState)

        // Compute anchored coordinates before adding so there's zero jump
        positionCommandSheetParams(root, params, sheetWidth)

        if (!addOverlayViewSafe(root, params)) {
            clearCommandSheetRefs()
            isCommandSheetOpen = false
            updateStatusPill(latestUiState)
        }
    }

    private fun handleModeChipTap(mode: AgentMode) {
        val state = latestUiState
        if (mode == AgentMode.TOUCH && !state.config.touchModeAllowed) {
            triggerHaptic(HapticCue.ERROR)
            val msg = getString(R.string.overlay_touch_opt_in_required)
            showTransientSheetNotice(msg)
            runCatching { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
            return
        }
        triggerHaptic(HapticCue.CLICK)
        transientSheetNotice = null
        controller()?.updateConfig { it.copy(mode = mode) }
    }

    private fun showTransientSheetNotice(message: String) {
        transientSheetNotice = message
        clearSheetNoticeRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            transientSheetNotice = null
            if (isCommandSheetOpen) {
                bindCommandSheetState(latestUiState)
            }
        }
        clearSheetNoticeRunnable = r
        mainHandler.postDelayed(r, 3_000L)
        if (isCommandSheetOpen) {
            bindCommandSheetState(latestUiState)
        }
    }

    private fun submitCommandFromSheet() {
        val input = sheetEditText?.text?.toString()?.trim().orEmpty()
        if (input.isEmpty()) return
        // Safety invariant: NEVER log typed user text
        sheetEditText?.setText("")
        triggerHaptic(HapticCue.CLICK)
        collapseCommandSheet()
        // Allow WindowManager to return focus to the underlying app before Turn 1 reads the screen
        mainHandler.postDelayed({
            controller()?.submitCommand(input)
        }, 180L)
    }

    private fun bindCommandSheetState(state: SkyTapUiState) {
        val a11yOn = state.readiness.accessibilityEnabled
        sheetA11yDot?.background = makeCircleBg(
            if (a11yOn) "#10B981" else "#F59E0B",
            if (a11yOn) "#6EE7B7" else "#FDE68A"
        )
        sheetA11yText?.setText(
            if (a11yOn) R.string.overlay_accessibility_on else R.string.overlay_accessibility_off
        )

        val visionOn = state.readiness.screenCaptureActive
        sheetVisionDot?.background = makeCircleBg(
            if (visionOn) "#10B981" else "#64748B",
            if (visionOn) "#6EE7B7" else "#94A3B8"
        )
        sheetVisionText?.setText(
            if (visionOn) R.string.overlay_vision_active else R.string.overlay_vision_off
        )

        val showEnableVision = state.config.providerVendor != ProviderVendor.DEMO && !visionOn
        sheetVisionChip?.visibility = if (showEnableVision) View.VISIBLE else View.GONE

        sheetModeChips.forEach { (mode, chip) ->
            val selected = state.config.mode == mode
            val touchLocked = mode == AgentMode.TOUCH && !state.config.touchModeAllowed
            chip.alpha = if (touchLocked) 0.48f else 1.0f
            if (selected) {
                chip.setTextColor(Color.WHITE)
                chip.background = makePillBg("#0284C7", "#7DD3FC")
            } else {
                chip.setTextColor(Color.parseColor("#CBD5E1"))
                chip.background = makePillBg("#1E293B", "#334155")
            }
        }

        val listening = state.companionState == CompanionState.LISTENING || state.isListening
        sheetMicBtn?.let { mic ->
            mic.background = if (listening) {
                makeCircleBg("#DC2626", "#FCA5A5")
            } else {
                makeCircleBg("#0284C7", "#7DD3FC")
            }
            mic.contentDescription = getString(
                if (listening) R.string.overlay_mic_listening else R.string.overlay_mic
            )
        }

        sheetClearGuideBtn?.visibility = if (state.hasGuideMarks) View.VISIBLE else View.GONE

        val notice = transientSheetNotice
        sheetTickerText?.let { ticker ->
            when {
                !notice.isNullOrBlank() -> ticker.text = notice
                listening && state.liveTranscript.isNotBlank() ->
                    ticker.text = getString(R.string.overlay_quoted_transcript, state.liveTranscript.trim())
                listening -> ticker.setText(R.string.overlay_listening)
                state.currentRunSteps.isNotEmpty() -> {
                    val stepNum = state.currentRunSteps.size
                    val detail = state.statusDetail.trim()
                    if (detail.isNotEmpty()) {
                        ticker.text = getString(R.string.overlay_step_status, stepNum, detail)
                    } else {
                        ticker.text = getString(R.string.overlay_step_counter, stepNum)
                    }
                }
                state.statusDetail.isNotBlank() -> ticker.text = state.statusDetail.trim()
                else -> ticker.setText(
                    when (state.companionState) {
                        CompanionState.THINKING -> R.string.overlay_state_thinking
                        CompanionState.ACTING -> R.string.overlay_state_acting
                        CompanionState.GUIDING -> R.string.overlay_state_guiding
                        CompanionState.PAUSED -> R.string.overlay_state_paused
                        CompanionState.DONE -> R.string.overlay_state_done
                        CompanionState.ERROR -> R.string.overlay_state_error
                        else -> R.string.overlay_state_ready
                    }
                )
            }
        }

        val active = state.isRunning || listening || state.companionState == CompanionState.GUIDING ||
            state.pendingConfirmation != null
        sheetStopBtn?.alpha = if (active) 1.0f else 0.72f
    }

    private fun setCommandSheetFocusable(focusable: Boolean) {
        val sheet = commandSheetView ?: return
        val params = commandSheetParams ?: return
        if (isCommandSheetFocused == focusable) {
            if (focusable) {
                sheetEditText?.let { showSoftKeyboard(it) }
            }
            return
        }
        isCommandSheetFocused = focusable
        if (focusable) {
            params.flags = (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            @Suppress("DEPRECATION")
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            updateOverlayLayoutSafe(sheet, params)
            sheetEditText?.let { et ->
                et.post {
                    et.requestFocus()
                    showSoftKeyboard(et)
                }
            }
        } else {
            sheetEditText?.let { hideSoftKeyboard(it) }
            params.flags = params.flags or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
            updateOverlayLayoutSafe(sheet, params)
        }
    }

    private fun positionCommandSheetParams(
        root: View,
        params: WindowManager.LayoutParams,
        sheetWidth: Int
    ) {
        val b = currentSafeBounds()
        root.measure(
            View.MeasureSpec.makeMeasureSpec(sheetWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val sheetHeight = root.measuredHeight.coerceAtLeast(dp(160))
        val minLeft = b.left + dp(12)
        val maxLeft = (b.right - dp(12) - sheetWidth).coerceAtLeast(minLeft)
        val orbCenterX = orbScreenLeftPx + orbContainerSizePx * 0.5f
        val orbOnRight = orbCenterX >= (b.left + b.right) * 0.5f

        val sheetLeft = if (orbOnRight) {
            (orbScreenLeftPx + orbContainerSizePx - sheetWidth).coerceIn(minLeft, maxLeft)
        } else {
            orbScreenLeftPx.coerceIn(minLeft, maxLeft)
        }

        val minTop = b.top + dp(8)
        val maxTop = (b.bottom - dp(8) - sheetHeight).coerceAtLeast(minTop)
        val aboveTop = orbScreenTopPx - dp(10) - sheetHeight
        val belowTop = orbScreenTopPx + orbContainerSizePx + dp(10)
        val sheetTop = when {
            aboveTop >= minTop -> aboveTop
            belowTop + sheetHeight <= b.bottom - dp(8) -> belowTop
            else -> aboveTop.coerceIn(minTop, maxTop)
        }

        params.width = sheetWidth
        params.x = screenLeftToWindowX(sheetLeft, sheetWidth, b.screenWidth)
        params.y = sheetTop
    }

    private fun repositionCommandSheet() {
        val sheet = commandSheetView ?: return
        val params = commandSheetParams ?: return
        val b = currentSafeBounds()
        val sheetWidth = (b.right - b.left - dp(24)).coerceIn(dp(260), dp(348))
        positionCommandSheetParams(sheet, params, sheetWidth)
        updateOverlayLayoutSafe(sheet, params)
    }

    private fun collapseCommandSheet() {
        if (!isCommandSheetOpen) return
        setCommandSheetFocusable(false)
        commandSheetView?.let { runCatching { wm.removeView(it) } }
        clearCommandSheetRefs()
        isCommandSheetOpen = false
        isCommandSheetFocused = false
        transientSheetNotice = null
        clearSheetNoticeRunnable?.let { mainHandler.removeCallbacks(it) }
        clearSheetNoticeRunnable = null
        updateStatusPill(latestUiState)
        scheduleIdleDimIfEligible()
    }

    private fun clearCommandSheetRefs() {
        commandSheetView = null
        commandSheetParams = null
        sheetEditText = null
        sheetMicBtn = null
        sheetSendBtn = null
        sheetVisionChip = null
        sheetA11yDot = null
        sheetA11yText = null
        sheetVisionDot = null
        sheetVisionText = null
        sheetTickerText = null
        sheetStopBtn = null
        sheetClearGuideBtn = null
        sheetModeChips.clear()
    }

    private fun launchScreenVisionConsent() {
        val intent = ProjectionPermissionActivity.createOverlayLaunchIntent(this)
        runCatching { startActivity(intent) }
    }

    // =========================================================================
    // Interactive Floating Answer Card (P0.4)
    // =========================================================================

    private fun updateAnswerCard(state: SkyTapUiState) {
        val richCard = state.answerCard
        if (richCard != null) {
            if (richCard.id != lastAnswerCardId) {
                lastAnswerCardId = richCard.id
                lastDisplayedReply = state.latestReply
                showAnswerCard(
                    rawText = richCard.markdown,
                    isError = richCard.isError,
                    pinned = true
                )
            }
            return
        }

        if (lastAnswerCardId != -1L) {
            lastAnswerCardId = -1L
            if (state.latestReply.isBlank()) {
                lastDisplayedReply = ""
                hideAnswerCard()
                return
            }
        }

        val reply = state.latestReply
        if (reply.isBlank()) {
            lastDisplayedReply = ""
            hideAnswerCard()
            return
        }
        if (reply != lastDisplayedReply) {
            lastDisplayedReply = reply
            val isShortSingleLine = !reply.contains('\n') && reply.length <= 140
            showAnswerCard(
                rawText = reply,
                isError = state.companionState == CompanionState.ERROR,
                pinned = !isShortSingleLine
            )
        }
    }

    private fun showAnswerCard(rawText: String, isError: Boolean, pinned: Boolean) {
        val safeDisplayText = formatSafeAnswerText(rawText)
        if (safeDisplayText.isEmpty()) return

        hideAnswerRunnable?.let { mainHandler.removeCallbacks(it) }
        hideAnswerRunnable = null
        resetCopyLabelRunnable?.let { mainHandler.removeCallbacks(it) }
        resetCopyLabelRunnable = null

        answerCardRawText = rawText
        answerCardDisplayText = safeDisplayText
        answerCardIsError = isError

        if (answerCardView == null) {
            val b = currentSafeBounds()
            val cardWidth = (b.right - b.left - dp(28)).coerceIn(dp(260), dp(340))

            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                elevation = dp(10).toFloat()
            }

            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(8)
                }
            }

            val badge = makeOriginDiscBadge()
            val title = TextView(this).apply {
                setText(R.string.answer_card_title)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    marginStart = dp(8)
                }
            }

            val dismissBtn = TextView(this).apply {
                setText(R.string.overlay_close_symbol)
                contentDescription = getString(R.string.answer_card_dismiss)
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                minWidth = dp(28)
                minHeight = dp(28)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = makeCircleBg("#1E293B", "#475569")
                setOnClickListener {
                    triggerHaptic(HapticCue.CLICK)
                    hideAnswerCard()
                    controller()?.dismissAnswerCard()
                }
            }

            headerRow.addView(badge)
            headerRow.addView(title)
            headerRow.addView(dismissBtn)

            val scroll = MaxHeightScrollView(this, dp(ANSWER_CARD_MAX_HEIGHT_DP)).apply {
                isVerticalScrollBarEnabled = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(10)
                }
            }

            val bodyTv = TextView(this).apply {
                setTextColor(Color.parseColor("#F8FAFC"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setLineSpacing(dp(2).toFloat(), 1.15f)
                // Safety invariant: NEVER make links clickable in Answer Cards
                autoLinkMask = 0
                linksClickable = false
                movementMethod = null
            }
            scroll.addView(bodyTv)

            val actionsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }

            val copyBtn = TextView(this).apply {
                setText(R.string.answer_card_copy)
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = makePillBg("#1E293B", "#64748B")
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(8)
                }
                setOnClickListener {
                    copyAnswerToClipboard()
                }
            }

            val insertBtn = TextView(this).apply {
                setText(R.string.answer_card_insert)
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#0F172A"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = makePillBg("#38BDF8", "#BAE6FD")
                setOnClickListener {
                    if (!answerCardIsError && answerCardRawText.isNotBlank()) {
                        triggerHaptic(HapticCue.CLICK)
                        val textToInsert = answerCardRawText
                        hideAnswerCard()
                        controller()?.dismissAnswerCard()
                        // Routes through SkyTapController -> submitCommand -> SafetyGate
                        controller()?.insertAnswerText(textToInsert)
                    }
                }
            }

            actionsRow.addView(copyBtn)
            actionsRow.addView(insertBtn)

            container.addView(headerRow)
            container.addView(scroll)
            container.addView(actionsRow)

            val params = WindowManager.LayoutParams(
                cardWidth,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = b.top + dp(14)
            }

            if (!addOverlayViewSafe(container, params)) return
            answerCardView = container
            answerCardParams = params
            answerBodyTextView = bodyTv
            answerCopyBtn = copyBtn
            answerInsertBtn = insertBtn
        }

        answerCardView?.background = makeRoundedRectBg(
            "#F20F172A",
            if (isError) "#EF4444" else "#38BDF8",
            dp(18).toFloat()
        )
        answerBodyTextView?.text = safeDisplayText
        answerCopyBtn?.setText(R.string.answer_card_copy)

        val canInsert = !isError && safeDisplayText.isNotEmpty()
        answerInsertBtn?.let { btn ->
            btn.isEnabled = canInsert
            btn.alpha = if (canInsert) 1.0f else 0.42f
        }

        if (!pinned) {
            val words = safeDisplayText.split(WHITESPACE_SPLIT_REGEX).count { it.isNotEmpty() }
            val durationMs = (ANSWER_AUTO_DISMISS_BASE_MS + ANSWER_AUTO_DISMISS_PER_WORD_MS * words)
                .coerceAtMost(ANSWER_AUTO_DISMISS_MAX_MS)
            val hide = Runnable {
                hideAnswerCard()
            }
            hideAnswerRunnable = hide
            mainHandler.postDelayed(hide, durationMs)
        }
    }

    private fun copyAnswerToClipboard() {
        val text = answerCardDisplayText
        if (text.isEmpty()) return
        triggerHaptic(HapticCue.CLICK)
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        runCatching {
            cm?.setPrimaryClip(ClipData.newPlainText(getString(R.string.answer_card_title), text))
        }
        answerCopyBtn?.setText(R.string.answer_card_copied)
        resetCopyLabelRunnable?.let { mainHandler.removeCallbacks(it) }
        val reset = Runnable {
            answerCopyBtn?.setText(R.string.answer_card_copy)
            resetCopyLabelRunnable = null
        }
        resetCopyLabelRunnable = reset
        mainHandler.postDelayed(reset, 1_500L)
    }

    private fun hideAnswerCard() {
        hideAnswerRunnable?.let { mainHandler.removeCallbacks(it) }
        hideAnswerRunnable = null
        resetCopyLabelRunnable?.let { mainHandler.removeCallbacks(it) }
        resetCopyLabelRunnable = null
        answerCardView?.let { runCatching { wm.removeView(it) } }
        answerCardView = null
        answerCardParams = null
        answerBodyTextView = null
        answerCopyBtn = null
        answerInsertBtn = null
        answerCardRawText = ""
        answerCardDisplayText = ""
        answerCardIsError = false
    }

    // =========================================================================
    // Confirmation Card: 500ms Settle Guard & Circular Countdown Ring (P0.5)
    // =========================================================================

    private fun updateConfirmationCard(pending: PendingConfirmation?) {
        // Ignore unrelated uiState emissions while the same confirmation is still active
        if (pending === activeConfirmation) return

        confirmCountdownJob?.cancel()
        confirmCountdownJob = null
        val previousPending = activeConfirmation
        activeConfirmation = pending
        confirmCardView?.let { runCatching { wm.removeView(it) } }
        confirmCardView = null
        previousPending?.resolve(false)

        if (pending == null) return

        val b = currentSafeBounds()
        val cardWidth = (b.right - b.left - dp(28)).coerceIn(dp(280), dp(340))

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            background = makeRoundedRectBg("#F50F172A", "#F59E0B", dp(18).toFloat())
            elevation = dp(12).toFloat()
        }

        // Fail-closed invariant: detach resolves false
        container.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                if (activeConfirmation === pending) {
                    pending.resolve(false)
                }
            }
        })

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginEnd = dp(12)
            }
        }

        val title = TextView(this).apply {
            setText(if (pending.alwaysAsk) R.string.confirm_security_title else R.string.confirm_action_title)
            setTextColor(Color.parseColor("#FCD34D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val summary = TextView(this).apply {
            text = pending.summary
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(4), 0, dp(3))
        }
        val reason = TextView(this).apply {
            text = pending.reason
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        textCol.addView(title)
        textCol.addView(summary)
        textCol.addView(reason)

        val totalSec = pending.timeoutSec.coerceAtLeast(1)
        val totalMs = totalSec * 1_000L

        val countdownRing = CountdownRingView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
            updateProgress(1f, totalSec)
        }

        topRow.addView(textCol)
        topRow.addView(countdownRing)

        val countdownText = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(8), 0, dp(10))
            text = getString(R.string.confirm_auto_cancel_countdown, totalSec)
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val cancelBtn = Button(this).apply {
            setText(R.string.confirm_cancel)
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = makePillBg("#334155", "#64748B")
            setOnClickListener {
                triggerHaptic(HapticCue.CLICK)
                pending.resolve(false)
            }
        }
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), 1)
        }

        val shownAtMs = pending.shownAtMs
        val initialElapsed = (SystemClock.uptimeMillis() - shownAtMs).coerceAtLeast(0L)
        val initialSettled = initialElapsed >= CONFIRM_SETTLE_MS

        val approveBtn = Button(this).apply {
            setText(if (initialSettled) R.string.confirm_now else R.string.confirm_settling)
            setTextColor(Color.parseColor("#0F172A"))
            isAllCaps = false
            isEnabled = initialSettled
            alpha = if (initialSettled) 1.0f else 0.45f
            background = makePillBg("#38BDF8", "#BAE6FD")
            setOnClickListener {
                // Anti-accidental-tap 500ms settle guard (defense-in-depth)
                if (SystemClock.uptimeMillis() - shownAtMs < CONFIRM_SETTLE_MS) {
                    return@setOnClickListener
                }
                triggerHaptic(HapticCue.CONFIRM)
                pending.resolve(true)
            }
        }
        row.addView(cancelBtn)
        row.addView(spacer)
        row.addView(approveBtn)

        container.addView(topRow)
        container.addView(countdownText)
        container.addView(row)

        val params = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(88)
        }

        if (!addOverlayViewSafe(container, params)) {
            pending.resolve(false)
            activeConfirmation = null
            return
        }
        confirmCardView = container

        confirmCountdownJob = scope.launch {
            val startAt = SystemClock.uptimeMillis()
            val deadlineAt = startAt + totalMs
            var lastShownSec = -1
            var settled = initialSettled

            while (true) {
                val now = SystemClock.uptimeMillis()
                if (!settled && (now - shownAtMs) >= CONFIRM_SETTLE_MS) {
                    settled = true
                    approveBtn.isEnabled = true
                    approveBtn.alpha = 1.0f
                    approveBtn.setText(R.string.confirm_now)
                }

                val remainingMs = (deadlineAt - now).coerceAtLeast(0L)
                val fraction = (remainingMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
                val remainingSec = ((remainingMs + 999L) / 1_000L).toInt().coerceAtLeast(0)
                countdownRing.updateProgress(fraction, remainingSec)

                if (remainingSec != lastShownSec && remainingSec > 0) {
                    lastShownSec = remainingSec
                    countdownText.text = getString(R.string.confirm_auto_cancel_countdown, remainingSec)
                }

                if (remainingMs <= 0L) {
                    pending.resolve(false)
                    break
                }
                delay(CONFIRM_TICK_MS)
            }
        }
    }

    // =========================================================================
    // Haptics, IME, WindowManager & Geometry Helpers
    // =========================================================================

    private fun triggerHaptic(cue: HapticCue) {
        if (tryPredefinedVibration(cue)) return

        val view = orbHostView ?: commandSheetView ?: confirmCardView ?: return
        val constant = when (cue) {
            HapticCue.CLICK -> HapticFeedbackConstants.CONTEXT_CLICK
            HapticCue.DOUBLE_CLICK, HapticCue.CONFIRM -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    HapticFeedbackConstants.CONFIRM
                } else {
                    HapticFeedbackConstants.CONTEXT_CLICK
                }
            }
            HapticCue.ERROR -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    HapticFeedbackConstants.REJECT
                } else {
                    HapticFeedbackConstants.LONG_PRESS
                }
            }
        }
        runCatching { view.performHapticFeedback(constant) }
    }

    @SuppressLint("MissingPermission")
    private fun tryPredefinedVibration(cue: HapticCue): Boolean {
        val hasVibratePermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.VIBRATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasVibratePermission) return false

        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        } ?: return false
        if (!vibrator.hasVibrator()) return false

        val effectId = when (cue) {
            HapticCue.CLICK -> VibrationEffect.EFFECT_CLICK
            HapticCue.DOUBLE_CLICK -> VibrationEffect.EFFECT_DOUBLE_CLICK
            HapticCue.CONFIRM -> VibrationEffect.EFFECT_CLICK
            HapticCue.ERROR -> VibrationEffect.EFFECT_DOUBLE_CLICK
        }
        return runCatching {
            vibrator.vibrate(VibrationEffect.createPredefined(effectId))
            true
        }.getOrDefault(false)
    }

    private fun showSoftKeyboard(target: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        runCatching { imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT) }
    }

    private fun hideSoftKeyboard(target: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        runCatching { imm.hideSoftInputFromWindow(target.windowToken, 0) }
    }

    private fun currentSafeBounds(): SafeBounds {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.currentWindowMetrics
            val b = metrics.bounds
            val w = b.width().coerceAtLeast(320)
            val h = b.height().coerceAtLeast(320)
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            val left = insets.left.coerceIn(0, w / 4)
            val right = (w - insets.right).coerceAtLeast(left + 200)
            val top = insets.top.coerceAtLeast(dp(24))
            val bottom = (h - insets.bottom.coerceAtLeast(dp(24))).coerceAtLeast(top + 200)
            return SafeBounds(w, h, left, top, right, bottom)
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        val w = dm.widthPixels.coerceAtLeast(320)
        val h = dm.heightPixels.coerceAtLeast(320)
        val top = dp(28)
        val bottom = (h - dp(48)).coerceAtLeast(top + 200)
        return SafeBounds(w, h, 0, top, w, bottom)
    }

    private fun screenLeftToWindowX(screenLeft: Int, viewWidth: Int, screenWidth: Int): Int {
        val isRtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        return if (isRtl) {
            (screenWidth - viewWidth - screenLeft).coerceAtLeast(0)
        } else {
            screenLeft.coerceAtLeast(0)
        }
    }

    private fun addOverlayViewSafe(view: View, params: WindowManager.LayoutParams): Boolean {
        return runCatching {
            wm.addView(view, params)
            true
        }.getOrElse { err ->
            if (err is WindowManager.BadTokenException || err is SecurityException) {
                stopSelf()
            }
            false
        }
    }

    private fun updateOverlayLayoutSafe(view: View, params: WindowManager.LayoutParams) {
        runCatching {
            wm.updateViewLayout(view, params)
        }.onFailure { err ->
            if (err is WindowManager.BadTokenException || err is SecurityException) {
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        _isRunning.value = false
        SkyTapQuickSettingsTile.requestListeningState(this)

        mainHandler.removeCallbacksAndMessages(null)
        pendingSingleTapRunnable = null
        idleDimRunnable = null
        hideAnswerRunnable = null
        resetCopyLabelRunnable = null
        clearSheetNoticeRunnable = null

        edgeSnapAnimator?.cancel()
        edgeSnapAnimator = null
        orbHaloView?.stop()
        orbHostView?.animate()?.cancel()

        observerJob?.cancel()
        observerJob = null
        rmsObserverJob?.cancel()
        rmsObserverJob = null
        confirmCountdownJob?.cancel()
        confirmCountdownJob = null

        // Fail-closed invariant: resolve any lingering confirmation as denied
        activeConfirmation?.resolve(false)
        activeConfirmation = null

        lastAnswerCardId = -1L
        lastDisplayedReply = ""
        isCommandSheetOpen = false
        isCommandSheetFocused = false
        scope.cancel()

        listOf(
            canvasView,
            orbHostView,
            statusPillView,
            commandSheetView,
            confirmCardView,
            answerCardView
        ).forEach { view ->
            if (view != null) runCatching { wm.removeView(view) }
        }
        canvasView = null
        orbHostView = null
        orbHaloView = null
        orbLabelView = null
        orbParams = null
        statusPillView = null
        statusPillParams = null
        statusDotView = null
        statusPillTextView = null
        statusPillStopBtn = null
        statusPillClearGuideBtn = null
        statusPillVisionBtn = null
        clearCommandSheetRefs()
        confirmCardView = null
        answerCardView = null
        answerCardParams = null
        answerBodyTextView = null
        answerCopyBtn = null
        answerInsertBtn = null

        instanceRef = WeakReference(null)
        super.onDestroy()
    }

    private fun makeOriginDiscBadge(): TextView = TextView(this).apply {
        setText(R.string.overlay_badge_letter)
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor("#0F172A"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.DEFAULT_BOLD
        background = makeCircleBg("#38BDF8", "#BAE6FD")
        layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
    }

    private fun makeCircleBg(fillHex: String, strokeHex: String): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(fillHex))
            setStroke(dp(2), Color.parseColor(strokeHex))
        }

    private fun makePillBg(fillHex: String, strokeHex: String): GradientDrawable =
        makeRoundedRectBg(fillHex, strokeHex, dp(24).toFloat())

    private fun makeRoundedRectBg(fillHex: String, strokeHex: String, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun normalizeOrbSizeKey(raw: String): String = when (raw.trim().lowercase(Locale.ROOT)) {
        "compact" -> "compact"
        "large" -> "large"
        else -> "normal"
    }

    private fun orbDiameterForKey(key: String): Int = when (key) {
        "compact" -> dp(48)
        "large" -> dp(68)
        else -> dp(58)
    }

    private fun orbFontSpForKey(key: String): Float = when (key) {
        "compact" -> 18f
        "large" -> 26f
        else -> 22f
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.overlay_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "skytap_overlay_channel"
        const val NOTIFICATION_ID = 4101
        const val ACTION_STOP = "com.skytap.mobile.STOP_OVERLAY"
        const val ACTION_TALK = "com.skytap.mobile.TALK_FROM_OVERLAY"

        private const val REQUEST_CODE_OPEN_APP = 0
        private const val REQUEST_CODE_TALK = 101
        private const val REQUEST_CODE_STOP = 102

        private const val ORB_HALO_PAD_DP = 14
        private const val ORB_EDGE_MARGIN_DP = 4
        private const val ANSWER_CARD_MAX_HEIGHT_DP = 240
        private const val LONG_PRESS_MS = 500L
        private const val DOUBLE_TAP_WINDOW_MS = 260L
        private const val EDGE_SNAP_DURATION_MS = 220L
        private const val IDLE_DIM_DELAY_MS = 3_000L
        private const val IDLE_ORB_ALPHA = 0.65f
        private const val CONFIRM_SETTLE_MS = 500L
        private const val CONFIRM_TICK_MS = 50L
        private const val ANSWER_AUTO_DISMISS_BASE_MS = 4_000L
        private const val ANSWER_AUTO_DISMISS_PER_WORD_MS = 50L
        private const val ANSWER_AUTO_DISMISS_MAX_MS = 12_000L

        private val MD_LINK_REGEX = Regex("\\[([^\\]]+)]\\([^)]*\\)")
        private val RAW_URL_REGEX = Regex("(?:https?://|www\\.)\\S+", RegexOption.IGNORE_CASE)
        private val EMPTY_PARENS_REGEX = Regex("\\(\\s*\\)")
        private val MD_HEADING_REGEX = Regex("^#{1,6}\\s+")
        private val MD_BULLET_REGEX = Regex("^\\s*[-*+]\\s+")
        private val MD_INLINE_DECOR_REGEX = Regex("[`*_~]+")
        private val MULTI_SPACE_REGEX = Regex("[ \\t]{2,}")
        private val WHITESPACE_SPLIT_REGEX = Regex("\\s+")

        @Volatile
        private var instanceRef = WeakReference<FloatingCompanionService>(null)

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun current(): FloatingCompanionService? = instanceRef.get()

        fun start(context: Context) {
            context.startForegroundService(Intent(context, FloatingCompanionService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingCompanionService::class.java))
        }

        internal fun areAnimatorsEnabledSafe(): Boolean = runCatching {
            ValueAnimator.areAnimatorsEnabled()
        }.getOrDefault(true)

        /**
         * Formats Answer Card text into clean, readable plain/bulleted text with all markdown links
         * and raw URLs stripped so answers can never present clickable links past SafetyGate.
         */
        internal fun formatSafeAnswerText(raw: String): String {
            if (raw.isBlank()) return ""
            val lines = raw.replace("\r\n", "\n").split('\n')
            val out = ArrayList<String>(lines.size)
            var lastWasBlank = true
            for (rawLine in lines) {
                var line = MD_LINK_REGEX.replace(rawLine, "$1")
                line = RAW_URL_REGEX.replace(line, "")
                line = EMPTY_PARENS_REGEX.replace(line, "")
                line = MD_HEADING_REGEX.replace(line, "")
                line = MD_BULLET_REGEX.replace(line, "• ")
                line = MD_INLINE_DECOR_REGEX.replace(line, "")
                line = MULTI_SPACE_REGEX.replace(line, " ").trim()
                if (line.isEmpty()) {
                    if (!lastWasBlank) {
                        out.add("")
                        lastWasBlank = true
                    }
                } else {
                    out.add(line)
                    lastWasBlank = false
                }
            }
            while (out.isNotEmpty() && out.last().isEmpty()) {
                out.removeAt(out.lastIndex)
            }
            return out.joinToString("\n")
        }
    }
}
