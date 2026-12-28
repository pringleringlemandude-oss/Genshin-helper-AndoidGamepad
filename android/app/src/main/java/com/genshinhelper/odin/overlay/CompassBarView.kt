package com.genshinhelper.odin.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import com.genshinhelper.odin.cv.MapPin
import com.genshinhelper.odin.cv.PoseResult
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Compact 1-line floating **360° Directional Compass Bar** (Mini-HUD).
 *
 * Shows a live rotating arrow relative to the player's camera heading (`bearing - cameraHeading`),
 * target pin name, route step or Target Lock badge (`🔒`), live distance (`42m`), and floor hint.
 */
class CompassBarView(context: Context) : View(context) {

    private var pose: PoseResult? = null
    private var targetPin: MapPin? = null
    private var isTargetLocked: Boolean = false
    private var routeBadge: String? = null
    private var isDetour: Boolean = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(226, 18, 22, 34)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 211, 188, 142)
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
    }
    private val dialBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 30, 38, 56)
        style = Paint.Style.FILL
    }
    private val arrowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val arrowStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(12, 16, 24)
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(245, 238, 215)
        textSize = 22f
        isFakeBoldText = true
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(160, 215, 250)
        textSize = 18f
    }
    private val distPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(130, 250, 175)
        textSize = 23f
        isFakeBoldText = true
        textAlign = Paint.Align.RIGHT
    }

    private val rect = RectF()
    private val arrowPath = Path()

    fun updateState(
        nextPose: PoseResult?,
        nextPin: MapPin?,
        locked: Boolean,
        nextRouteBadge: String?,
        detour: Boolean,
    ) {
        pose = nextPose
        targetPin = nextPin
        isTargetLocked = locked
        routeBadge = nextRouteBadge
        isDetour = detour
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 60f || h < 24f) return

        rect.set(2f, 2f, w - 2f, h - 2f)
        borderPaint.color = when {
            isTargetLocked -> Color.argb(235, 252, 211, 77)
            isDetour -> Color.argb(235, 198, 146, 255)
            routeBadge != null -> Color.argb(230, 96, 226, 255)
            else -> Color.argb(195, 211, 188, 142)
        }
        canvas.drawRoundRect(rect, h * 0.45f, h * 0.45f, bgPaint)
        canvas.drawRoundRect(rect, h * 0.45f, h * 0.45f, borderPaint)

        val dialR = (h * 0.36f).coerceAtLeast(12f)
        val dialCx = dialR + 12f
        val dialCy = h * 0.5f
        canvas.drawCircle(dialCx, dialCy, dialR, dialBgPaint)

        val p = pose
        val pin = targetPin
        if (p == null || !p.hasValidCoords || pin == null) {
            titlePaint.textSize = (h * 0.34f).coerceIn(14f, 20f)
            val msg = if (p == null || !p.hasValidCoords) "360° Compass · Locating..." else "360° Compass · No target pin"
            canvas.drawText(msg, dialCx + dialR + 12f, dialCy + titlePaint.textSize * 0.35f, titlePaint)
            return
        }

        val dx = pin.x - p.x
        val dy = pin.y - p.y
        val dist = hypot(dx, dy)
        // World bearing: 0° = North (-Y), 90° = East (+X)
        val bearingDeg = (Math.toDegrees(atan2(dx, -dy)) + 360.0) % 360.0
        val headingDeg = if (p.heading.isNaN()) 0.0 else p.heading
        val relDeg = normalizeAngle180(bearingDeg - headingDeg)
        val absRel = abs(relDeg)

        // Color cue: Green = straight ahead, Gold = veer, Orange = sharp turn/behind
        arrowFillPaint.color = when {
            absRel <= 25.0 -> Color.rgb(95, 245, 155)
            absRel <= 85.0 -> Color.rgb(252, 211, 77)
            else -> Color.rgb(255, 130, 95)
        }

        // Draw 360° rotating relative arrow inside dial
        canvas.save()
        canvas.translate(dialCx, dialCy)
        canvas.rotate(relDeg.toFloat())
        val aLen = dialR * 0.78f
        val aWid = dialR * 0.56f
        arrowPath.reset()
        arrowPath.moveTo(0f, -aLen)
        arrowPath.lineTo(aWid, aLen * 0.72f)
        arrowPath.lineTo(0f, aLen * 0.30f)
        arrowPath.lineTo(-aWid, aLen * 0.72f)
        arrowPath.close()
        canvas.drawPath(arrowPath, arrowFillPaint)
        canvas.drawPath(arrowPath, arrowStrokePaint)
        canvas.restore()

        // Right-aligned live distance + floor elevation hint
        distPaint.textSize = (h * 0.38f).coerceIn(16f, 22f)
        distPaint.color = arrowFillPaint.color
        val floorHint = computeFloorHint(p, pin)
        val distText = String.format("%.0fm%s", dist, floorHint)
        val distX = w - 14f
        canvas.drawText(distText, distX, dialCy + distPaint.textSize * 0.35f, distPaint)

        // Center text: badge + clipped pin name
        val textLeft = dialCx + dialR + 10f
        val distWidth = distPaint.measureText(distText) + 18f
        val availW = (w - textLeft - distWidth).coerceAtLeast(40f)

        val prefix = buildString {
            if (isTargetLocked) append("🔒 ")
            if (isDetour) append("DETOUR · ")
            else if (!routeBadge.isNullOrBlank()) append("$routeBadge ")
        }
        val fullLabel = "$prefix${pin.name}"
        titlePaint.textSize = (h * 0.35f).coerceIn(14f, 20f)
        val fitted = ellipsize(fullLabel, titlePaint, availW)
        canvas.drawText(fitted, textLeft, dialCy + titlePaint.textSize * 0.34f, titlePaint)
    }

    private fun computeFloorHint(pose: PoseResult, pin: MapPin): String {
        val playerUg = pose.layerId > 0.0
        val pinUg = pin.floorId != null && pin.floorId > 0
        return when {
            !playerUg && pinUg -> " ▼"
            playerUg && !pinUg -> " ▲"
            playerUg && pinUg && pin.floorId != pose.layerId.toInt() -> " ↕"
            else -> ""
        }
    }

    private fun ellipsize(text: String, paint: Paint, maxW: Float): String {
        if (paint.measureText(text) <= maxW) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxW) {
            end--
        }
        return text.substring(0, end) + "…"
    }

    companion object {
        fun normalizeAngle180(deg: Double): Double {
            var a = ((deg % 360.0) + 360.0) % 360.0
            if (a > 180.0) a -= 360.0
            return a
        }
    }
}
