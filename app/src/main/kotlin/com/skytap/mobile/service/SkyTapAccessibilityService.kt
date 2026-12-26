package com.skytap.mobile.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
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

        val visibleWindows = runCatching { windows }.getOrNull().orEmpty()
        val activeRoot = acquireActiveAppRoot(visibleWindows, screenHeight)
        val activeWindowId = activeRoot?.windowId ?: -1
        val activePkg = activeRoot?.packageName?.toString().orEmpty().ifBlank { _foregroundPackage.value }

        // Inspect all visible interactive windows (covers split-screen / autofill password managers)
        val extraRoots = mutableListOf<AccessibilityNodeInfo>()
        var passwordMgrPkg: String? = if (PasswordManagers.isPasswordManager(activePkg)) activePkg else null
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
                        val rawDesc = if (isPass) "" else node.contentDescription?.toString().orEmpty().trim()
                        val aggregatedDesc = if (!isPass && rawText.isEmpty() && rawDesc.isEmpty() &&
                            node.isClickable && !node.isEditable && !node.isScrollable && node.childCount > 0
                        ) {
                            extractChildSummaryText(node)
                        } else {
                            rawDesc
                        }
                        val hint = node.hintText?.toString().orEmpty().trim()
                        val viewId = node.viewIdResourceName?.toString().orEmpty()

                        val interesting = (node.isClickable || node.isEditable || node.isScrollable ||
                            node.isFocusable || isPass || rawText.isNotEmpty() || aggregatedDesc.isNotEmpty()) &&
                            bounds.width >= 6 && bounds.height >= 6

                        if (interesting && (node.isClickable || node.isEditable || node.isScrollable ||
                                isPass || rawText.length in 1..120 || aggregatedDesc.isNotEmpty())
                        ) {
                            elements.add(
                                UiElement(
                                    id = nextId++,
                                    role = role,
                                    text = rawText.take(120),
                                    contentDescription = aggregatedDesc.take(120),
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
                    clickNodeOrClickableAncestor(node)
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
                if (node != null) {
                    val isNodeEditable = node.isEditable
                    val isNodePassword = node.isPassword || target.isPassword
                    if (isNodeEditable) {
                        val ok = try {
                            typeIntoLiveNode(node, command.text, allowClipboardFallback = !isNodePassword)
                        } finally {
                            recycleIfNeeded(node)
                        }
                        if (ok) {
                            return ExecutionResult(true, "Inserted text into #${command.elementId}")
                        }
                    } else {
                        // Clickable search bar / icon (e.g. YouTube/Chrome/Play Store): click it first to open the real EditText
                        val clicked = try {
                            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        } finally {
                            recycleIfNeeded(node)
                        }
                        if (!clicked) {
                            dispatchTapGesture(target.bounds.centerX.toFloat(), target.bounds.centerY.toFloat(), 60L)
                        }
                        val openedInput = awaitEditableInputNode(timeoutMs = 1_100L, allowUnfocusedFallback = true)
                        if (openedInput != null) {
                            val ok = try {
                                val allowPaste = !target.isPassword && !openedInput.isPassword
                                typeIntoLiveNode(openedInput, command.text, allowClipboardFallback = allowPaste)
                            } finally {
                                recycleIfNeeded(openedInput)
                            }
                            return ExecutionResult(
                                ok,
                                if (ok) "Opened #${command.elementId} and inserted text" else "Failed to type after opening #${command.elementId}"
                            )
                        }
                        return ExecutionResult(false, "Tapped #${command.elementId} but no editable input appeared")
                    }
                }

                // Fallback: if the input field is already open/focused after a recent transition, type into it (never auto-pick password)
                val activeInput = awaitEditableInputNode(timeoutMs = 500L, allowUnfocusedFallback = !target.isPassword)
                if (activeInput != null) {
                    val ok = try {
                        if (activeInput.isPassword && !target.isPassword) {
                            false
                        } else {
                            typeIntoLiveNode(activeInput, command.text, allowClipboardFallback = !target.isPassword && !activeInput.isPassword)
                        }
                    } finally {
                        recycleIfNeeded(activeInput)
                    }
                    return ExecutionResult(ok, if (ok) "Inserted text into active input" else "Failed to insert text into #${command.elementId}")
                }
                ExecutionResult(false, "Could not resolve live input #${command.elementId}")
            }

            is MobileCommand.TypeText -> {
                val inputNode = awaitEditableInputNode(timeoutMs = 1_000L, allowUnfocusedFallback = true)
                    ?: return ExecutionResult(false, "No focused or editable input field found")
                val ok = try {
                    typeIntoLiveNode(inputNode, command.text, allowClipboardFallback = !inputNode.isPassword)
                } finally {
                    recycleIfNeeded(inputNode)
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
                    MobileNavAction.ENTER -> performImeEnter()
                }
                if (ok && (command.action == MobileNavAction.QUICK_SETTINGS || command.action == MobileNavAction.NOTIFICATIONS)) {
                    delay(450L)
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

    private fun acquireActiveAppRoot(
        visibleWindows: List<AccessibilityWindowInfo> = runCatching { windows }.getOrNull().orEmpty(),
        screenHeight: Int = runCatching { resources.displayMetrics.heightPixels }.getOrDefault(0)
    ): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        val activePkg = active?.packageName?.toString().orEmpty()
        val activeWinType = active?.let { root ->
            visibleWindows.firstOrNull { it.id == root.windowId }?.type
        }
        val hasOtherAppWindow = visibleWindows.any { win ->
            if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@any false
            val winRoot = runCatching { win.root }.getOrNull() ?: return@any false
            val winPkg = winRoot.packageName?.toString().orEmpty()
            recycleIfNeeded(winRoot)
            winPkg.isNotBlank() && winPkg != packageName
        }

        // If an expanded system shade (e.g. Quick Settings, Notification Shade) covers a
        // substantial portion of the screen (>= 1/3 height), prefer it over the underlying app
        // so SkyTap sees and can tap Location, Wi-Fi, Bluetooth, and Flashlight tiles.
        if (screenHeight > 0) {
            val rect = Rect()
            val expandedSystemWindows = visibleWindows
                .filter { it.type == AccessibilityWindowInfo.TYPE_SYSTEM }
                .sortedByDescending { it.layer }
            for (win in expandedSystemWindows) {
                runCatching { win.getBoundsInScreen(rect) }
                if (!isExpandedSystemWindow(win.type, rect.height(), screenHeight)) continue
                if (active != null && active.windowId == win.id &&
                    shouldUseWindowAsActive(activeWinType, activePkg, packageName, hasOtherAppWindow)
                ) {
                    return active
                }
                val root = runCatching { win.root }.getOrNull() ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg.isNotBlank() && pkg != packageName && root.childCount > 0) {
                    recycleIfNeeded(active)
                    return root
                }
                recycleIfNeeded(root)
            }
        }

        if (active != null && shouldUseWindowAsActive(activeWinType, activePkg, packageName, hasOtherAppWindow)) {
            return active
        }

        // Prefer the topmost visible TYPE_APPLICATION window belonging to the target app
        val appWindows = visibleWindows
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.layer }

        for (win in appWindows) {
            val root = runCatching { win.root }.getOrNull() ?: continue
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg.isNotBlank() && pkg != packageName) {
                recycleIfNeeded(active)
                return root
            }
            recycleIfNeeded(root)
        }

        if (active != null &&
            activeWinType != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
            activeWinType != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
        ) {
            return active
        }

        for (win in appWindows) {
            val root = runCatching { win.root }.getOrNull()
            if (root != null) {
                recycleIfNeeded(active)
                return root
            }
        }
        return active
    }

    private suspend fun awaitEditableInputNode(
        timeoutMs: Long = 1_000L,
        allowUnfocusedFallback: Boolean = true
    ): AccessibilityNodeInfo? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs.coerceAtLeast(100L)
        var elapsed = 0L
        while (true) {
            findFocusedInputAcrossAppWindows()?.let { return it }
            if (allowUnfocusedFallback && elapsed >= 250L) {
                findBestVisibleEditableNode()?.let { return it }
            }
            val now = SystemClock.uptimeMillis()
            if (now >= deadline) break
            val step = minOf(100L, deadline - now)
            delay(step)
            elapsed += step
        }
        return if (allowUnfocusedFallback) findBestVisibleEditableNode() else null
    }

    private fun findFocusedInputAcrossAppWindows(): AccessibilityNodeInfo? {
        val visibleWindows = runCatching { windows }.getOrNull().orEmpty()
        val activeRoot = acquireActiveAppRoot(visibleWindows)
        if (activeRoot != null) {
            try {
                val focused = activeRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused != null && focused.packageName?.toString() != packageName) {
                    return focused
                }
                recycleIfNeeded(focused)
            } finally {
                recycleIfNeeded(activeRoot)
            }
        }

        val appWindows = visibleWindows
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.layer }
        for (win in appWindows) {
            val root = runCatching { win.root }.getOrNull() ?: continue
            try {
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused != null && focused.packageName?.toString() != packageName) {
                    return focused
                }
                recycleIfNeeded(focused)
            } finally {
                recycleIfNeeded(root)
            }
        }
        return null
    }

    private fun findBestVisibleEditableNode(): AccessibilityNodeInfo? {
        val root = acquireActiveAppRoot() ?: return null
        if (root.packageName?.toString() == packageName) {
            recycleIfNeeded(root)
            return null
        }
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        val rect = Rect()

        data class Item(val node: AccessibilityNodeInfo, val depth: Int)
        val stack = ArrayDeque<Item>()
        stack.addLast(Item(root, 0))
        var visited = 0

        while (stack.isNotEmpty() && visited < MAX_SCAN_NODES) {
            val item = stack.removeLast()
            val node = item.node
            visited++
            var kept = false
            try {
                if (!node.isVisibleToUser) continue
                // Safety invariant: NEVER auto-select a password field without explicit targeting
                if (node.isEditable && node.isEnabled && !node.isPassword) {
                    node.getBoundsInScreen(rect)
                    if (rect.width() >= 10 && rect.height() >= 10) {
                        var score = 100
                        if (node.isFocused) score += 200
                        val hint = node.hintText?.toString().orEmpty()
                        val desc = node.contentDescription?.toString().orEmpty()
                        val vid = node.viewIdResourceName?.toString().orEmpty()
                        val combined = "$hint $desc $vid"
                        if (SEARCH_INPUT_HINT_REGEX.containsMatchIn(combined)) {
                            score += 120
                        }
                        // Prefer top-of-screen search bars over lower inputs when unfocused
                        score -= (rect.top / 40).coerceIn(0, 60)
                        if (score > bestScore) {
                            recycleIfNeeded(bestNode)
                            bestNode = node
                            bestScore = score
                            kept = true
                        }
                    }
                }
                if (item.depth < MAX_SEARCH_DEPTH) {
                    val count = node.childCount
                    for (i in count - 1 downTo 0) {
                        val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                        stack.addLast(Item(child, item.depth + 1))
                    }
                }
            } finally {
                if (!kept) recycleIfNeeded(node)
            }
        }
        while (stack.isNotEmpty()) {
            recycleIfNeeded(stack.removeLast().node)
        }
        return bestNode
    }

    private suspend fun typeIntoLiveNode(
        node: AccessibilityNodeInfo,
        text: String,
        allowClipboardFallback: Boolean
    ): Boolean {
        if (!node.isFocused) {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            delay(80L)
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return true
        }
        // Retry once after tapping the node's bounds directly (activates custom EditTexts/WebViews)
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() > 4 && rect.height() > 4) {
            dispatchTapGesture(rect.centerX().toFloat(), rect.centerY().toFloat(), 50L)
            delay(140L)
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return true
            }
        }
        // Safe clipboard paste fallback for non-password custom editors/WebViews
        if (!allowClipboardFallback || node.isPassword) return false
        return pasteTextIntoNode(node, text)
    }

    private suspend fun pasteTextIntoNode(node: AccessibilityNodeInfo, text: String): Boolean {
        return withContext(Dispatchers.Main) {
            val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return@withContext false
            try {
                // Select existing text so paste replaces cleanly (matching ACTION_SET_TEXT)
                val existingLen = node.text?.length ?: 0
                if (existingLen > 0) {
                    val selArgs = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                    }
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                }
                cm.setPrimaryClip(ClipData.newPlainText("skytap_input", text))
                val pasted = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                if (pasted) {
                    delay(60L)
                }
                pasted
            } catch (_: Exception) {
                false
            } finally {
                // Always clear clipboard so user input is never left behind
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        cm.clearPrimaryClip()
                    } else {
                        cm.setPrimaryClip(ClipData.newPlainText("", ""))
                    }
                }
            }
        }
    }

    private fun extractChildSummaryText(container: AccessibilityNodeInfo): String {
        val parts = mutableListOf<String>()
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        val count = container.childCount.coerceAtMost(12)
        for (i in count - 1 downTo 0) {
            val child = runCatching { container.getChild(i) }.getOrNull() ?: continue
            stack.addLast(child to 1)
        }
        var visited = 0
        while (stack.isNotEmpty() && visited < 24 && parts.size < 3) {
            val (node, depth) = stack.removeLast()
            visited++
            try {
                if (!node.isVisibleToUser) continue
                if (node.isPassword) continue
                val txt = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val piece = txt.ifEmpty { desc }
                if (piece.isNotEmpty() && parts.none { it.equals(piece, ignoreCase = true) }) {
                    parts.add(piece.take(60))
                }
                if (depth < 4) {
                    val childCount = node.childCount.coerceAtMost(8)
                    for (i in childCount - 1 downTo 0) {
                        val c = runCatching { node.getChild(i) }.getOrNull() ?: continue
                        stack.addLast(c to depth + 1)
                    }
                }
            } finally {
                recycleIfNeeded(node)
            }
        }
        while (stack.isNotEmpty()) {
            recycleIfNeeded(stack.removeLast().first)
        }
        return parts.joinToString(" — ").take(120)
    }

    private fun clickNodeOrClickableAncestor(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        var current: AccessibilityNodeInfo? = runCatching { node.parent }.getOrNull()
        var hops = 0
        while (current != null && hops < 4) {
            val parent = current
            hops++
            val nextParent = try {
                if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
                runCatching { parent.parent }.getOrNull()
            } finally {
                recycleIfNeeded(parent)
            }
            current = nextParent
        }
        recycleIfNeeded(current)
        return false
    }

    private suspend fun performImeEnter(): Boolean {
        val beforeSeq = currentUiChangeSeq()
        var queryText = ""
        var inputBottomY = 0
        var appPkg = _foregroundPackage.value
        var isSearchInput = false
        var isChatMessageInput = false

        val focused = awaitEditableInputNode(timeoutMs = 350L, allowUnfocusedFallback = true)
        if (focused != null) {
            try {
                queryText = focused.text?.toString()?.trim().orEmpty()
                val rect = Rect()
                focused.getBoundsInScreen(rect)
                inputBottomY = rect.bottom
                appPkg = focused.packageName?.toString().orEmpty().ifBlank { appPkg }
                val hint = focused.hintText?.toString().orEmpty()
                val desc = focused.contentDescription?.toString().orEmpty()
                val vid = focused.viewIdResourceName?.toString().orEmpty()
                val meta = "$hint $desc $vid"
                isSearchInput = SEARCH_INPUT_HINT_REGEX.containsMatchIn(meta)
                isChatMessageInput = !isSearchInput && (isChatPackage(appPkg) || CHAT_MESSAGE_INPUT_REGEX.containsMatchIn(meta))

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val imeAccepted = focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    if (imeAccepted) {
                        delay(260L)
                        // Verify the app actually reacted (YouTube/WhatsApp sometimes return true while ignoring ACTION_IME_ENTER)
                        if (currentUiChangeSeq() != beforeSeq) {
                            return true
                        }
                    }
                }
            } finally {
                recycleIfNeeded(focused)
            }
        } else {
            isChatMessageInput = isChatPackage(appPkg)
        }

        // Fallback 1: Click/tap the soft keyboard's Search / Go / Enter / Done key (or Send key after SafetyGate-approved chat Enter)
        if (pressKeyboardImeActionKey(allowChatSendKey = isChatMessageInput)) {
            delay(220L)
            if (currentUiChangeSeq() != beforeSeq) return true
        }

        // Fallback 2: Click an explicit in-app Search submit button (never Send/Pay/Delete)
        if (!isChatMessageInput && pressAppSearchSubmitButton()) {
            delay(220L)
            if (currentUiChangeSeq() != beforeSeq) return true
        }

        // Fallback 3 (YouTube / WhatsApp Search / Play Store): tap the matching search autocomplete suggestion right below the search bar
        if (isSearchInput && queryText.isNotEmpty()) {
            if (pressSearchSuggestionMatch(queryText, inputBottomY)) {
                return true
            }
        }

        // Fallback 4 (WhatsApp / Chat message box, ALREADY approved by SafetyGate): click the visible Send button
        // (WhatsApp's default setting makes keyboard Enter insert a newline instead of sending!)
        if (isChatMessageInput && pressChatSendButton()) {
            return true
        }

        // Fallback 5: Tap bottom-right IME action key of the visible soft keyboard window (universal on Gboard/Samsung/OEM keyboards)
        return tapImeBottomRightActionKey()
    }

    private suspend fun pressKeyboardImeActionKey(allowChatSendKey: Boolean = false): Boolean {
        val visibleWindows = runCatching { windows }.getOrNull().orEmpty()
        val imeWindows = visibleWindows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val rect = Rect()

        for (win in imeWindows) {
            val root = runCatching { win.root }.getOrNull() ?: continue
            data class Item(val node: AccessibilityNodeInfo, val depth: Int)
            val stack = ArrayDeque<Item>()
            stack.addLast(Item(root, 0))
            var visited = 0
            var matchedNode: AccessibilityNodeInfo? = null

            while (stack.isNotEmpty() && visited < MAX_SCAN_NODES) {
                val item = stack.removeLast()
                val node = item.node
                visited++
                var kept = false
                try {
                    if (!node.isVisibleToUser) continue
                    val label = node.text?.toString().orEmpty()
                    val desc = node.contentDescription?.toString().orEmpty()
                    val vid = node.viewIdResourceName?.toString().orEmpty()
                    val safeMatch = isSafeImeActionKey(label, desc, vid) ||
                        (allowChatSendKey && isSafeChatSendButton(label, desc, vid))
                    if (safeMatch) {
                        matchedNode = node
                        kept = true
                        break
                    }
                    if (item.depth < MAX_SEARCH_DEPTH) {
                        val count = node.childCount
                        for (i in count - 1 downTo 0) {
                            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                            stack.addLast(Item(child, item.depth + 1))
                        }
                    }
                } finally {
                    if (!kept) recycleIfNeeded(node)
                }
            }
            while (stack.isNotEmpty()) {
                recycleIfNeeded(stack.removeLast().node)
            }

            if (matchedNode != null) {
                val clicked = try {
                    matchedNode.getBoundsInScreen(rect)
                    clickNodeOrClickableAncestor(matchedNode)
                } finally {
                    recycleIfNeeded(matchedNode)
                }
                if (clicked) return true
                if (rect.width() > 4 && rect.height() > 4) {
                    if (dispatchTapGesture(rect.centerX().toFloat(), rect.centerY().toFloat(), 50L)) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private suspend fun pressSearchSuggestionMatch(queryText: String, minTopY: Int): Boolean {
        val root = acquireActiveAppRoot() ?: return false
        if (root.packageName?.toString() == packageName) {
            recycleIfNeeded(root)
            return false
        }
        val rect = Rect()
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE

        data class Item(val node: AccessibilityNodeInfo, val depth: Int)
        val stack = ArrayDeque<Item>()
        stack.addLast(Item(root, 0))
        var visited = 0

        while (stack.isNotEmpty() && visited < MAX_SCAN_NODES) {
            val item = stack.removeLast()
            val node = item.node
            visited++
            var kept = false
            try {
                if (!node.isVisibleToUser || node.isPassword || node.isEditable) continue
                node.getBoundsInScreen(rect)
                if (rect.top >= (minTopY - 8).coerceAtLeast(0) && rect.width() >= 20 && rect.height() >= 20) {
                    val label = node.text?.toString()?.trim().orEmpty()
                    val desc = node.contentDescription?.toString()?.trim().orEmpty()
                    val candidateText = label.ifEmpty { desc }
                    val score = scoreSearchSuggestion(queryText, candidateText, rect.top, node.isClickable)
                    if (score > bestScore) {
                        recycleIfNeeded(bestNode)
                        bestNode = node
                        bestScore = score
                        kept = true
                    }
                }
                if (item.depth < MAX_SEARCH_DEPTH) {
                    val count = node.childCount
                    for (i in count - 1 downTo 0) {
                        val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                        stack.addLast(Item(child, item.depth + 1))
                    }
                }
            } finally {
                if (!kept) recycleIfNeeded(node)
            }
        }
        while (stack.isNotEmpty()) {
            recycleIfNeeded(stack.removeLast().node)
        }

        if (bestNode == null) return false
        val clicked = try {
            bestNode.getBoundsInScreen(rect)
            clickNodeOrClickableAncestor(bestNode)
        } finally {
            recycleIfNeeded(bestNode)
        }
        if (clicked) return true
        return rect.width() > 4 && rect.height() > 4 &&
            dispatchTapGesture(rect.centerX().toFloat(), rect.centerY().toFloat(), 50L)
    }

    private suspend fun pressChatSendButton(): Boolean {
        val root = acquireActiveAppRoot() ?: return false
        if (root.packageName?.toString() == packageName) {
            recycleIfNeeded(root)
            return false
        }
        val rect = Rect()
        data class Item(val node: AccessibilityNodeInfo, val depth: Int)
        val stack = ArrayDeque<Item>()
        stack.addLast(Item(root, 0))
        var visited = 0
        var matchedNode: AccessibilityNodeInfo? = null

        while (stack.isNotEmpty() && visited < MAX_SCAN_NODES) {
            val item = stack.removeLast()
            val node = item.node
            visited++
            var kept = false
            try {
                if (!node.isVisibleToUser) continue
                if (node.isClickable && !node.isEditable && !node.isPassword) {
                    val label = node.text?.toString().orEmpty()
                    val desc = node.contentDescription?.toString().orEmpty()
                    val vid = node.viewIdResourceName?.toString().orEmpty()
                    if (isSafeChatSendButton(label, desc, vid)) {
                        matchedNode = node
                        kept = true
                        break
                    }
                }
                if (item.depth < MAX_SEARCH_DEPTH) {
                    val count = node.childCount
                    for (i in count - 1 downTo 0) {
                        val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                        stack.addLast(Item(child, item.depth + 1))
                    }
                }
            } finally {
                if (!kept) recycleIfNeeded(node)
            }
        }
        while (stack.isNotEmpty()) {
            recycleIfNeeded(stack.removeLast().node)
        }

        if (matchedNode == null) return false
        val clicked = try {
            matchedNode.getBoundsInScreen(rect)
            clickNodeOrClickableAncestor(matchedNode)
        } finally {
            recycleIfNeeded(matchedNode)
        }
        if (clicked) return true
        return rect.width() > 4 && rect.height() > 4 &&
            dispatchTapGesture(rect.centerX().toFloat(), rect.centerY().toFloat(), 50L)
    }

    private suspend fun tapImeBottomRightActionKey(): Boolean {
        val visibleWindows = runCatching { windows }.getOrNull().orEmpty()
        val imeWin = visibleWindows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            ?: return false
        val rect = Rect()
        runCatching { imeWin.getBoundsInScreen(rect) }
        if (rect.width() < 200 || rect.height() < 150) return false
        val tapX = rect.right - rect.width() * 0.085f
        val tapY = rect.bottom - rect.height() * 0.13f
        return dispatchTapGesture(tapX, tapY, 55L)
    }

    private suspend fun pressAppSearchSubmitButton(): Boolean {
        val root = acquireActiveAppRoot() ?: return false
        if (root.packageName?.toString() == packageName) {
            recycleIfNeeded(root)
            return false
        }
        val rect = Rect()
        data class Item(val node: AccessibilityNodeInfo, val depth: Int)
        val stack = ArrayDeque<Item>()
        stack.addLast(Item(root, 0))
        var visited = 0
        var matchedNode: AccessibilityNodeInfo? = null

        while (stack.isNotEmpty() && visited < MAX_SCAN_NODES) {
            val item = stack.removeLast()
            val node = item.node
            visited++
            var kept = false
            try {
                if (!node.isVisibleToUser) continue
                if (node.isClickable && !node.isEditable && !node.isPassword) {
                    val label = node.text?.toString().orEmpty()
                    val desc = node.contentDescription?.toString().orEmpty()
                    val vid = node.viewIdResourceName?.toString().orEmpty()
                    if (isSafeSearchSubmitButton(label, desc, vid)) {
                        matchedNode = node
                        kept = true
                        break
                    }
                }
                if (item.depth < MAX_SEARCH_DEPTH) {
                    val count = node.childCount
                    for (i in count - 1 downTo 0) {
                        val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                        stack.addLast(Item(child, item.depth + 1))
                    }
                }
            } finally {
                if (!kept) recycleIfNeeded(node)
            }
        }
        while (stack.isNotEmpty()) {
            recycleIfNeeded(stack.removeLast().node)
        }

        if (matchedNode == null) return false
        val clicked = try {
            matchedNode.getBoundsInScreen(rect)
            clickNodeOrClickableAncestor(matchedNode)
        } finally {
            recycleIfNeeded(matchedNode)
        }
        if (clicked) return true
        return rect.width() > 4 && rect.height() > 4 &&
            dispatchTapGesture(rect.centerX().toFloat(), rect.centerY().toFloat(), 50L)
    }

    private suspend fun launchAppOrUrl(target: String): ExecutionResult {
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
                delay(500L)
                return ExecutionResult(true, "Opened link $safeTarget")
            }

            // Direct System Settings screen resolution (e.g. "Location Settings", "Wi-Fi Settings")
            val settingsAction = resolveSystemSettingsAction(trimmed)
            if (settingsAction != null) {
                val opened = try {
                    startActivity(
                        Intent(settingsAction).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                    true
                } catch (_: ActivityNotFoundException) {
                    if (settingsAction != Settings.ACTION_SETTINGS) {
                        runCatching {
                            startActivity(
                                Intent(Settings.ACTION_SETTINGS).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                            )
                        }.isSuccess
                    } else {
                        false
                    }
                }
                if (opened) {
                    delay(500L)
                    return ExecutionResult(true, "Opened $safeTarget")
                }
                return ExecutionResult(false, "Could not open '$safeTarget' on this device")
            }

            // Search installed launcher apps using alias candidates (exact package/label first, then partial label)
            val pm = packageManager
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
            val labeled = resolved.map { it to it.loadLabel(pm).toString() }
            val candidates = resolveAppAliasCandidates(trimmed)

            var matched = candidates.firstNotNullOfOrNull { candidate ->
                labeled.firstOrNull { (info, label) ->
                    info.activityInfo.packageName.equals(candidate, ignoreCase = true) ||
                        label.equals(candidate, ignoreCase = true)
                }
            }
            if (matched == null) {
                matched = candidates.firstNotNullOfOrNull { candidate ->
                    labeled.firstOrNull { (_, label) ->
                        label.contains(candidate, ignoreCase = true)
                    }
                }
            }
            if (matched != null) {
                val (info, label) = matched
                val targetPkg = info.activityInfo.packageName
                val launch = pm.getLaunchIntentForPackage(targetPkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (launch != null) {
                    startActivity(launch)
                    awaitAppWindowReady(targetPkg, timeoutMs = 1_800L)
                    return ExecutionResult(true, "Opened $label")
                }
            }
            ExecutionResult(false, "App '$safeTarget' not found on this device")
        } catch (e: Exception) {
            ExecutionResult(false, "Failed to open '$safeTarget': ${e.message}")
        }
    }

    private suspend fun awaitAppWindowReady(targetPkg: String, timeoutMs: Long) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val root = acquireActiveAppRoot()
            val ready = try {
                val pkg = root?.packageName?.toString().orEmpty()
                pkg.equals(targetPkg, ignoreCase = true) && (root?.childCount ?: 0) > 0
            } finally {
                recycleIfNeeded(root)
            }
            if (ready) {
                delay(220L)
                return
            }
            delay(120L)
        }
    }

    private fun findLiveNode(
        target: UiElement,
        requiredCapability: NodeCapability = NodeCapability.ANY
    ): AccessibilityNodeInfo? {
        val root = acquireActiveAppRoot() ?: return null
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

        private val SEARCH_INPUT_HINT_REGEX = Regex(
            "(?:search|query|find|url|address|omnibox)",
            RegexOption.IGNORE_CASE
        )

        private val IME_ACTION_KEY_REGEX = Regex(
            "(?:\\b(?:search|go|enter|done|next|return)\\b|key_pos_ime_action|ime_action|action_key)",
            RegexOption.IGNORE_CASE
        )

        private val UNSAFE_SUBMIT_KEY_REGEX = Regex(
            "\\b(?:send|pay|buy|order|purchase|delete|remove|uninstall|post|publish|voice|mic|microphone|clear|close|cancel|back)\\b",
            RegexOption.IGNORE_CASE
        )

        private val APP_SEARCH_SUBMIT_VIEW_ID_REGEX = Regex(
            "(?:search_go_btn|search_submit|search_button|search_mag_icon|btn_search|submit_search)",
            RegexOption.IGNORE_CASE
        )

        internal fun isSafeImeActionKey(label: String, desc: String, viewId: String): Boolean {
            val combined = "$label $desc $viewId".trim()
            if (combined.isEmpty()) return false
            if (UNSAFE_SUBMIT_KEY_REGEX.containsMatchIn(combined)) return false
            return IME_ACTION_KEY_REGEX.containsMatchIn(combined)
        }

        internal fun isSafeSearchSubmitButton(label: String, desc: String, viewId: String): Boolean {
            val combined = "$label $desc $viewId".trim()
            if (combined.isEmpty()) return false
            if (UNSAFE_SUBMIT_KEY_REGEX.containsMatchIn(combined)) return false
            if (APP_SEARCH_SUBMIT_VIEW_ID_REGEX.containsMatchIn(viewId)) return true
            val trimmedLabel = label.trim()
            val trimmedDesc = desc.trim()
            return trimmedLabel.equals("Search", ignoreCase = true) ||
                trimmedDesc.equals("Search", ignoreCase = true) ||
                trimmedDesc.equals("Submit search", ignoreCase = true)
        }

        private val CHAT_PACKAGE_REGEX = Regex(
            "(?:whatsapp|telegram|signal|messenger|messaging|sms|mms|slack|discord|teams|gmail|outlook)",
            RegexOption.IGNORE_CASE
        )

        private val CHAT_MESSAGE_INPUT_REGEX = Regex(
            "\\b(?:message|type\\s+a\\s+message|reply|compose|comment|chat|caption)\\b",
            RegexOption.IGNORE_CASE
        )

        private val CHAT_SEND_VIEW_ID_REGEX = Regex(
            "(?::id/send$|:id/send_btn$|:id/btn_send$|:id/send_message_button$|:id/send_button$)",
            RegexOption.IGNORE_CASE
        )

        private val CHAT_SEND_BLOCKED_REGEX = Regex(
            "\\b(?:voice|mic|microphone|audio|video|call|pay|money|attach|camera|emoji|sticker|delete|clear)\\b",
            RegexOption.IGNORE_CASE
        )

        internal fun isChatPackage(pkg: String): Boolean =
            pkg.isNotBlank() && CHAT_PACKAGE_REGEX.containsMatchIn(pkg)

        internal fun isSafeChatSendButton(label: String, desc: String, viewId: String): Boolean {
            val combined = "$label $desc $viewId".trim()
            if (combined.isEmpty()) return false
            if (CHAT_SEND_BLOCKED_REGEX.containsMatchIn(combined)) return false
            if (CHAT_SEND_VIEW_ID_REGEX.containsMatchIn(viewId.trim())) return true
            val trimmedLabel = label.trim()
            val trimmedDesc = desc.trim()
            return trimmedLabel.equals("Send", ignoreCase = true) ||
                trimmedDesc.equals("Send", ignoreCase = true) ||
                trimmedDesc.equals("Send message", ignoreCase = true)
        }

        internal fun scoreSearchSuggestion(
            queryText: String,
            candidateText: String,
            topY: Int,
            clickable: Boolean
        ): Int {
            val q = queryText.trim().lowercase()
            val c = candidateText.trim().lowercase()
            if (q.isEmpty() || c.isEmpty() || c.length > 140) return Int.MIN_VALUE
            if (UNSAFE_SUBMIT_KEY_REGEX.containsMatchIn(c)) return Int.MIN_VALUE
            var score = when {
                c == q -> 300
                c.startsWith(q) -> 220
                c.contains(q) -> 160
                else -> return Int.MIN_VALUE
            }
            if (clickable) score += 25
            // Prefer suggestions higher up (immediately below the search bar)
            score -= (topY / 30).coerceIn(0, 80)
            return score
        }

        private val WHITESPACE_REGEX = Regex("\\s+")

        /**
         * Determines whether a candidate active accessibility window should be used as the
         * foreground UI root. Rejects soft keyboards, accessibility overlays, and SkyTap's own
         * floating overlay when another app is behind it, while allowing both TYPE_APPLICATION
         * and TYPE_SYSTEM windows (Quick Settings, Notification Shade, system permission dialogs).
         */
        internal fun shouldUseWindowAsActive(
            windowType: Int?,
            pkg: String,
            ownPackageName: String,
            hasOtherAppWindow: Boolean
        ): Boolean {
            if (windowType == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return false
            if (windowType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) return false
            if (pkg == ownPackageName && hasOtherAppWindow) return false
            return windowType == null ||
                windowType == AccessibilityWindowInfo.TYPE_APPLICATION ||
                windowType == AccessibilityWindowInfo.TYPE_SYSTEM
        }

        /**
         * True when a TYPE_SYSTEM window covers a substantial area (>= 1/3 of screen height),
         * distinguishing expanded Quick Settings / Notification Shade / system overlays from thin
         * status bars or navigation bars.
         */
        internal fun isExpandedSystemWindow(
            windowType: Int,
            boundsHeight: Int,
            screenHeight: Int
        ): Boolean {
            if (windowType != AccessibilityWindowInfo.TYPE_SYSTEM) return false
            if (screenHeight <= 0) return false
            return boundsHeight >= screenHeight / 3
        }

        private val SYSTEM_SETTINGS_ACTIONS: Map<String, String> = mapOf(
            "location settings" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
            "location" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
            "gps settings" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
            "gps" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
            "wi-fi settings" to Settings.ACTION_WIFI_SETTINGS,
            "wifi settings" to Settings.ACTION_WIFI_SETTINGS,
            "wi-fi" to Settings.ACTION_WIFI_SETTINGS,
            "wifi" to Settings.ACTION_WIFI_SETTINGS,
            "internet settings" to Settings.ACTION_WIFI_SETTINGS,
            "bluetooth settings" to Settings.ACTION_BLUETOOTH_SETTINGS,
            "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
            "display settings" to Settings.ACTION_DISPLAY_SETTINGS,
            "brightness settings" to Settings.ACTION_DISPLAY_SETTINGS,
            "screen settings" to Settings.ACTION_DISPLAY_SETTINGS,
            "sound settings" to Settings.ACTION_SOUND_SETTINGS,
            "volume settings" to Settings.ACTION_SOUND_SETTINGS,
            "audio settings" to Settings.ACTION_SOUND_SETTINGS,
            "battery settings" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
            "battery" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
            "app settings" to Settings.ACTION_APPLICATION_SETTINGS,
            "apps settings" to Settings.ACTION_APPLICATION_SETTINGS,
            "applications settings" to Settings.ACTION_APPLICATION_SETTINGS,
            "network settings" to Settings.ACTION_WIRELESS_SETTINGS,
            "mobile network" to Settings.ACTION_WIRELESS_SETTINGS,
            "cellular settings" to Settings.ACTION_WIRELESS_SETTINGS,
            "sim settings" to Settings.ACTION_WIRELESS_SETTINGS,
            "airplane mode" to Settings.ACTION_AIRPLANE_MODE_SETTINGS,
            "airplane mode settings" to Settings.ACTION_AIRPLANE_MODE_SETTINGS,
            "date settings" to Settings.ACTION_DATE_SETTINGS,
            "time settings" to Settings.ACTION_DATE_SETTINGS,
            "date and time" to Settings.ACTION_DATE_SETTINGS,
            "storage settings" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
            "storage" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
            "accessibility settings" to Settings.ACTION_ACCESSIBILITY_SETTINGS,
            "notification settings" to Settings.ACTION_SETTINGS,
            "notifications settings" to Settings.ACTION_SETTINGS,
            "settings" to Settings.ACTION_SETTINGS,
            "system settings" to Settings.ACTION_SETTINGS,
            "phone settings" to Settings.ACTION_SETTINGS,
            "device settings" to Settings.ACTION_SETTINGS
        )

        internal fun resolveSystemSettingsAction(target: String): String? {
            val normalized = target.trim().lowercase().replace(WHITESPACE_REGEX, " ")
            if (normalized.isEmpty()) return null
            return SYSTEM_SETTINGS_ACTIONS[normalized]
        }

        private val APP_ALIASES: Map<String, List<String>> = mapOf(
            "google maps" to listOf("com.google.android.apps.maps", "Maps", "Google Maps"),
            "maps" to listOf("com.google.android.apps.maps", "Maps", "Google Maps"),
            "google" to listOf("com.google.android.googlequicksearchbox", "Google", "com.android.chrome", "Chrome"),
            "google search" to listOf("com.google.android.googlequicksearchbox", "Google", "com.android.chrome", "Chrome"),
            "google app" to listOf("com.google.android.googlequicksearchbox", "Google", "com.android.chrome", "Chrome"),
            "browser" to listOf("com.android.chrome", "Chrome", "Browser", "Samsung Internet", "Firefox"),
            "web browser" to listOf("com.android.chrome", "Chrome", "Browser", "Samsung Internet", "Firefox"),
            "internet" to listOf("com.android.chrome", "Chrome", "Browser", "Samsung Internet", "Firefox"),
            "chrome" to listOf("com.android.chrome", "Chrome"),
            "play store" to listOf("com.android.vending", "Play Store", "Google Play Store"),
            "google play" to listOf("com.android.vending", "Play Store", "Google Play Store"),
            "youtube" to listOf("com.google.android.youtube", "YouTube"),
            "yt" to listOf("com.google.android.youtube", "YouTube"),
            "whatsapp" to listOf("com.whatsapp", "com.whatsapp.w4b", "WhatsApp"),
            "wa" to listOf("com.whatsapp", "com.whatsapp.w4b", "WhatsApp"),
            "phone" to listOf("com.google.android.dialer", "com.samsung.android.dialer", "Phone"),
            "dialer" to listOf("com.google.android.dialer", "com.samsung.android.dialer", "Phone"),
            "messages" to listOf("com.google.android.apps.messaging", "com.samsung.android.messaging", "Messages"),
            "sms" to listOf("com.google.android.apps.messaging", "com.samsung.android.messaging", "Messages"),
            "photos" to listOf("com.google.android.apps.photos", "Photos", "Gallery"),
            "gallery" to listOf("com.google.android.apps.photos", "Photos", "Gallery"),
            "clock" to listOf("com.google.android.deskclock", "com.sec.android.app.clockpackage", "Clock"),
            "alarm" to listOf("com.google.android.deskclock", "com.sec.android.app.clockpackage", "Clock"),
            "timer" to listOf("com.google.android.deskclock", "com.sec.android.app.clockpackage", "Clock"),
            "calendar" to listOf("com.google.android.calendar", "Calendar"),
            "calculator" to listOf("com.google.android.calculator", "Calculator"),
            "contacts" to listOf("com.google.android.contacts", "Contacts"),
            "camera" to listOf("Camera"),
            "gmail" to listOf("com.google.android.gm", "Gmail", "Mail"),
            "email" to listOf("com.google.android.gm", "Gmail", "Mail"),
            "mail" to listOf("com.google.android.gm", "Gmail", "Mail")
        )

        internal fun resolveAppAliasCandidates(target: String): List<String> {
            val trimmed = target.trim()
            if (trimmed.isEmpty()) return emptyList()
            val normalized = trimmed.lowercase().replace(WHITESPACE_REGEX, " ")
            val aliases = APP_ALIASES[normalized].orEmpty()
            return (aliases + trimmed).distinctBy { it.lowercase() }
        }
    }
}

