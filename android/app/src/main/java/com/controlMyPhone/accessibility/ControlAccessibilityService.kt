package com.controlMyPhone.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.controlMyPhone.screenshot.ScreenshotException
import com.controlMyPhone.screenshot.encodeScreenshot
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import com.controlMyPhone.model.UiNodeDto
import com.controlMyPhone.model.UiTreeResult
import com.controlMyPhone.ui.overlay.LayoutBoundsHighlightManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.Executor

data class ActionResult(
    val success: Boolean,
    val message: String,
    val verified: Boolean = false,
    val extraData: JsonObject? = null
)

data class ScreenshotData(
    val base64Image: String,
    val width: Int,
    val height: Int,
    val originalWidth: Int,
    val originalHeight: Int,
    val scaleRatio: Float,
    val backend: String = "accessibility",
    val containsSecureLayers: Boolean = false
)

data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false
)

data class KeyboardPreparation(val keyboardWasVisible: Boolean)

class ControlAccessibilityService : AccessibilityService() {

    private val keyboardHandler = Handler(Looper.getMainLooper())
    private val keyboardOperations = mutableSetOf<Any>()
    private var keyboardPreparation: CompletableDeferred<KeyboardPreparation>? = null
    private var keyboardRestoration: CompletableDeferred<Unit>? = null
    private var keyboardRecoveryPending = false
    private val keyboardRecoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    companion object {
        private const val TAG = "ControlA11yService"

        @Volatile
        var instance: ControlAccessibilityService? = null
            private set

        fun isServiceConnected(): Boolean = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        restoreSoftKeyboard()
        Log.i(TAG, "ControlAccessibilityService connected.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 命令由 WebSocket 触发，不在普通界面事件中锁定键盘。
    }

    override fun onInterrupt() {
        restoreSoftKeyboard()
        Log.w(TAG, "ControlAccessibilityService interrupted.")
    }

    override fun onDestroy() {
        restoreSoftKeyboard() // 服务销毁时立刻解除软键盘隐抑
        keyboardRecoveryScope.cancel()
        super.onDestroy()
        if (instance == this) {
            instance = null
        }
        Log.i(TAG, "ControlAccessibilityService destroyed.")
    }

    // =========================================================================
    // 按次屏蔽软键盘及恢复自动输入；不通过返回键收起输入法。
    // =========================================================================

    /** 按次屏蔽远程界面操作期间的输入法，最后一个操作结束后恢复自动输入。 */
    suspend fun <T> withSoftKeyboardSuppressed(block: suspend (KeyboardPreparation) -> T): T =
        withContext(Dispatchers.Main.immediate) {
            // An old operation's recovery must finish before a new operation acquires HIDDEN.
            while (keyboardRestoration != null) keyboardRestoration?.await()
            val firstOperation = keyboardOperations.isEmpty()
            val preparation = keyboardPreparation ?: CompletableDeferred<KeyboardPreparation>().also {
                keyboardPreparation = it
            }
            val operation = Any()
            keyboardOperations.add(operation)
            try {
                if (firstOperation) {
                    val visible = isSoftKeyboardVisible()
                    keyboardRecoveryPending = true
                    requestKeyboardMode(SHOW_MODE_HIDDEN)
                    if (visible) {
                        val deadline = SystemClock.uptimeMillis() + 2000L
                        awaitKeyboardHiddenAndStable(deadline)
                    }
                    preparation.complete(KeyboardPreparation(visible))
                }
                val prepared = preparation.await()
                check(operation in keyboardOperations) { "键盘操作已取消，请重新获取界面" }
                block(prepared)
            } catch (error: Throwable) {
                preparation.completeExceptionally(error)
                throw error
            } finally {
                // 使用独立令牌，避免断线前的旧操作释放重连后的新操作。
                if (keyboardOperations.remove(operation) && keyboardOperations.isEmpty()) {
                    keyboardPreparation = null
                    restoreKeyboardMode()
                }
            }
        }

    private suspend fun requestKeyboardMode(mode: Int) {
        val controller = softKeyboardController
        val changed = CompletableDeferred<Unit>()
        val listener = SoftKeyboardController.OnShowModeChangedListener { source, value ->
            if (value == mode && runCatching { source.showMode }.getOrNull() == mode) changed.complete(Unit)
        }
        controller.addOnShowModeChangedListener(listener, keyboardHandler)
        try {
            val already = controller.showMode == mode
            check(setSoftKeyboardMode(mode)) { "无法设置输入法屏蔽状态，已取消操作" }
            if (!already) withTimeout(400) { changed.await() }
            // The accessibility callback and IMMS settings observer are separate consumers.
            // Allow a frame for policy propagation before UI input or the next transition.
            if (Build.VERSION.SDK_INT >= 37) delay(32)
        } finally {
            controller.removeOnShowModeChangedListener(listener)
        }
    }

    private suspend fun restoreKeyboardMode() = withContext(NonCancellable + Dispatchers.Main.immediate) {
        keyboardRestoration?.let { it.await(); return@withContext }
        val finished = CompletableDeferred<Unit>()
        keyboardRestoration = finished
        try {
            requestKeyboardMode(SHOW_MODE_AUTO)
            if (Build.VERSION.SDK_INT >= 37) {
                // Android 17 can retain a denied IME-show request in the client's InsetsController.
                // Reasserting suppression after AUTO makes the system issue a fresh hide to that
                // same window, clearing the request without Back, blur, or switching activities.
                requestKeyboardMode(SHOW_MODE_HIDDEN)
                requestKeyboardMode(SHOW_MODE_AUTO)
            }
            keyboardRecoveryPending = false
        } catch (error: Exception) {
            Log.e(TAG, "Keyboard mode recovery failed", error)
        } finally {
            setSoftKeyboardMode(SHOW_MODE_AUTO)
            if (keyboardRestoration === finished) keyboardRestoration = null
            finished.complete(Unit)
        }
    }

    private fun setSoftKeyboardMode(mode: Int): Boolean =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                softKeyboardController.setShowMode(mode)
            } else false
        } catch (e: Exception) {
            Log.d(TAG, "Soft keyboard mode change ignored: ${e.message}")
            false
        }

    fun isSoftKeyboardVisible(): Boolean = windows.any {
        it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
            Rect().also(it::getBoundsInScreen).let { rect -> !rect.isEmpty }
    }

    private suspend fun awaitKeyboardHiddenAndStable(deadline: Long) {
        var previous: Long? = null
        var stableSince = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() < deadline) {
            val now = SystemClock.uptimeMillis()
            if (isSoftKeyboardVisible()) {
                previous = null
                stableSince = now
            } else {
                val signature = windowLayoutSignature()
                if (signature == null || signature != previous) {
                    previous = signature
                    stableSince = now
                } else if (now - stableSince >= 200L) {
                    return
                }
            }
            delay(32)
        }
        error("键盘收起或界面稳定等待超时，已取消操作，请重新获取界面后重试")
    }

    /** 只比较几何位置，不受时钟、倒计时或输入内容变化影响。 */
    private fun windowLayoutSignature(): Long? {
        var signature = 1L
        var visited = 0
        for (window in windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }) {
            val root = window.root ?: continue
            val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                try {
                    if (visited++ < 128) {
                        val rect = Rect()
                        node.getBoundsInScreen(rect)
                        signature = 31 * signature + rect.hashCode()
                        for (index in 0 until node.childCount.coerceAtMost(128)) {
                            if (visited + queue.size >= 128) break
                            node.getChild(index)?.let(queue::add)
                        }
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    node.recycle()
                }
            }
        }
        return signature.takeIf { visited > 0 }
    }

    /**
     * 恢复系统默认软键盘展示模式 (断开连接或服务退出时调用)
     */
    fun restoreSoftKeyboard() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            keyboardHandler.post { restoreSoftKeyboard() }
            return
        }
        val recovering = keyboardRecoveryPending || keyboardOperations.isNotEmpty() || keyboardPreparation != null ||
            runCatching { softKeyboardController.showMode }.getOrDefault(SHOW_MODE_AUTO) != SHOW_MODE_AUTO
        keyboardOperations.clear()
        keyboardPreparation?.completeExceptionally(IllegalStateException("键盘操作已取消"))
        keyboardPreparation = null
        if (keyboardRestoration != null) return // The in-flight recovery already owns its transitions.
        setSoftKeyboardMode(SHOW_MODE_AUTO)
        if (recovering && keyboardRestoration == null) {
            keyboardRecoveryScope.launch { restoreKeyboardMode() }
        }
    }

    // =========================================================================
    // Shell 与 Root 命令执行 (支持前台等待/自定义超时与后台非阻塞异步派发)
    // =========================================================================

    suspend fun executeShellCommand(
        command: String,
        useRoot: Boolean = false,
        timeoutMs: Long = 10000L,
        isBackground: Boolean = false
    ): ShellResult = com.controlMyPhone.network.ShellRunner.execute(command, useRoot, timeoutMs, isBackground)

    // =========================================================================
    // 多 Window 根节点获取
    // =========================================================================

    private fun getWindowRoots(): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            val windowList = windows
            if (!windowList.isNullOrEmpty()) {
                // 按 window.layer 从底到顶排序 (Z-order)
                val sortedWindows = windowList.sortedBy { try { it.layer } catch (e: Exception) { 0 } }
                for (w in sortedWindows) {
                    val r = try { w.root } catch (e: Exception) { null }
                    if (r != null) {
                        try { r.refresh() } catch (e: Exception) { } // 刷新 AMS IPC 缓存
                        roots.add(r)
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "getWindows exception: ${e.message}")
        }

        if (roots.isEmpty()) {
            val activeRoot = try { rootInActiveWindow } catch (e: Exception) { null }
            if (activeRoot != null) {
                try { activeRoot.refresh() } catch (e: Exception) { }
                roots.add(activeRoot)
            }
        }
        return roots
    }

    // =========================================================================
    // 收集窗口节点；界面数据后处理由服务端负责
    // =========================================================================

    /**
     * 获取当前屏幕布局控件结构
     * 优先读取 rootInActiveWindow 的包名，再合并其他窗口的节点
     * @param cleanNoise 保留兼容参数；噪声过滤策略由服务端控制
     * @param maxDepth 控件树最大解析深度，默认 100
     * @param maxNodes 控件树最大解析节点数，默认 500
     */
    fun getUiTreeResult(
        cleanNoise: Boolean = true,
        maxDepth: Int = 100,
        maxNodes: Int = 500
    ): UiTreeResult {
        val activeRoot = try { rootInActiveWindow } catch (e: Exception) { null }
        val activePkg = try { activeRoot?.packageName?.toString() } catch (e: Exception) { null }

        val windowRoots = getWindowRoots()
        if (windowRoots.isEmpty() && activeRoot == null) {
            return UiTreeResult(packageName = "unknown", root = null)
        }

        val fallbackPkg = windowRoots.mapNotNull { try { it.packageName?.toString() } catch (e: Exception) { null } }
            .filter { it.isNotBlank() && it != packageName && it != "android" && it != "com.miui.home" && it != "com.miui.gesture" && it != "com.android.systemui" }
            .firstOrNull()

        // 优先采用活动窗口的包名
        val primaryPackage: String = (if (!activePkg.isNullOrBlank() && activePkg != packageName && activePkg != "android") {
            activePkg
        } else {
            fallbackPkg ?: activePkg
        }) ?: "unknown"

        val nodeCounter = intArrayOf(0)
        val parsedRoots = mutableListOf<UiNodeDto>()

        for (root in windowRoots) {
            val dto = parseNodeTree(root, cleanNoise, currentDepth = 0, maxDepth = maxDepth, maxNodes = maxNodes, nodeCounter = nodeCounter)
            if (dto != null) {
                parsedRoots.add(dto)
            }
            try { root.recycle() } catch (e: Exception) { }
        }

        try { activeRoot?.recycle() } catch (e: Exception) { }

        val finalRoot = if (parsedRoots.size == 1) {
            parsedRoots[0]
        } else if (parsedRoots.size > 1) {
            // 多 Window 场景：合成一个全屏 WindowGroup 根，按 Z 轴包含底层与顶层弹窗
            UiNodeDto(
                className = "android.view.WindowGroup",
                bounds = parsedRoots.lastOrNull()?.bounds,
                visible = true,
                children = parsedRoots
            )
        } else {
            null
        }

        finalRoot?.let {
            LayoutBoundsHighlightManager.highlightTree(this, it)
        }

        return UiTreeResult(packageName = primaryPackage, root = if (primaryPackage == "unknown") null else finalRoot)
    }

    private fun parseNodeTree(
        node: AccessibilityNodeInfo,
        cleanNoise: Boolean,
        currentDepth: Int,
        maxDepth: Int,
        maxNodes: Int,
        nodeCounter: IntArray
    ): UiNodeDto? {
        if (nodeCounter[0] >= maxNodes || currentDepth > maxDepth) {
            return null
        }

        val nodePkg = try { node.packageName?.toString() } catch (e: Exception) { null }
        // 过滤掉 ControlMyPhone 自身 1px 悬浮保活层与提示胶囊节点，避免污染目标应用控件树
        if (nodePkg == packageName) {
            return null
        }

        val boundsRect = Rect()
        try { node.getBoundsInScreen(boundsRect) } catch (e: Exception) { }

        // 1. 合法 Bounds 校验：过滤掉 right <= left 或 bottom <= top 的无效/负高度回收节点
        val isBoundsValid = boundsRect.right > boundsRect.left && boundsRect.bottom > boundsRect.top
        if (!isBoundsValid) {
            return null
        }

        val boundsStr = "[${boundsRect.left},${boundsRect.top}][${boundsRect.right},${boundsRect.bottom}]"

        val parentRect = Rect()
        try { node.getBoundsInParent(parentRect) } catch (e: Exception) { }
        val boundsInParentStr = if (parentRect.width() > 0 && parentRect.height() > 0) {
            "[${parentRect.left},${parentRect.top}][${parentRect.right},${parentRect.bottom}]"
        } else null

        val drawingOrder = try { node.drawingOrder } catch (e: Exception) { 0 }

        nodeCounter[0]++

        val childrenList = mutableListOf<UiNodeDto>()
        val childCount = try { node.childCount } catch (e: Exception) { 0 }
        for (i in 0 until childCount) {
            if (nodeCounter[0] >= maxNodes) break
            val child = try { node.getChild(i) } catch (e: Exception) { null } ?: continue
            val childDto = parseNodeTree(child, cleanNoise, currentDepth + 1, maxDepth, maxNodes, nodeCounter)
            if (childDto != null) {
                childrenList.add(childDto)
            }
            try { child.recycle() } catch (e: Exception) { }
        }

        val nodeText = try { node.text?.toString() } catch (e: Exception) { null }
        val nodeDesc = try { node.contentDescription?.toString() } catch (e: Exception) { null }
        val nodeId = try { node.viewIdResourceName } catch (e: Exception) { null }
        val nodeClass = try { node.className?.toString() } catch (e: Exception) { null }

        val hintText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try { node.hintText?.toString() } catch (e: Exception) { null }
        } else null

        val errorText = try { node.error?.toString() } catch (e: Exception) { null }

        val tooltipText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try { node.tooltipText?.toString() } catch (e: Exception) { null }
        } else null

        val isClickable = try { node.isClickable } catch (e: Exception) { false }
        val isLongClickable = try { node.isLongClickable } catch (e: Exception) { false }
        val isScrollable = try { node.isScrollable } catch (e: Exception) { false }
        val isEditable = try { node.isEditable } catch (e: Exception) { false }
        val isFocusable = try { node.isFocusable } catch (e: Exception) { false }
        val isFocused = try { node.isFocused } catch (e: Exception) { false }
        val isCheckable = try { node.isCheckable } catch (e: Exception) { false }
        val isSelected = try { node.isSelected } catch (e: Exception) { false }
        val isChecked = try { node.isChecked } catch (e: Exception) { false }
        val isPassword = try { node.isPassword } catch (e: Exception) { false }
        val isEnabled = try { node.isEnabled } catch (e: Exception) { true }
        val isVisible = try { node.isVisibleToUser } catch (e: Exception) { true }

        val stateDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try { node.stateDescription?.toString() } catch (e: Exception) { null }
        } else null

        // 序列化通过边界、深度和数量检查的节点；服务端继续执行后处理
        return UiNodeDto(
            id = nodeId,
            text = nodeText,
            desc = nodeDesc,
            className = nodeClass,
            bounds = boundsStr,
            boundsInParent = boundsInParentStr,
            drawingOrder = if (drawingOrder > 0) drawingOrder else null,
            hint = hintText,
            error = errorText,
            tooltip = tooltipText,
            stateDesc = stateDesc,
            clickable = if (isClickable) true else null,
            longClickable = if (isLongClickable) true else null,
            scrollable = if (isScrollable) true else null,
            editable = if (isEditable) true else null,
            focusable = if (isFocusable) true else null,
            focused = if (isFocused) true else null,
            checkable = if (isCheckable) true else null,
            selected = if (isSelected) true else null,
            checked = if (isChecked) true else null,
            visible = if (isVisible) true else null,
            password = if (isPassword) true else null,
            enabled = if (!isEnabled) false else null,
            children = if (childrenList.isNotEmpty()) childrenList else null
        )
    }

    private fun String?.isNullOrBlank(): Boolean = this == null || this.trim().isEmpty()

    // =========================================================================
    // 点击与寻找节点 (倒序遍历所有 Window，优先全屏最顶层弹窗与手势 Tap 穿透)
    // =========================================================================

    suspend fun clickNode(
        targetText: String? = null,
        targetId: String? = null,
        targetClass: String? = null,
        targetBounds: String? = null,
        useGesture: Boolean = true
    ): ActionResult = withContext(Dispatchers.Main) {
        val windowRoots = getWindowRoots()
        if (windowRoots.isEmpty()) {
            return@withContext ActionResult(false, "无法获取当前前台窗口根节点 (屏幕可能处于黑屏或切换中)")
        }

        val matchedNode = findMatchingNodeInRoots(windowRoots, targetText, targetId, targetClass, targetBounds)

        if (matchedNode != null) {
            val rect = Rect()
            try { matchedNode.getBoundsInScreen(rect) } catch (e: Exception) { }
            val centerX = rect.centerX().toFloat()
            val centerY = rect.centerY().toFloat()

            // 点击前的原始状态
            val initialSelected = try { matchedNode.isSelected } catch (e: Exception) { false }
            val initialChecked = try { matchedNode.isChecked } catch (e: Exception) { false }
            val initialText = try { matchedNode.text?.toString() } catch (e: Exception) { "" }

            val success: Boolean
            val clickType: String

            if (useGesture && rect.width() > 0 && rect.height() > 0) {
                // 优先使用坐标手势点击，以兼容未正确实现无障碍点击的控件
                val tapResult = dispatchTapGesture(centerX, centerY)
                if (tapResult.success) {
                    success = true
                    clickType = "真实手势 Tap (${centerX.toInt()}, ${centerY.toInt()})"
                } else {
                    // 若物理手势被拦截，降级使用无障碍 ACTION_CLICK
                    success = performClickAncestor(matchedNode)
                    clickType = "无障碍 Action 点击 (手势降级)"
                }
            } else {
                // 降级策略：优先无障碍 Action 点击
                var actionSuccess = performClickAncestor(matchedNode)
                if (!actionSuccess) {
                    actionSuccess = dispatchTapGesture(centerX, centerY).success
                    clickType = "真实手势 Tap (Action 降级)"
                } else {
                    clickType = "无障碍 Action 点击"
                }
                success = actionSuccess
            }

            // 点击后尝试二次校验节点状态变化
            var verified = false
            var finalSelected = initialSelected
            var finalChecked = initialChecked
            var finalText = initialText

            val newRoots = getWindowRoots()
            if (newRoots.isNotEmpty()) {
                val newMatchedNode = findMatchingNodeInRoots(newRoots, targetText, targetId, targetClass, targetBounds)
                if (newMatchedNode != null) {
                    finalSelected = try { newMatchedNode.isSelected } catch (e: Exception) { false }
                    finalChecked = try { newMatchedNode.isChecked } catch (e: Exception) { false }
                    finalText = try { newMatchedNode.text?.toString() } catch (e: Exception) { "" }
                    if (finalSelected != initialSelected || finalChecked != initialChecked || finalText != initialText) {
                        verified = true
                    }
                    try { newMatchedNode.recycle() } catch (e: Exception) { }
                }
                for (r in newRoots) { try { r.recycle() } catch (e: Exception) { } }
            }

            try { matchedNode.recycle() } catch (e: Exception) { }
            for (r in windowRoots) { try { r.recycle() } catch (e: Exception) { } }

            val nodeStateJson = buildJsonObject {
                put("clicked", success)
                put("verified", verified)
                if (finalSelected) put("selected", true)
                if (finalChecked) put("checked", true)
                if (!finalText.isNullOrBlank()) put("text", finalText)
                put("bounds", "[${rect.left},${rect.top}][${rect.right},${rect.bottom}]")
            }

            val statusMsg = if (verified) {
                "成功通过 [$clickType] 点击并已验证状态变更 (verified=true, selected=$finalSelected, checked=$finalChecked)"
            } else {
                "通过 [$clickType] 派发点击指令 (verified=false，无法直接读取 DOM 变更，建议 Agent 截图确认)"
            }

            return@withContext ActionResult(
                success = success,
                message = statusMsg,
                verified = verified,
                extraData = nodeStateJson
            )
        }

        for (r in windowRoots) { try { r.recycle() } catch (e: Exception) { } }
        return@withContext ActionResult(false, "未能在屏幕上找到匹配的节点 (text='$targetText', id='$targetId', bounds='$targetBounds')")
    }

    private fun findMatchingNodeInRoots(
        windowRoots: List<AccessibilityNodeInfo>,
        targetText: String?,
        targetId: String?,
        targetClass: String?,
        targetBounds: String?
    ): AccessibilityNodeInfo? {
        // 从最顶层的 Window 开始搜寻 (倒序遍历)
        for (i in windowRoots.indices.reversed()) {
            val root = windowRoots[i]
            val matched = findMatchingNode(root, targetText, targetId, targetClass, targetBounds)
            if (matched != null) {
                return matched
            }
        }
        return null
    }

    private fun performClickAncestor(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            val clickable = try { current.isClickable } catch (e: Exception) { false }
            if (clickable) {
                val result = try { current.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (e: Exception) { false }
                if (result) return true
            }
            val parent = try { current.parent } catch (e: Exception) { null }
            if (current != node && current != null) {
                try { current.recycle() } catch (e: Exception) { }
            }
            current = parent
        }
        return false
    }

    private fun findMatchingNode(
        node: AccessibilityNodeInfo,
        targetText: String?,
        targetId: String?,
        targetClass: String?,
        targetBounds: String?
    ): AccessibilityNodeInfo? {
        val nodeText = try { node.text?.toString() } catch (e: Exception) { null }
        val nodeDesc = try { node.contentDescription?.toString() } catch (e: Exception) { null }
        val nodeId = try { node.viewIdResourceName } catch (e: Exception) { null }
        val nodeClass = try { node.className?.toString() } catch (e: Exception) { null }

        val boundsRect = Rect()
        try { node.getBoundsInScreen(boundsRect) } catch (e: Exception) { }
        val boundsStr = "[${boundsRect.left},${boundsRect.top}][${boundsRect.right},${boundsRect.bottom}]"

        var isMatch = false
        if (!targetId.isNullOrBlank() && nodeId == targetId) isMatch = true
        if (!targetText.isNullOrBlank()) {
            val textToFind = targetText!!
            val matchText = nodeText?.contains(textToFind, ignoreCase = true) == true
            val matchDesc = nodeDesc?.contains(textToFind, ignoreCase = true) == true
            if (matchText || matchDesc) {
                isMatch = true
            }
        }
        if (!targetBounds.isNullOrBlank() && boundsStr == targetBounds) isMatch = true

        if (isMatch) {
            if (targetClass.isNullOrBlank() || nodeClass == targetClass) {
                return node
            }
        }

        val childCount = try { node.childCount } catch (e: Exception) { 0 }
        for (i in 0 until childCount) {
            val child = try { node.getChild(i) } catch (e: Exception) { null } ?: continue
            val result = findMatchingNode(child, targetText, targetId, targetClass, targetBounds)
            if (result != null) {
                return result
            }
            try { child.recycle() } catch (e: Exception) { }
        }

        return null
    }

    // =========================================================================
    // 组件与方向手势滑动 (支持起点 longPressMs 长按 + 终点 pauseMs 停顿归零触控速度)
    // =========================================================================

    suspend fun swipeComponentsOrDirection(
        direction: String? = null,
        distanceRatio: Float = 0.5f,
        durationMs: Long = 300L,
        longPressMs: Long = 0L,
        pauseMs: Long = 100L,
        startText: String? = null,
        startId: String? = null,
        startClass: String? = null,
        startBounds: String? = null,
        endText: String? = null,
        endId: String? = null,
        endClass: String? = null,
        endBounds: String? = null
    ): ActionResult = withContext(Dispatchers.Main) {
        val needsNodes = !startText.isNullOrBlank() || !startId.isNullOrBlank() || !startBounds.isNullOrBlank() ||
            !endText.isNullOrBlank() || !endId.isNullOrBlank() || !endBounds.isNullOrBlank()
        val windowRoots = if (needsNodes) getWindowRoots() else emptyList()
        if (needsNodes && windowRoots.isEmpty()) {
            return@withContext ActionResult(false, "未获取到控件树，无法定位滑动目标")
        }

        // 查找起点组件与终点组件 (从最顶层 Window 开始搜寻)
        var startNode: AccessibilityNodeInfo? = null
        if (windowRoots.isNotEmpty() && (!startText.isNullOrBlank() || !startId.isNullOrBlank() || !startBounds.isNullOrBlank())) {
            startNode = findMatchingNodeInRoots(windowRoots, startText, startId, startClass, startBounds)
            if (startNode == null) {
                for (r in windowRoots) { try { r.recycle() } catch (e: Exception) { } }
                return@withContext ActionResult(false, "未在屏幕上找到滑动起点控件 (startText='$startText', startId='$startId', startBounds='$startBounds')")
            }
        }

        var endNode: AccessibilityNodeInfo? = null
        if (windowRoots.isNotEmpty() && (!endText.isNullOrBlank() || !endId.isNullOrBlank() || !endBounds.isNullOrBlank())) {
            endNode = findMatchingNodeInRoots(windowRoots, endText, endId, endClass, endBounds)
            if (endNode == null) {
                try { startNode?.recycle() } catch (e: Exception) { }
                for (r in windowRoots) { try { r.recycle() } catch (e: Exception) { } }
                return@withContext ActionResult(false, "未在屏幕上找到滑动终点控件 (endText='$endText', endId='$endId', endBounds='$endBounds')")
            }
        }

        // 模式 B：同时指定了 [起点组件] 和 [终点组件] -> 从起点组件中心按住 longPressMs 后平滑拖拽滑动至终点组件中心
        if (startNode != null && endNode != null) {
            val startRect = Rect()
            val endRect = Rect()
            try { startNode.getBoundsInScreen(startRect) } catch (e: Exception) { }
            try { endNode.getBoundsInScreen(endRect) } catch (e: Exception) { }

            try { startNode.recycle() } catch (e: Exception) { }
            try { endNode.recycle() } catch (e: Exception) { }
            for (r in windowRoots) { try { r.recycle() } catch (e: Exception) { } }

            val startX = startRect.centerX().toFloat()
            val startY = startRect.centerY().toFloat()
            val endX = endRect.centerX().toFloat()
            val endY = endRect.centerY().toFloat()

            return@withContext swipeCoordinates(
                startX = startX,
                startY = startY,
                endX = endX,
                endY = endY,
                durationMs = durationMs,
                longPressMs = longPressMs,
                pauseMs = pauseMs
            )
        }

        // 模式 A / 全屏模式：基于 [起点组件] 或全屏边界按方向滑动
        val targetRect = Rect()
        if (startNode != null) {
            try { startNode.getBoundsInScreen(targetRect) } catch (e: Exception) { }
            try { startNode.recycle() } catch (e: Exception) { }
            try { endNode?.recycle() } catch (e: Exception) { }
        } else if (endNode != null) {
            try { endNode.getBoundsInScreen(targetRect) } catch (e: Exception) { }
            try { endNode.recycle() } catch (e: Exception) { }
        } else {
            val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getMetrics(metrics)
            targetRect.set(0, 0, metrics.widthPixels, metrics.heightPixels)
        }
        for (r in windowRoots) { try { r.recycle() } catch (e: Exception) { } }

        val left = targetRect.left.toFloat()
        val top = targetRect.top.toFloat()
        val width = targetRect.width().toFloat()
        val height = targetRect.height().toFloat()
        val centerX = targetRect.centerX().toFloat()
        val centerY = targetRect.centerY().toFloat()

        val startX: Float
        val startY: Float
        val endX: Float
        val endY: Float

        val ratio = distanceRatio.coerceIn(0.1f, 0.9f)
        val dir = direction?.lowercase() ?: "up"

        when (dir) {
            "up" -> {
                startX = centerX
                endX = centerX
                startY = top + height * (0.5f + ratio / 2f)
                endY = top + height * (0.5f - ratio / 2f)
            }
            "down" -> {
                startX = centerX
                endX = centerX
                startY = top + height * (0.5f - ratio / 2f)
                endY = top + height * (0.5f + ratio / 2f)
            }
            "left" -> {
                startY = centerY
                endY = centerY
                startX = left + width * (0.5f + ratio / 2f)
                endX = left + width * (0.5f - ratio / 2f)
            }
            "right" -> {
                startY = centerY
                endY = centerY
                startX = left + width * (0.5f - ratio / 2f)
                endX = left + width * (0.5f + ratio / 2f)
            }
            else -> return@withContext ActionResult(false, "未知的滑动方向 '$direction'")
        }

        return@withContext swipeCoordinates(
            startX = startX,
            startY = startY,
            endX = endX,
            endY = endY,
            durationMs = durationMs,
            longPressMs = longPressMs,
            pauseMs = pauseMs
        )
    }

    suspend fun swipeCoordinates(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 300L,
        longPressMs: Long = 0L,
        pauseMs: Long = 100L
    ): ActionResult = withContext(Dispatchers.Main) {
        val validDuration = durationMs.coerceAtLeast(50L)
        val validPause = pauseMs.coerceAtLeast(0L)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && (longPressMs > 0 || validPause > 0)) {
            // 阶段 1：起点长按 (若 longPressMs > 0)
            var currentStroke: GestureDescription.StrokeDescription? = null

            if (longPressMs > 0) {
                val pathHold = Path().apply {
                    moveTo(startX, startY)
                    lineTo(startX + 0.1f, startY + 0.1f)
                }
                val holdStroke = GestureDescription.StrokeDescription(pathHold, 0, longPressMs, true)
                val holdGesture = GestureDescription.Builder().addStroke(holdStroke).build()

                val holdDeferred = CompletableDeferred<Boolean>()
                val holdResult = try {
                    dispatchGesture(holdGesture, object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) { holdDeferred.complete(true) }
                        override fun onCancelled(gestureDescription: GestureDescription?) { holdDeferred.complete(false) }
                    }, null)
                } catch (e: Exception) { false }

                if (!holdResult || !holdDeferred.await()) {
                    return@withContext ActionResult(false, "长按阶段被系统拒绝。坐标: (${startX.toInt()}, ${startY.toInt()})")
                }
                currentStroke = holdStroke
            }

            // 阶段 2：平滑位移 (从 start 到 end)
            val pathMove = Path().apply {
                if (currentStroke != null) {
                    moveTo(startX + 0.1f, startY + 0.1f)
                } else {
                    moveTo(startX, startY)
                }
                lineTo(endX, endY)
            }

            val willContinueAfterMove = validPause > 0
            val moveStroke = if (currentStroke != null) {
                currentStroke.continueStroke(pathMove, 0, validDuration, willContinueAfterMove)
            } else {
                GestureDescription.StrokeDescription(pathMove, 0, validDuration, willContinueAfterMove)
            }

            val moveGesture = GestureDescription.Builder().addStroke(moveStroke).build()
            val moveDeferred = CompletableDeferred<Boolean>()
            val moveResult = try {
                dispatchGesture(moveGesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) { moveDeferred.complete(true) }
                    override fun onCancelled(gestureDescription: GestureDescription?) { moveDeferred.complete(false) }
                }, null)
            } catch (e: Exception) { false }

            if (!moveResult || !moveDeferred.await()) {
                return@withContext ActionResult(false, "位移滑动阶段被系统拒绝。坐标: (${startX.toInt()}, ${startY.toInt()}) -> (${endX.toInt()}, ${endY.toInt()})")
            }

            // 阶段 3：终点结尾停顿 (若 validPause > 0，在终点停留 pauseMs 毫秒归零触控速度)
            if (validPause > 0) {
                val pathPause = Path().apply {
                    moveTo(endX, endY)
                    lineTo(endX + 0.1f, endY + 0.1f)
                }
                val pauseStroke = moveStroke.continueStroke(pathPause, 0, validPause, false)
                val pauseGesture = GestureDescription.Builder().addStroke(pauseStroke).build()

                val pauseDeferred = CompletableDeferred<Boolean>()
                val pauseResult = try {
                    dispatchGesture(pauseGesture, object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) { pauseDeferred.complete(true) }
                        override fun onCancelled(gestureDescription: GestureDescription?) { pauseDeferred.complete(false) }
                    }, null)
                } catch (e: Exception) { false }

                if (!pauseResult || !pauseDeferred.await()) {
                    return@withContext ActionResult(false, "终点停顿阶段被系统取消。坐标: (${endX.toInt()}, ${endY.toInt()})")
                }
            }

            val msg = buildString {
                if (longPressMs > 0) append("长按 ${longPressMs}ms 后")
                append("从 (${startX.toInt()}, ${startY.toInt()}) 滑动至 (${endX.toInt()}, ${endY.toInt()})")
                if (validPause > 0) append("（终点静止停顿 ${validPause}ms）")
            }

            return@withContext ActionResult(true, msg)
        } else {
            // 常规单 Stroke 手势 (API < 26 且无长按与停顿)
            val totalDuration = (longPressMs + validDuration + validPause).coerceAtLeast(100L)
            val path = Path().apply {
                moveTo(startX, startY)
                lineTo(endX, endY)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0, totalDuration)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()

            val deferred = CompletableDeferred<Boolean>()
            val result = try {
                dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) { deferred.complete(true) }
                    override fun onCancelled(gestureDescription: GestureDescription?) { deferred.complete(false) }
                }, null)
            } catch (e: Exception) { false }

            if (!result || !deferred.await()) {
                return@withContext ActionResult(false, "手势被系统拒绝。坐标: (${startX.toInt()}, ${startY.toInt()}) -> (${endX.toInt()}, ${endY.toInt()})")
            }

            return@withContext ActionResult(true, "从 (${startX.toInt()}, ${startY.toInt()}) 滑动至 (${endX.toInt()}, ${endY.toInt()})")
        }
    }

    private suspend fun dispatchTapGesture(x: Float, y: Float): ActionResult {
        return swipeCoordinates(x, y, x, y, 100L)
    }

    // =========================================================================
    // 增强文本输入
    // =========================================================================

    suspend fun inputText(textToInput: String, targetText: String? = null, targetId: String? = null): ActionResult = withContext(Dispatchers.Main) {
        val windowRoots = getWindowRoots()
        if (windowRoots.isEmpty()) {
            return@withContext ActionResult(false, "无法获取前台窗口根节点 (屏幕黑屏或处于切换中)")
        }

        var targetNode: AccessibilityNodeInfo? = null
        if (!targetText.isNullOrBlank() || !targetId.isNullOrBlank()) {
            targetNode = findMatchingNodeInRoots(windowRoots, targetText, targetId, null, null)
        }

        if (targetNode == null) {
            for (i in windowRoots.indices.reversed()) {
                targetNode = try { windowRoots[i].findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (e: Exception) { null }
                if (targetNode != null) break
            }
        }

        if (targetNode == null) {
            for (i in windowRoots.indices.reversed()) {
                targetNode = findFirstEditableNode(windowRoots[i])
                if (targetNode != null) break
            }
        }

        if (targetNode != null) {
            // 已有输入焦点时直接写入；再次点击/聚焦会重新唤起刚收起的输入法。
            if (!targetNode.isFocused) {
                val rect = Rect()
                try { targetNode.getBoundsInScreen(rect) } catch (e: Exception) { }
                if (rect.width() > 0 && rect.height() > 0) {
                    dispatchTapGesture(rect.centerX().toFloat(), rect.centerY().toFloat())
                }
                try { targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } catch (e: Exception) { }
            }

            // 步骤 2：使用 ACTION_SET_TEXT 填入文本
            val arguments = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToInput)
            }
            var success = try { targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments) } catch (e: Exception) { false }

            // 步骤 3：如果 ACTION_SET_TEXT 失败（常见于第三方自定义 WebView），使用剪贴板 + ACTION_PASTE 兜底
            if (!success) {
                try {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    if (clipboard != null) {
                        val clip = ClipData.newPlainText("agent_text", textToInput)
                        clipboard.setPrimaryClip(clip)
                        success = targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Clipboard paste fallback error: ${e.message}", e)
                }
            }

            // 读取输入后的实际文本
            val actualText = try {
                if (targetNode.refresh()) targetNode.text?.toString() else null
            } catch (e: Exception) { null }

            try { targetNode.recycle() } catch (e: Exception) { }
            for (r in windowRoots) { try { r.recycle() } catch (e: Exception) { } }

            val resultData = buildJsonObject {
                put("inputText", textToInput)
                put("actualText", actualText)
            }

            return@withContext if (success) {
                ActionResult(true, if (actualText != null) "成功填入文本 '$textToInput' (实际框内文本: '$actualText')"
                    else "已执行文本输入（无法读取输入框内容）", extraData = resultData)
            } else {
                ActionResult(false, "找到输入框，但 ACTION_SET_TEXT 与 剪贴板粘贴 均未生效", extraData = resultData)
            }
        }

        for (r in windowRoots) { try { r.recycle() } catch (e: Exception) { } }
        return@withContext ActionResult(false, "未能在屏幕上找到可输入的文本框控件 (targetText='$targetText', targetId='$targetId')")
    }

    private fun findFirstEditableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val isEditable = try { node.isEditable } catch (e: Exception) { false }
        if (isEditable) {
            return node
        }
        val childCount = try { node.childCount } catch (e: Exception) { 0 }
        for (i in 0 until childCount) {
            val child = try { node.getChild(i) } catch (e: Exception) { null } ?: continue
            val result = findFirstEditableNode(child)
            if (result != null) return result
            try { child.recycle() } catch (e: Exception) { }
        }
        return null
    }

    // =========================================================================
    // 关闭/强行停止应用 (closeApp)
    // =========================================================================

    suspend fun closeApp(packageName: String, force: Boolean = true): ActionResult = withContext(Dispatchers.Main) {
        if (packageName.isBlank()) {
            return@withContext ActionResult(false, "关闭应用失败: 包名不能为空")
        }

        // 1. 优先尝试系统 killBackgroundProcesses 清理后台进程
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            am?.killBackgroundProcesses(packageName)
        } catch (e: Exception) {
            Log.e(TAG, "killBackgroundProcesses error: ${e.message}", e)
        }

        if (force) {
            // 2. 强行停止模式：跳转至系统应用详情页，自动寻找“强行停止”按钮并点击确认
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                startActivity(intent)
                delay(400L) // 等待设置页加载

                val windowRoots = getWindowRoots()
                if (windowRoots.isNotEmpty()) {
                    val stopNode = findMatchingNodeInRoots(windowRoots, "强行停止", null, null, null)
                        ?: findMatchingNodeInRoots(windowRoots, "结束运行", null, null, null)
                        ?: findMatchingNodeInRoots(windowRoots, "Force stop", null, null, null)

                    if (stopNode != null) {
                        val isEnabled = try { stopNode.isEnabled } catch (e: Exception) { true }
                        if (isEnabled) {
                            val rect = Rect()
                            try { stopNode.getBoundsInScreen(rect) } catch (e: Exception) { }
                            if (rect.width() > 0 && rect.height() > 0) {
                                dispatchTapGesture(rect.centerX().toFloat(), rect.centerY().toFloat())
                            } else {
                                performClickAncestor(stopNode)
                            }
                            delay(300L)

                            // 确认弹窗“确定”/“强行停止”
                            val confirmRoots = getWindowRoots()
                            if (confirmRoots.isNotEmpty()) {
                                val confirmNode = findMatchingNodeInRoots(confirmRoots, "确定", null, null, null)
                                    ?: findMatchingNodeInRoots(confirmRoots, "强行停止", null, null, null)
                                    ?: findMatchingNodeInRoots(confirmRoots, "OK", null, null, null)
                                if (confirmNode != null) {
                                    val confirmRect = Rect()
                                    try { confirmNode.getBoundsInScreen(confirmRect) } catch (e: Exception) { }
                                    if (confirmRect.width() > 0 && confirmRect.height() > 0) {
                                        dispatchTapGesture(confirmRect.centerX().toFloat(), confirmRect.centerY().toFloat())
                                    } else {
                                        performClickAncestor(confirmNode)
                                    }
                                    try { confirmNode.recycle() } catch (e: Exception) { }
                                }
                                for (r in confirmRoots) { try { r.recycle() } catch (e: Exception) { } }
                            }
                        }
                        try { stopNode.recycle() } catch (e: Exception) { }
                    }
                    for (r in windowRoots) { try { r.recycle() } catch (e: Exception) { } }
                }

                // 尝试完后按 HOME 键回到桌面
                pressKey("home")

                return@withContext ActionResult(true, "已成功强行关闭应用 '$packageName'")
            } catch (e: Exception) {
                Log.e(TAG, "Force stop app exception: ${e.message}", e)
                pressKey("home")
                return@withContext ActionResult(false, "强行关闭应用 '$packageName' 出现异常: ${e.localizedMessage}")
            }
        } else {
            // 常规切后台模式
            pressKey("home")
            return@withContext ActionResult(true, "已将应用 '$packageName' 切至后台并尝试清理进程")
        }
    }

    // =========================================================================
    // 系统按键触发
    // =========================================================================

    private fun pressEnter(): ActionResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ActionResult(false, "回车操作需要 Android 11 或更高版本")
        }
        val roots = getWindowRoots()
        try {
            for (root in roots) {
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: continue
                try {
                    if (!focused.isEnabled || !focused.isEditable) continue
                    val accepted = focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    return if (accepted) ActionResult(true, "已向当前输入框发送回车／提交动作")
                    else ActionResult(false, "当前输入框不支持回车／提交动作")
                } finally {
                    focused.recycle()
                }
            }
            return ActionResult(false, "没有找到已聚焦的可编辑输入框，请先聚焦输入框")
        } finally {
            roots.forEach { it.recycle() }
        }
    }

    fun pressKey(key: String): ActionResult {
        if (key.equals("enter", ignoreCase = true)) return pressEnter()
        val action = when (key.lowercase()) {
            "back", "return" -> GLOBAL_ACTION_BACK
            "home", "desktop" -> GLOBAL_ACTION_HOME
            "recents", "apps" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_POWER_DIALOG else GLOBAL_ACTION_BACK
            else -> return ActionResult(false, "不支持的系统按键类型 '$key'")
        }
        val success = performGlobalAction(action)
        val keyName = when (key.lowercase()) {
            "back", "return" -> "返回键 (Back)"
            "home", "desktop" -> "主页键 (Home)"
            "recents", "apps" -> "多任务键 (Recents)"
            "notifications" -> "下拉通知栏 (Notifications)"
            "quick_settings" -> "快捷设置 (Quick Settings)"
            "power" -> "电源菜单 (Power)"
            else -> key
        }
        return if (success) {
            ActionResult(true, "按下了 $keyName")
        } else {
            ActionResult(false, "触发 $keyName 失败 (无障碍全局按键响应失败)")
        }
    }

    // =========================================================================
    // 截图接口
    // =========================================================================

    suspend fun takeScreenshotCompressed(
        maxWidth: Int = 1280,
        quality: Int = 60
    ): ScreenshotData = withContext(Dispatchers.Main) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw ScreenshotException("ACCESSIBILITY_UNSUPPORTED", "Android 11 以下不支持无障碍截图，正在尝试 Root")
        }
        val raw = withTimeoutOrNull(3500) {
            suspendCancellableCoroutine<Bitmap> { continuation ->
                try {
                    takeScreenshot(android.view.Display.DEFAULT_DISPLAY, Executor { it.run() }, object : TakeScreenshotCallback {
                        override fun onSuccess(result: ScreenshotResult) {
                            var hardware: Bitmap? = null
                            try {
                                if (!continuation.isActive) return
                                hardware = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                                val bitmap = hardware?.copy(Bitmap.Config.ARGB_8888, false)
                                    ?: throw IllegalStateException("Cannot read screenshot buffer")
                                continuation.resume(bitmap) { _, resource, _ -> resource.recycle() }
                            } catch (error: Exception) {
                                if (continuation.isActive) continuation.resumeWith(Result.failure(
                                    ScreenshotException("ACCESSIBILITY_CAPTURE_FAILED", "无障碍截图缓冲区读取失败：${error.message}")))
                            } finally {
                                hardware?.recycle()
                                result.hardwareBuffer.close()
                            }
                        }
                        override fun onFailure(errorCode: Int) {
                            if (continuation.isActive) continuation.resumeWith(Result.failure(ScreenshotException(
                                if (errorCode == 6) "ACCESSIBILITY_SECURE_WINDOW" else "ACCESSIBILITY_ERROR_$errorCode",
                                "无障碍截图失败（系统错误码 $errorCode）")))
                        }
                    })
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWith(Result.failure(
                        ScreenshotException("ACCESSIBILITY_CAPTURE_FAILED", "无障碍截图异常：${error.message}")))
                }
            }
        } ?: throw ScreenshotException("ACCESSIBILITY_TIMEOUT", "无障碍截图超时")
        try {
            encodeScreenshot(raw, maxWidth, quality)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            throw ScreenshotException("ACCESSIBILITY_ENCODE_FAILED", "截图编码失败：${error.message}")
        } finally {
            if (!raw.isRecycled) raw.recycle()
        }
    }
}
