package com.controlMyPhone.ui.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

object AgentPromptOverlayManager {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentPromptView: LinearLayout? = null
    private var dismissRunnable: Runnable? = null

    @Volatile
    private var enabled: Boolean = true

    fun setEnabled(context: Context, show: Boolean) {
        enabled = show
        if (!show) {
            mainHandler.post {
                val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                if (windowManager != null) removeCurrentPrompt(windowManager)
            }
        }
    }

    /**
     * 在 Agent 操作完成后触发悬浮胶囊提示，统一展示在屏幕正下方，1 秒后自动淡出消失。
     * 使用 FLAG_NOT_TOUCHABLE，不拦截触摸与手势。
     */
    fun showPrompt(context: Context, text: String) {
        if (!enabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
            return
        }

        mainHandler.post {
            if (enabled) showPromptInternal(context.applicationContext, text)
        }
    }

    private fun showPromptInternal(context: Context, messageText: String) {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return

        // 如果之前有提示悬浮窗，先移除
        removeCurrentPrompt(windowManager)

        val density = context.resources.displayMetrics.density

        // 构建胶囊样式容器
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())

            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20 * density
                setColor(Color.parseColor("#EE0F172A")) // 深色半透明胶囊背景
                setStroke((1 * density).toInt(), Color.parseColor("#3322C55E")) // 微弱绿边框
            }
        }

        // 绿色小圆点指示灯
        val greenDot = android.view.View(context).apply {
            layoutParams = LinearLayout.LayoutParams((8 * density).toInt(), (8 * density).toInt()).apply {
                rightMargin = (8 * density).toInt()
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#22C55E"))
            }
        }

        // 提示文字
        val textView = TextView(context).apply {
            text = messageText
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }

        container.addView(greenDot)
        container.addView(textView)

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (80 * density).toInt() // 统一显示在屏幕正下方（底部上方 80dp）
        }

        try {
            windowManager.addView(container, params)
            currentPromptView = container

            // 1秒后自动淡出销毁
            dismissRunnable = Runnable {
                removeCurrentPrompt(windowManager)
            }
            mainHandler.postDelayed(dismissRunnable!!, 1000L)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun removeCurrentPrompt(windowManager: WindowManager) {
        dismissRunnable?.let { mainHandler.removeCallbacks(it) }
        dismissRunnable = null

        currentPromptView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        currentPromptView = null
    }
}
