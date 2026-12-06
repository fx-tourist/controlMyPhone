package com.controlMyPhone.ui.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.View

class OverlayBoundsView(context: Context) : View(context) {

    private val boundsList = mutableListOf<Rect>()

    private val strokePaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#22C55E") // 亮绿色四条边框线
        strokeWidth = 2.5f * context.resources.displayMetrics.density
        isAntiAlias = true
    }

    private val locationOnScreen = IntArray(2)

    fun setBoundsList(rects: List<Rect>) {
        boundsList.clear()
        boundsList.addAll(rects)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        getLocationOnScreen(locationOnScreen)
        val offsetY = locationOnScreen[1]

        for (rect in boundsList) {
            val drawRect = Rect(rect.left, rect.top - offsetY, rect.right, rect.bottom - offsetY)
            if (drawRect.width() > 0 && drawRect.height() > 0) {
                // 仅绘制四条外框绿线，中间完全透明
                canvas.drawRect(drawRect, strokePaint)
            }
        }
    }
}
