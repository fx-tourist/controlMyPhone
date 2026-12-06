package com.controlMyPhone.ui.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import com.controlMyPhone.model.UiNodeDto

object LayoutBoundsHighlightManager {

    private const val TAG = "BoundsHighlightManager"
    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentOverlayView: OverlayBoundsView? = null
    private var dismissRunnable: Runnable? = null

    @Volatile
    var isEnabled: Boolean = true

    /**
     * 以绿色矩形短暂高亮采集到的控件边界，随后移除悬浮层
     * 使用 FLAG_NOT_TOUCHABLE，使触摸事件由下层窗口处理
     */
    fun highlightTree(context: Context, rootNode: UiNodeDto?) {
        if (!isEnabled || rootNode == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
            Log.d(TAG, "Overlay permission not granted, skipping bounds highlight.")
            return
        }

        val rectList = mutableListOf<Rect>()
        collectBounds(rootNode, rectList)

        if (rectList.isEmpty()) return

        mainHandler.post {
            showOverlay(context.applicationContext, rectList)
        }
    }

    private fun collectBounds(node: UiNodeDto, list: MutableList<Rect>) {
        val boundsStr = node.bounds
        if (!boundsStr.isNullOrBlank()) {
            val rect = parseBoundsString(boundsStr)
            if (rect != null && rect.width() > 0 && rect.height() > 0) {
                list.add(rect)
            }
        }
        val childList = node.children ?: emptyList()
        for (child in childList) {
            collectBounds(child, list)
        }
    }

    private fun parseBoundsString(boundsStr: String): Rect? {
        return try {
            // 格式: "[left,top][right,bottom]"
            val parts = boundsStr.replace("[", "").replace("]", ",").split(",")
            if (parts.size >= 4) {
                val left = parts[0].toInt()
                val top = parts[1].toInt()
                val right = parts[2].toInt()
                val bottom = parts[3].toInt()
                Rect(left, top, right, bottom)
            } else null
        } catch (e: Exception) {
            null
        }
    }

    private fun showOverlay(context: Context, rectList: List<Rect>) {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return

        removeCurrentOverlay(windowManager)

        val overlayView = OverlayBoundsView(context).apply {
            setBoundsList(rectList)
        }

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )

        try {
            windowManager.addView(overlayView, params)
            currentOverlayView = overlayView

            // 1秒后自动淡出消失
            dismissRunnable = Runnable {
                removeCurrentOverlay(windowManager)
            }
            mainHandler.postDelayed(dismissRunnable!!, 1000L)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add overlay bounds view", e)
        }
    }

    private fun removeCurrentOverlay(windowManager: WindowManager) {
        dismissRunnable?.let { mainHandler.removeCallbacks(it) }
        dismissRunnable = null

        currentOverlayView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to remove overlay view", e)
            }
        }
        currentOverlayView = null
    }
}
