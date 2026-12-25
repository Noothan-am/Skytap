package com.skytap.mobile.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.ServiceCompat
import com.skytap.core.model.CompanionState
import com.skytap.mobile.MainActivity
import com.skytap.mobile.R
import com.skytap.mobile.SkyTapApplication
import com.skytap.mobile.controller.PendingConfirmation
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
import kotlin.math.abs

/**
 * Floating SkyTap Companion Overlay Service:
 * - Draggable status orb on top of any app (tap = Push-to-Talk, long-press = open SkyTap).
 * - Full-screen non-touchable OverlayCanvasView for Dry-run ripples & Guide drawings.
 * - Floating Emergency STOP pill whenever SkyTap is actively planning/acting.
 * - Floating Confirmation Countdown Pill (Cancel / Now) for risky actions.
 * - Compact answer toast bubble for `say` and `done` messages.
 */
class FloatingCompanionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager

    private var canvasView: OverlayCanvasView? = null
    private var orbView: CompanionOrbView? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var stopPillView: TextView? = null
    private var confirmCardView: LinearLayout? = null
    private var replyBubbleView: TextView? = null

    private var observerJob: Job? = null
    private var confirmCountdownJob: Job? = null
    private var activeConfirmation: PendingConfirmation? = null
    private var lastDisplayedReply: String = ""
    private var hideReplyRunnable: Runnable? = null

    private class CompanionOrbView(context: Context) : TextView(context) {
        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instanceRef = WeakReference(this)
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always call startForeground before any early stopSelf() to avoid
        // ForegroundServiceDidNotStartInTimeException when started via startForegroundService().
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("SkyTap Companion Active")
            .setContentText("Tap the floating orb to speak • Volume Up+Down stops immediately")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()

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
            return START_NOT_STICKY
        }

        if (!attachOverlayViews()) {
            stopSelf()
            return START_NOT_STICKY
        }
        observeControllerState()
        _isRunning.value = true
        return START_NOT_STICKY
    }

    fun canvas(): OverlayCanvasView? = canvasView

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

        if (orbView == null) {
            val sizePx = dp(60)
            val orb = CompanionOrbView(this).apply {
                text = "✦"
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                elevation = dp(8).toFloat()
                background = makeCircleBg("#0EA5E9", "#E0F2FE")
                setOnClickListener {
                    val controller = (application as? SkyTapApplication)?.controller
                    controller?.toggleVoiceFromOverlay()
                }
            }

            val params = WindowManager.LayoutParams(
                sizePx,
                sizePx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(16)
                y = dp(240)
            }

            var initialX = 0
            var initialY = 0
            var downX = 0f
            var downY = 0f
            var moved = false
            var longPressTriggered = false
            val longPressRunnable = Runnable {
                longPressTriggered = true
                val open = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                runCatching { startActivity(open) }
            }

            orb.setOnTouchListener { view, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        downX = event.rawX
                        downY = event.rawY
                        moved = false
                        longPressTriggered = false
                        mainHandler.postDelayed(longPressRunnable, 550L)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (downX - event.rawX).toInt()
                        val dy = (event.rawY - downY).toInt()
                        if (abs(dx) > dp(8) || abs(dy) > dp(8)) {
                            moved = true
                            mainHandler.removeCallbacks(longPressRunnable)
                            params.x = (initialX + dx).coerceAtLeast(0)
                            params.y = (initialY + dy).coerceAtLeast(dp(40))
                            updateOverlayLayoutSafe(orb, params)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        mainHandler.removeCallbacks(longPressRunnable)
                        if (!moved && !longPressTriggered && event.action == MotionEvent.ACTION_UP) {
                            view.performClick()
                        }
                        true
                    }
                    else -> false
                }
            }

            if (!addOverlayViewSafe(orb, params)) return false
            orbView = orb
            orbParams = params
        }
        return true
    }

    private fun observeControllerState() {
        val controller = (application as? SkyTapApplication)?.controller ?: return
        observerJob?.cancel()
        observerJob = scope.launch {
            controller.uiState.collect { state ->
                updateOrbVisual(state.companionState)
                updateStopPill(
                    visible = state.isRunning ||
                        state.companionState == CompanionState.LISTENING ||
                        state.companionState == CompanionState.GUIDING
                )
                updateConfirmationCard(state.pendingConfirmation)
                if (state.latestReply.isBlank()) {
                    lastDisplayedReply = ""
                } else if (state.latestReply != lastDisplayedReply) {
                    lastDisplayedReply = state.latestReply
                    showReplyBubble(state.latestReply)
                }
            }
        }
    }

    private fun updateOrbVisual(state: CompanionState) {
        val orb = orbView ?: return
        val (symbol, fill, stroke) = when (state) {
            CompanionState.IDLE -> Triple("✦", "#0F172A", "#38BDF8")
            CompanionState.LISTENING -> Triple("🎙", "#0284C7", "#7DD3FC")
            CompanionState.THINKING -> Triple("⋯", "#4F46E5", "#A5B4FC")
            CompanionState.ACTING -> Triple("⚡", "#059669", "#6EE7B7")
            CompanionState.CONFIRMING -> Triple("!", "#D97706", "#FDE68A")
            CompanionState.GUIDING -> Triple("◎", "#7C3AED", "#DDD6FE")
            CompanionState.PAUSED -> Triple("❚❚", "#B45309", "#FCD34D")
            CompanionState.ERROR -> Triple("✕", "#DC2626", "#FCA5A5")
            CompanionState.DONE -> Triple("✓", "#15803D", "#86EFAC")
        }
        orb.text = symbol
        orb.background = makeCircleBg(fill, stroke)
    }

    private fun updateStopPill(visible: Boolean) {
        if (visible && stopPillView == null) {
            val pill = TextView(this).apply {
                setText(R.string.overlay_stop_pill)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(18), dp(10), dp(18), dp(10))
                background = makePillBg("#DC2626", "#FCA5A5")
                setOnClickListener {
                    (application as? SkyTapApplication)?.controller?.emergencyStop("Stopped via floating button")
                    canvasView?.clearAll()
                }
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(48)
            }
            if (addOverlayViewSafe(pill, params)) {
                stopPillView = pill
            }
        } else if (!visible && stopPillView != null) {
            runCatching { wm.removeView(stopPillView) }
            stopPillView = null
        }
    }

    private fun updateConfirmationCard(pending: PendingConfirmation?) {
        // Ignore unrelated uiState emissions while the same confirmation is still active
        if (pending === activeConfirmation) return

        confirmCountdownJob?.cancel()
        confirmCountdownJob = null
        confirmCardView?.let { runCatching { wm.removeView(it) } }
        confirmCardView = null
        activeConfirmation = pending

        if (pending == null) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            background = makeRoundedRectBg("#F20F172A", "#F59E0B", dp(18).toFloat())
        }

        val title = TextView(this).apply {
            setText(if (pending.alwaysAsk) R.string.confirm_security_title else R.string.confirm_action_title)
            setTextColor(Color.parseColor("#FCD34D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        val summary = TextView(this).apply {
            text = pending.summary
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(4), 0, dp(4))
        }
        val reason = TextView(this).apply {
            text = pending.reason
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        val countdown = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(6), 0, dp(10))
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val cancelBtn = Button(this).apply {
            setText(R.string.confirm_cancel)
            setTextColor(Color.WHITE)
            background = makePillBg("#334155", "#64748B")
            setOnClickListener { pending.resolve(false) }
        }
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), 1)
        }
        val approveBtn = Button(this).apply {
            setText(R.string.confirm_now)
            setTextColor(Color.parseColor("#0F172A"))
            background = makePillBg("#38BDF8", "#BAE6FD")
            setOnClickListener { pending.resolve(true) }
        }
        row.addView(cancelBtn)
        row.addView(spacer)
        row.addView(approveBtn)

        container.addView(title)
        container.addView(summary)
        container.addView(reason)
        container.addView(countdown)
        container.addView(row)

        val params = WindowManager.LayoutParams(
            dp(320),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(96)
        }

        if (!addOverlayViewSafe(container, params)) {
            pending.resolve(false)
            activeConfirmation = null
            return
        }
        confirmCardView = container

        confirmCountdownJob = scope.launch {
            var remainingSec = (pending.timeoutMs / 1000L).toInt().coerceAtLeast(1)
            while (remainingSec > 0) {
                countdown.text = getString(R.string.confirm_auto_cancel_countdown, remainingSec)
                delay(1000L)
                remainingSec--
            }
            pending.resolve(false)
        }
    }

    private fun showReplyBubble(text: String) {
        hideReplyRunnable?.let { mainHandler.removeCallbacks(it) }
        if (replyBubbleView == null) {
            val tv = TextView(this).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                background = makeRoundedRectBg("#E60F172A", "#38BDF8", dp(16).toFloat())
                maxWidth = dp(290)
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(102)
            }
            if (!addOverlayViewSafe(tv, params)) return
            replyBubbleView = tv
        }
        replyBubbleView?.text = text
        val hide = Runnable {
            replyBubbleView?.let { runCatching { wm.removeView(it) } }
            replyBubbleView = null
        }
        hideReplyRunnable = hide
        mainHandler.postDelayed(hide, 4_200L)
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
        mainHandler.removeCallbacksAndMessages(null)
        hideReplyRunnable = null
        observerJob?.cancel()
        observerJob = null
        confirmCountdownJob?.cancel()
        confirmCountdownJob = null
        activeConfirmation = null
        lastDisplayedReply = ""
        scope.cancel()
        listOf(canvasView, orbView, stopPillView, confirmCardView, replyBubbleView).forEach { view ->
            if (view != null) runCatching { wm.removeView(view) }
        }
        canvasView = null
        orbView = null
        stopPillView = null
        confirmCardView = null
        replyBubbleView = null
        instanceRef = WeakReference(null)
        super.onDestroy()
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
            setStroke(dp(2), Color.parseColor(strokeHex))
        }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SkyTap Floating Companion",
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "skytap_overlay_channel"
        const val NOTIFICATION_ID = 4101
        const val ACTION_STOP = "com.skytap.mobile.STOP_OVERLAY"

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
    }
}

