package com.controlMyPhone.ui.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import com.controlMyPhone.accessibility.ControlAccessibilityService

object KeepScreenOnOverlayManager {

    private const val TAG = "KeepScreenOnOverlay"
    private var overlayView: View? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun enableKeepScreenOn(context: Context) {
        mainHandler.post {
            if (overlayView != null) {
                Log.d(TAG, "KeepScreenOn overlay already attached.")
                return@post
            }
            try {
                val a11yService = ControlAccessibilityService.instance
                val windowManager = (a11yService?.getSystemService(Context.WINDOW_SERVICE)
                    ?: context.getSystemService(Context.WINDOW_SERVICE)) as? WindowManager ?: return@post

                val layoutType = if (a11yService != null) {
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }

                val params = WindowManager.LayoutParams(
                    1, // 1px
                    1, // 1px
                    layoutType,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSPARENT
                ).apply {
                    x = 0
                    y = 0
                }

                val view = View(context).apply {
                    alpha = 0.01f
                    visibility = View.VISIBLE
                }

                windowManager.addView(view, params)
                overlayView = view
                Log.i(TAG, "KeepScreenOn overlay attached (1px, alpha 0.01f). Background screen timeout prevented.")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to attach KeepScreenOn overlay window", e)
            }
        }
    }

    fun disableKeepScreenOn(context: Context) {
        mainHandler.post {
            disableKeepScreenOnInternal(context)
        }
    }

    private fun disableKeepScreenOnInternal(context: Context) {
        overlayView?.let { view ->
            try {
                val a11yService = ControlAccessibilityService.instance
                val windowManager = (a11yService?.getSystemService(Context.WINDOW_SERVICE)
                    ?: context.getSystemService(Context.WINDOW_SERVICE)) as? WindowManager
                windowManager?.removeView(view)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to remove KeepScreenOn overlay view", e)
            }
        }
        overlayView = null
    }
}
