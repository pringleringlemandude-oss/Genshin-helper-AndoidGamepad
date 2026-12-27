package com.genshinhelper.odin.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.View

/**
 * Renders the latest cropped minimap Bitmap with a crisp green calibration rim circle
 * and dead-center crosshair so any 1-pixel alignment offset is immediately visible.
 */
class CropPreviewView(context: Context) : View(context) {
    private var bitmap: Bitmap? = null
    private var showGuides: Boolean = true

    private val bgPaint = Paint().apply {
        color = Color.argb(220, 18, 22, 30)
        style = Paint.Style.FILL
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 80, 255, 120)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 210, 220, 235)
        textSize = 24f
        textAlign = Paint.Align.CENTER
    }
    private val srcRect = Rect()
    private val dstRect = RectF()

    fun updateBitmap(bmp: Bitmap?, guides: Boolean = true) {
        bitmap = bmp
        showGuides = guides
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val side = minOf(w, h)
        val left = (w - side) * 0.5f
        val top = (h - side) * 0.5f
        dstRect.set(left, top, left + side, top + side)

        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled) {
            srcRect.set(0, 0, bmp.width, bmp.height)
            canvas.drawBitmap(bmp, srcRect, dstRect, bitmapPaint)
        } else {
            canvas.drawText("Waiting for capture...", w * 0.5f, h * 0.5f + 8f, textPaint)
        }

        if (showGuides && side > 20f) {
            val cx = dstRect.centerX()
            val cy = dstRect.centerY()
            val radius = side * 0.5f - 2f
            canvas.drawCircle(cx, cy, radius, guidePaint)
            val cross = side * 0.08f
            canvas.drawLine(cx - cross, cy, cx + cross, cy, guidePaint)
            canvas.drawLine(cx, cy - cross, cx, cy + cross, guidePaint)
        }
    }
}
