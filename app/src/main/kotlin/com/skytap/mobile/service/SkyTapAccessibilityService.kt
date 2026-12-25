package com.skytap.mobile.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.skytap.core.agent.ExecutionResult
import com.skytap.core.commands.MobileCommand
import com.skytap.core.commands.MobileNavAction
import com.skytap.core.commands.ScrollDirection
import com.skytap.core.model.AgentMode
import com.skytap.core.model.RectPx
import com.skytap.core.model.ScreenFrame
import com.skytap.core.model.UiElement
import com.skytap.core.safety.PasswordManagers
import com.skytap.mobile.SkyTapApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Native Android AccessibilityService powering SkyTap:
 * - Reads live interactive accessibility tree into numbered #N elements.
 * - Never reads or transmits text from password/secure fields; records their bounds for frame blackout.
 * - Executes Assist (Accessibility-first) and Touch (GestureDescription) actions.
 * - Hard-enforces Guide mode (refuses all mutating commands) and Dry-run mode (posts nothing).
 * - Hardware Kill Switch: Volume Up + Volume Down or double-tap Volume Down stops everything immediately.
 */
class SkyTapAccessibilityService : AccessibilityService() {

    private var volUpDown = false
    private var volDownDown = false
    private var lastVolDownTapMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            _foregroundPackage.value = pkg
        }
        val eventType = event.eventType
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        ) {
            if (pkg != packageName) {
                uiChangeCounter.incrementAndGet()
            }
        }
    }

    override fun onInterrupt() {
        // Trigger emergency stop if Android interrupts accessibility
        (application as? SkyTapApplication)?.controller?.emergencyStop("Accessibility interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        _isConnected.value = false
        instanceRef = WeakReference(null)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        _isConnected.value = false
        instanceRef = WeakReference(null)
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP) {
            volUpDown = event.action == KeyEvent.ACTION_DOWN
        } else if (code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val isDown = event.action == KeyEvent.ACTION_DOWN
            val wasDown = volDownDown
            volDownDown = isDown
            if (isDown && !wasDown && event.repeatCount == 0) {
                val now = SystemClock.uptimeMillis()
                if (now - lastVolDownTapMs <= 550L) {
                    val controller = (application as? SkyTapApplication)?.controller
                    if (controller?.isActiveOrListening() == true) {
                        controller.emergencyStop("Stopped by double-tap Volume Down")
                        lastVolDownTapMs = 0L
                        return true
                    }
                }
                lastVolDownTapMs = now
            }
        }

        if (volUpDown && volDownDown && event.repeatCount == 0) {
            val controller = (application as? SkyTapApplication)?.controller
            if (controller?.isActiveOrListening() == true) {
                controller.emergencyStop("Stopped by Volume Up + Down kill switch")
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    /**
     * Collect current screen's accessibility tree (passwords scrubbed, bounds recorded for blackout).
     * Scans all visible windows for password managers and scans the full tree for password bounds
     * even past the element cap or deep hierarchies.
     */
    fun snapshotUiTree(
        screenWidth: Int,
        screenHeight: Int,
        protectPasswordManagers: Boolean = true
    ): ScreenFrame {
        val elements = mutableListOf<UiElement>()
        val passwordBounds = mutableListOf<RectPx>()
        var nextId = 1

        val activeRoot = rootInActiveWindow
        val activeWindowId = activeRoot?.windowId ?: -1
        val activePkg = activeRoot?.packageName?.toString().orEmpty().ifBlank { _foregroundPackage.value }

        // Inspect all visible interactive windows (covers split-screen / autofill password managers)
        val extraRoots = mutableListOf<AccessibilityNodeInfo>()
        var passwordMgrPkg: String? = if (PasswordManagers.isPasswordManager(activePkg)) activePkg else null
        val visibleWindows = runCatching { windows }.getOrNull().orEmpty()
        for (window in visibleWindows) {
            val winRoot = runCatching { window.root }.getOrNull() ?: continue
            val winPkg = winRoot.packageName?.toString().orEmpty()
            if (passwordMgrPkg == null && PasswordManagers.isPasswordManager(winPkg)) {
                passwordMgrPkg = winPkg
            }
            if (winRoot.windowId != activeWindowId) {
                extraRoots.add(winRoot)
            } else {
                recycleIfNeeded(winRoot)
            }
        }

        val isPasswordMgr = passwordMgrPkg != null
        if (isPasswordMgr && protectPasswordManagers) {
            recycleIfNeeded(activeRoot)
            extraRoots.forEach { recycleIfNeeded(it) }
            val blockedPkg = passwordMgrPkg ?: activePkg
            // Fail closed: do NOT expose any element text when a password manager is visible
            return ScreenFrame(
                width = screenWidth,
                height = screenHeight,
                packageName = blockedPkg,
                appLabel = resolveAppLabel(blockedPkg),
                elements = emptyList(),
                passwordBounds = listOf(RectPx(0, 0, screenWidth, screenHeight)),
                isPasswordManagerForeground = true
            )
        }

        val appLabel = resolveAppLabel(activePkg)

        // Iterative DFS to avoid stack overflow on deep WebViews and guarantee every password
        // field in the full tree is captured in passwordBounds even after elements.size >= 85.
        data class WalkItem(
            val node: AccessibilityNodeInfo,
            val inDialog: Boolean,
            val depth: Int,
            val collectElements: Boolean
        )

        fun scanTree(root: AccessibilityNodeInfo, collectElements: Boolean) {
            val stack = ArrayDeque<WalkItem>()
            stack.addLast(WalkItem(root, inDialog = false, depth = 0, collectElements = collectElements))
            val rect = Rect()
            var visited = 0
            while (stack.isNotEmpty() && visited < MAX_SCAN_NODES) {
                val item = stack.removeLast()
                val node = item.node
                visited++
                try {
                    if (!node.isVisibleToUser) continue

                    node.getBoundsInScreen(rect)
                    val bounds = RectPx(
                        rect.left.coerceIn(0, screenWidth),
                        rect.top.coerceIn(0, screenHeight),
                        rect.right.coerceIn(0, screenWidth),
                        rect.bottom.coerceIn(0, screenHeight)
                    )
                    val isPass = node.isPassword
                    if (isPass && bounds.width > 0 && bounds.height > 0) {
                        passwordBounds.add(bounds)
                    }

                    val cls = node.className?.toString().orEmpty()
                    val dialogHere = item.inDialog ||
                        cls.contains("Dialog", ignoreCase = true) ||
                        cls.contains("Alert", ignoreCase = true)

                    val canCollectElement = item.collectElements &&
                        item.depth <= MAX_ELEMENT_DEPTH &&
                        (elements.size < MAX_ELEMENTS || (dialogHere && elements.size < MAX_COLLECT_CANDIDATES))
                    if (canCollectElement) {
                        val role = simplifyRole(cls)
                        val rawText = if (isPass) "" else node.text?.toString().orEmpty().trim()
                        val desc = if (isPass) "" else node.contentDescription?.toString().orEmpty().trim()
                        val hint = node.hintText?.toString().orEmpty().trim()
                        val viewId = node.viewIdResourceName?.toString().orEmpty()

                        val interesting = (node.isClickable || node.isEditable || node.isScrollable ||
                            node.isFocusable || isPass || rawText.isNotEmpty() || desc.isNotEmpty()) &&
                            bounds.width >= 6 && bounds.height >= 6

                        if (interesting && (node.isClickable || node.isEditable || node.isScrollable ||
                                isPass || rawText.length in 1..120 || desc.isNotEmpty())
                        ) {
                            elements.add(
                                UiElement(
                                    id = nextId++,
                                    role = role,
                                    text = rawText.take(120),
                                    contentDescription = desc.take(120),
                                    hint = hint.take(80),
                                    viewId = viewId,
                                    bounds = bounds,
                                    clickable = node.isClickable,
                                    editable = node.isEditable,
                                    scrollable = node.isScrollable,
                                    focused = node.isFocused,
                                    isPassword = isPass,
                                    inDialog = dialogHere,
                                    packageName = node.packageName?.toString().orEmpty(),
                                    enabled = node.isEnabled,
                                    checked = node.isChecked || node.isSelected
                                )
                            )
                        }
                    }

                    // Push children in reverse order so DFS visits in natural pre-order
                    val count = node.childCount
                    for (i in count - 1 downTo 0) {
                        val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                        stack.addLast(
                            WalkItem(
                                node = child,
                                inDialog = dialogHere,
                                depth = item.depth + 1,
                                collectElements = item.collectElements
                            )
                        )
                    }
                } finally {
                    recycleIfNeeded(node)
                }
            }
            // Recycle any remaining unvisited nodes on the stack
            while (stack.isNotEmpty()) {
                recycleIfNeeded(stack.removeLast().node)
            }
        }

        if (activeRoot != null) {
            scanTree(activeRoot, collectElements = true)
        }
        // Scan additional visible windows for password bounds (e.g. split-screen / autofill)
        for (otherRoot in extraRoots) {
            scanTree(otherRoot, collectElements = false)
        }

        val orderedElements = prioritizeDialogElements(elements, MAX_ELEMENTS)

        return ScreenFrame(
            width = screenWidth,
            height = screenHeight,
            packageName = activePkg,
            appLabel = appLabel,
            elements = orderedElements,
            passwordBounds = passwordBounds,
            isPasswordManagerForeground = isPasswordMgr
        )
    }

    /**
     * Execute one MobileCommand on Android.
     * Enforces Guide hard-lock and Dry-run no-injection guarantees inside the executor itself.
     */
    suspend fun executeCommand(
        command: MobileCommand,
        frame: ScreenFrame,
        mode: AgentMode
    ): ExecutionResult {
        // Hard-lock inside the executor: Guide mode NEVER performs mutating actions
        if (mode == AgentMode.GUIDE && !command.isGuideAllowed) {
            return ExecutionResult(ok = false, message = "Executor refused mutating command in Guide mode")
        }

        // Dry-run posts zero input events
        if (mode == AgentMode.DRY_RUN) {
            return ExecutionResult(
                ok = true,
                message = "Dry-run previewed: ${command.redactedSummary(frame.elements)}",
                dryRunSimulated = true
            )
        }

        return when (command) {
            is MobileCommand.Tap -> {
                val ok = dispatchTapGesture(command.x.toFloat(), command.y.toFloat(), 60L)
                ExecutionResult(ok, if (ok) "Tapped (${command.x}, ${command.y})" else "Tap gesture failed")
            }

            is MobileCommand.DoubleTap -> {
                val first = dispatchTapGesture(command.x.toFloat(), command.y.toFloat(), 50L)
                kotlinx.coroutines.delay(90L)
                val second = dispatchTapGesture(command.x.toFloat(), command.y.toFloat(), 50L)
                ExecutionResult(first && second, if (first && second) "Double-tapped (${command.x}, ${command.y})" else "Double-tap failed")
            }

            is MobileCommand.LongPress -> {
                val ok = dispatchTapGesture(command.x.toFloat(), command.y.toFloat(), command.durationMs)
                ExecutionResult(ok, if (ok) "Long-pressed (${command.x}, ${command.y})" else "Long-press failed")
            }

            is MobileCommand.Swipe -> {
                val ok = dispatchSwipeGesture(
                    command.x1.toFloat(), command.y1.toFloat(),
                    command.x2.toFloat(), command.y2.toFloat(),
                    command.durationMs
                )
                ExecutionResult(ok, if (ok) "Swiped" else "Swipe gesture failed")
            }

            is MobileCommand.Scroll -> {
                val ok = performScreenScroll(command.direction, command.amountFraction, frame.width, frame.height)
                ExecutionResult(ok, if (ok) "Scrolled ${command.direction.name.lowercase()}" else "Scroll failed")
            }

            is MobileCommand.ElementPress -> {
                val target = frame.elementById(command.elementId)
                    ?: return ExecutionResult(false, staleTargetMessage(command.elementId))
                val node = findLiveNode(target, requiredCapability = NodeCapability.CLICKABLE)
                if (node == null) {
                    if (shouldFallbackToGestureOnMissingNode(mode)) {
                        val tapOk = dispatchTapGesture(target.bounds.centerX.toFloat(), target.bounds.centerY.toFloat(), 60L)
                        return ExecutionResult(tapOk, if (tapOk) "Tapped #${command.elementId} bounds" else "Could not press #${command.elementId}")
                    }
                    return ExecutionResult(false, staleTargetMessage(command.elementId))
                }
                val axOk = try {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } finally {
                    recycleIfNeeded(node)
                }
                if (axOk) {
                    ExecutionResult(true, "Pressed #${command.elementId} via Accessibility")
                } else {
                    val tapOk = dispatchTapGesture(target.bounds.centerX.toFloat(), target.bounds.centerY.toFloat(), 60L)
                    ExecutionResult(tapOk, if (tapOk) "Tapped #${command.elementId} bounds" else "Could not press #${command.elementId}")
                }
            }

            is MobileCommand.ElementDoubleTap -> {
                val target = frame.elementById(command.elementId)
                    ?: return ExecutionResult(false, staleTargetMessage(command.elementId))
                val node = findLiveNode(target, requiredCapability = NodeCapability.CLICKABLE)
                    ?: return ExecutionResult(false, staleTargetMessage(command.elementId))
                val firstAx = try {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } finally {
                    recycleIfNeeded(node)
                }
                if (firstAx) {
                    kotlinx.coroutines.delay(90L)
                    val secondNode = findLiveNode(target, requiredCapability = NodeCapability.CLICKABLE)
                    val secondAx = try {
                        secondNode?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                    } finally {
                        recycleIfNeeded(secondNode)
                    }
                    if (secondAx) {
                        ExecutionResult(true, "Double-tapped #${command.elementId} via Accessibility")
                    } else {
                        val secondTap = dispatchTapGesture(target.bounds.centerX.toFloat(), target.bounds.centerY.toFloat(), 50L)
                        ExecutionResult(secondTap, if (secondTap) "Double-tapped #${command.elementId}" else "Second tap failed on #${command.elementId}")
                    }
                } else {
                    val first = dispatchTapGesture(target.bounds.centerX.toFloat(), target.bounds.centerY.toFloat(), 50L)
                    kotlinx.coroutines.delay(90L)
                    val second = dispatchTapGesture(target.bounds.centerX.toFloat(), target.bounds.centerY.toFloat(), 50L)
                    ExecutionResult(
                        first && second,
                        if (first && second) "Double-tapped #${command.elementId} bounds" else "Double-tap failed on #${command.elementId}"
                    )
                }
            }

            is MobileCommand.ElementLongPress -> {
                val target = frame.elementById(command.elementId)
                    ?: return ExecutionResult(false, "Element #${command.elementId} not found")
                val node = findLiveNode(target, requiredCapability = NodeCapability.CLICKABLE)
                val axOk = try {
                    node?.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) == true
                } finally {
                    recycleIfNeeded(node)
                }
                if (axOk) {
                    ExecutionResult(true, "Long-pressed #${command.elementId} via Accessibility")
                } else {
                    val ok = dispatchTapGesture(target.bounds.centerX.toFloat(), target.bounds.centerY.toFloat(), 650L)
                    ExecutionResult(ok, if (ok) "Long-pressed #${command.elementId}" else "Long-press failed")
                }
            }

            is MobileCommand.ElementFocus -> {
                val target = frame.elementById(command.elementId)
                    ?: return ExecutionResult(false, "Element #${command.elementId} not found")
                val node = findLiveNode(target, requiredCapability = NodeCapability.EDITABLE)
                val focused = try {
                    node?.performAction(AccessibilityNodeInfo.ACTION_FOCUS) == true
                } finally {
                    recycleIfNeeded(node)
                }
                val ok = focused ||
                    dispatchTapGesture(target.bounds.centerX.toFloat(), target.bounds.centerY.toFloat(), 50L)
                ExecutionResult(ok, if (ok) "Focused #${command.elementId}" else "Focus failed")
            }

            is MobileCommand.ElementType -> {
                val target = frame.elementById(command.elementId)
                    ?: return ExecutionResult(false, "Element #${command.elementId} not found")
                val node = findLiveNode(target, requiredCapability = NodeCapability.EDITABLE)
                    ?: return ExecutionResult(false, "Could not resolve live input #${command.elementId}")
                val ok = try {
                    node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, command.text)
                    }
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                } finally {
                    recycleIfNeeded(node)
                }
                ExecutionResult(ok, if (ok) "Inserted text into #${command.elementId}" else "ACTION_SET_TEXT failed")
            }

            is MobileCommand.TypeText -> {
                val root = rootInActiveWindow
                val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused == null) {
                    recycleIfNeeded(root)
                    return ExecutionResult(false, "No focused input field found")
                }
                val ok = try {
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, command.text)
                    }
                    focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                } finally {
                    recycleIfNeeded(focused)
                    recycleIfNeeded(root)
                }
                ExecutionResult(ok, if (ok) "Inserted text into focused field" else "Failed to set text on focused field")
            }

            is MobileCommand.ElementScroll -> {
                val target = frame.elementById(command.elementId)
                    ?: return ExecutionResult(false, "Element #${command.elementId} not found")
                val node = findLiveNode(target, requiredCapability = NodeCapability.SCROLLABLE)
                val action = when (command.direction) {
                    ScrollDirection.DOWN, ScrollDirection.RIGHT -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    ScrollDirection.UP, ScrollDirection.LEFT -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                val axOk = try {
                    node?.performAction(action) == true
                } finally {
                    recycleIfNeeded(node)
                }
                if (axOk) {
                    ExecutionResult(true, "Scrolled #${command.elementId} ${command.direction.name.lowercase()}")
                } else {
                    val ok = performScreenScroll(command.direction, 0.55f, frame.width, frame.height)
                    ExecutionResult(ok, if (ok) "Swiped to scroll #${command.elementId}" else "Scroll failed")
                }
            }

            is MobileCommand.Nav -> {
                val ok = when (command.action) {
                    MobileNavAction.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
                    MobileNavAction.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
                    MobileNavAction.RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                    MobileNavAction.NOTIFICATIONS -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                    MobileNavAction.QUICK_SETTINGS -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
                    MobileNavAction.ENTER -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            val root = rootInActiveWindow
                            val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                            try {
                                focused?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) ?: false
                            } finally {
                                recycleIfNeeded(focused)
                                recycleIfNeeded(root)
                            }
                        } else {
                            false
                        }
                    }
                }
                ExecutionResult(ok, if (ok) "Performed ${command.action.name.lowercase()}" else "Nav action failed")
            }

            is MobileCommand.OpenTarget -> launchAppOrUrl(command.target)

            is MobileCommand.PointAt,
            is MobileCommand.ElementPoint,
            is MobileCommand.Circle,
            is MobileCommand.ElementCircle,
            is MobileCommand.Highlight,
            is MobileCommand.ElementHighlight,
            is MobileCommand.ElementBox,
            is MobileCommand.StepBadge,
            is MobileCommand.ElementStepBadge,
            is MobileCommand.Arrow,
            is MobileCommand.ClearOverlay,
            is MobileCommand.Note,
            is MobileCommand.Answer,
            is MobileCommand.Wait,
            is MobileCommand.Say,
            is MobileCommand.Done -> ExecutionResult(true, "Handled overlay/non-mutating step")
        }
    }

    private fun launchAppOrUrl(target: String): ExecutionResult {
        val trimmed = target.trim()
        val safeTarget = redactUrlForLog(trimmed)
        return try {
            if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) ||
                trimmed.startsWith("mailto:", true) || trimmed.startsWith("tel:", true) ||
                trimmed.startsWith("sms:", true)
            ) {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                return ExecutionResult(true, "Opened link $safeTarget")
            }

            // Search installed launcher apps by exact or fuzzy label / package name
            val pm = packageManager
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
            val exact = resolved.firstOrNull {
                val label = it.loadLabel(pm).toString()
                label.equals(trimmed, ignoreCase = true) ||
                    it.activityInfo.packageName.equals(trimmed, ignoreCase = true)
            }
            val partial = exact ?: resolved.firstOrNull {
                it.loadLabel(pm).toString().contains(trimmed, ignoreCase = true)
            }
            if (partial != null) {
                val launch = pm.getLaunchIntentForPackage(partial.activityInfo.packageName)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (launch != null) {
                    startActivity(launch)
                    return ExecutionResult(true, "Opened ${partial.loadLabel(pm)}")
                }
            }
            ExecutionResult(false, "App '$safeTarget' not found on this device")
        } catch (e: Exception) {
            ExecutionResult(false, "Failed to open '$safeTarget': ${e.message}")
        }
    }

    private fun findLiveNode(
        target: UiElement,
        requiredCapability: NodeCapability = NodeCapability.ANY
    ): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val rect = Rect()

        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE

        data class SearchItem(val node: AccessibilityNodeInfo, val depth: Int)
        val stack = ArrayDeque<SearchItem>()
        stack.addLast(SearchItem(root, 0))
        var visited = 0

        while (stack.isNotEmpty() && visited < MAX_SCAN_NODES) {
            val item = stack.removeLast()
            val node = item.node
            visited++
            var keptAsBest = false
            try {
                if (!node.isVisibleToUser) continue

                node.getBoundsInScreen(rect)
                val score = scoreCandidate(
                    target = target,
                    candidateBounds = RectPx(rect.left, rect.top, rect.right, rect.bottom),
                    candidateViewId = node.viewIdResourceName?.toString().orEmpty(),
                    candidateClassName = node.className?.toString().orEmpty(),
                    candidateClickable = node.isClickable,
                    candidateEditable = node.isEditable,
                    candidateScrollable = node.isScrollable,
                    candidateIsPassword = node.isPassword,
                    depth = item.depth,
                    requiredCapability = requiredCapability
                )

                if (score > bestScore) {
                    recycleIfNeeded(bestNode)
                    bestNode = node
                    bestScore = score
                    keptAsBest = true
                }

                if (item.depth < MAX_SEARCH_DEPTH) {
                    val count = node.childCount
                    for (i in count - 1 downTo 0) {
                        val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                        stack.addLast(SearchItem(child, item.depth + 1))
                    }
                }
            } finally {
                if (!keptAsBest) {
                    recycleIfNeeded(node)
                }
            }
        }
        while (stack.isNotEmpty()) {
            recycleIfNeeded(stack.removeLast().node)
        }
        return bestNode
    }

    private suspend fun performScreenScroll(
        dir: ScrollDirection,
        fraction: Float,
        w: Int,
        h: Int
    ): Boolean {
        val cx = w * 0.5f
        val cy = h * 0.5f
        val dy = h * (fraction * 0.55f).coerceIn(0.12f, 0.42f)
        val dx = w * (fraction * 0.55f).coerceIn(0.15f, 0.42f)
        // Scrolling DOWN content = finger drags UP on screen
        val (x1, y1, x2, y2) = when (dir) {
            ScrollDirection.DOWN -> listOf(cx, cy + dy, cx, cy - dy)
            ScrollDirection.UP -> listOf(cx, cy - dy, cx, cy + dy)
            ScrollDirection.RIGHT -> listOf(cx + dx, cy, cx - dx, cy)
            ScrollDirection.LEFT -> listOf(cx - dx, cy, cx + dx, cy)
        }
        return dispatchSwipeGesture(x1, y1, x2, y2, 300L)
    }

    private suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
        val sx = sanitizeCoord(x)
        val sy = sanitizeCoord(y)
        return runCatching {
            val path = Path().apply { moveTo(sx, sy) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(30L, 4_000L))
            dispatchGestureAwait(GestureDescription.Builder().addStroke(stroke).build())
        }.getOrDefault(false)
    }

    private suspend fun dispatchSwipeGesture(
        x1: Float, y1: Float,
        x2: Float, y2: Float,
        durationMs: Long
    ): Boolean {
        val sx1 = sanitizeCoord(x1)
        val sy1 = sanitizeCoord(y1)
        val sx2 = sanitizeCoord(x2)
        val sy2 = sanitizeCoord(y2)
        return runCatching {
            val path = Path().apply {
                moveTo(sx1, sy1)
                lineTo(sx2, sy2)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 3_000L))
            dispatchGestureAwait(GestureDescription.Builder().addStroke(stroke).build())
        }.getOrDefault(false)
    }

    private suspend fun dispatchGestureAwait(gesture: GestureDescription): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val started = runCatching {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        deferred.complete(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        deferred.complete(false)
                    }
                },
                null
            )
        }.getOrDefault(false)
        if (!started) return false
        return withTimeoutOrNull(4_500L) { deferred.await() } ?: false
    }

    private fun resolveAppLabel(pkg: String): String {
        if (pkg.isBlank()) return ""
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    private fun recycleIfNeeded(node: AccessibilityNodeInfo?) {
        if (node != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                @Suppress("DEPRECATION")
                node.recycle()
            }
        }
    }

    internal enum class NodeCapability {
        ANY, CLICKABLE, EDITABLE, SCROLLABLE
    }

    companion object {
        internal const val MAX_ELEMENTS = 120
        private const val MAX_COLLECT_CANDIDATES = 240
        private const val MAX_ELEMENT_DEPTH = 24
        private const val MAX_SEARCH_DEPTH = 48
        private const val MAX_SCAN_NODES = 2_000

        @Volatile
        private var instanceRef = WeakReference<SkyTapAccessibilityService>(null)

        private val uiChangeCounter = AtomicLong(0L)

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _foregroundPackage = MutableStateFlow("")
        val foregroundPackage: StateFlow<String> = _foregroundPackage.asStateFlow()

        fun current(): SkyTapAccessibilityService? = instanceRef.get()

        fun currentUiChangeSeq(): Long = uiChangeCounter.get()

        internal fun staleTargetMessage(elementId: Int): String =
            "stale_target: element #$elementId no longer on screen"

        internal fun shouldFallbackToGestureOnMissingNode(mode: AgentMode): Boolean =
            mode == AgentMode.TOUCH

        internal fun prioritizeDialogElements(
            elements: List<UiElement>,
            maxElements: Int = MAX_ELEMENTS
        ): List<UiElement> = elements
            .sortedByDescending { it.inDialog }
            .take(maxElements.coerceAtLeast(0))
            .mapIndexed { idx, el -> el.copy(id = idx + 1) }

        internal fun sanitizeCoord(value: Float): Float =
            if (value.isNaN() || value.isInfinite()) 0f else value.coerceAtLeast(0f)

        internal fun simplifyRole(className: String): String {
            val simple = className.substringAfterLast('.').lowercase()
            return when {
                simple.contains("edittext") -> "textfield"
                simple.contains("button") -> "button"
                simple.contains("checkbox") -> "checkbox"
                simple.contains("switch") -> "switch"
                simple.contains("image") -> "image"
                simple.contains("textview") -> "text"
                simple.contains("recycler") || simple.contains("scroll") || simple.contains("listview") -> "list"
                simple.isBlank() -> "view"
                else -> simple
            }
        }

        /**
         * Redacts query parameters, fragments, userinfo, and sensitive scheme payloads
         * before URLs are placed into ExecutionResult messages or local run logs.
         */
        internal fun redactUrlForLog(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.startsWith("mailto:", ignoreCase = true)) return "mailto:[redacted]"
            if (trimmed.startsWith("tel:", ignoreCase = true)) return "tel:[redacted]"
            if (trimmed.startsWith("sms:", ignoreCase = true)) return "sms:[redacted]"

            if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                val schemeEnd = trimmed.indexOf("://")
                if (schemeEnd < 0) return trimmed
                val scheme = trimmed.substring(0, schemeEnd + 3)
                val rest = trimmed.substring(schemeEnd + 3)
                val queryIdx = rest.indexOf('?')
                val fragIdx = rest.indexOf('#')
                val cutIdx = listOf(queryIdx, fragIdx).filter { it >= 0 }.minOrNull()
                val beforeQuery = if (cutIdx != null) rest.substring(0, cutIdx) else rest
                val hasQueryOrFrag = cutIdx != null

                // Strip userinfo (user:pass@host -> host)
                val slashIdx = beforeQuery.indexOf('/')
                val authority = if (slashIdx >= 0) beforeQuery.substring(0, slashIdx) else beforeQuery
                val path = if (slashIdx >= 0) beforeQuery.substring(slashIdx) else ""
                val cleanAuthority = if ('@' in authority) authority.substringAfterLast('@') else authority

                return buildString {
                    append(scheme)
                    append(cleanAuthority)
                    append(path)
                    if (hasQueryOrFrag) append("?[redacted]")
                }
            }
            return trimmed
        }

        /**
         * Scores a candidate AccessibilityNodeInfo against a target UiElement.
         * Returns Int.MIN_VALUE when the candidate is ineligible (bounds mismatch or password mismatch).
         */
        internal fun scoreCandidate(
            target: UiElement,
            candidateBounds: RectPx,
            candidateViewId: String,
            candidateClassName: String,
            candidateClickable: Boolean,
            candidateEditable: Boolean,
            candidateScrollable: Boolean,
            candidateIsPassword: Boolean,
            depth: Int,
            requiredCapability: NodeCapability = NodeCapability.ANY
        ): Int {
            // Never mix password and non-password nodes
            if (candidateIsPassword != target.isPassword) return Int.MIN_VALUE

            val dx = abs(candidateBounds.centerX - target.bounds.centerX)
            val dy = abs(candidateBounds.centerY - target.bounds.centerY)
            val dw = abs(candidateBounds.width - target.bounds.width)
            val dh = abs(candidateBounds.height - target.bounds.height)

            val idMatch = target.viewId.isNotBlank() && candidateViewId == target.viewId
            val centerOk = dx <= 18 && dy <= 18
            val sizeOk = dw <= 24 && dh <= 24
            if (!centerOk || (!idMatch && !sizeOk)) return Int.MIN_VALUE

            var score = 100
            if (idMatch) score += 120

            // Required capability preference (prevents matching non-editable/non-clickable parent wrappers)
            when (requiredCapability) {
                NodeCapability.EDITABLE -> score += if (candidateEditable) 150 else -120
                NodeCapability.CLICKABLE -> score += if (candidateClickable) 90 else -60
                NodeCapability.SCROLLABLE -> score += if (candidateScrollable) 90 else -60
                NodeCapability.ANY -> Unit
            }

            if (candidateEditable == target.editable) score += 25
            if (candidateClickable == target.clickable) score += 20
            if (candidateScrollable == target.scrollable) score += 20

            if (target.role.isNotBlank() && simplifyRole(candidateClassName) == target.role) {
                score += 30
            }

            // Prefer tighter bounds match
            score -= (dx + dy) / 2
            score -= (dw + dh) / 4

            // Prefer deepest matching leaf when parent wrapper shares identical bounds
            score += depth.coerceAtMost(48) * 3
            return score
        }
    }
}

