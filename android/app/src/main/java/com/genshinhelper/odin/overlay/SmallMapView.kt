package com.genshinhelper.odin.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.LruCache
import android.view.MotionEvent
import android.view.View
import com.genshinhelper.odin.cv.ActiveRoute
import com.genshinhelper.odin.cv.MapMeta
import com.genshinhelper.odin.cv.MapPin
import com.genshinhelper.odin.cv.NativeCvBridge
import com.genshinhelper.odin.cv.PoseResult
import com.genshinhelper.odin.cv.UndergroundOverlayMeta
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

/**
 * Lightweight native Android `Canvas` Small Map radar overlay.
 *
 * Draws:
 * - Official HoYoLAB HD color `.webp` tiles fetched via upstream `gh-net::HoyolabHdTileProvider`
 * - Nearby uncollected pins (Oculi, Chests, Puzzles, Waypoints) with tap-to-select
 * - Dashed guide vector to the active target pin
 * - Live cyan player arrow + camera FOV cone from Rust CV `[x, y, heading]`
 */
class SmallMapView(
    context: Context,
    private val collectedStore: CollectedPinsStore,
    private val onPinTapped: (MapPin) -> Unit,
) : View(context) {

    private var pose: PoseResult? = null
    private var mapMeta: MapMeta? = null
    private var pins: List<MapPin> = emptyList()
    private var selectedPinId: String? = null
    private var ugOverlayMeta: UndergroundOverlayMeta? = null
    private var activeRoute: ActiveRoute? = null
    private var activeRouteIdx: Int = 0

    private val ugBitmapCache = object : LruCache<String, Bitmap>(8) {}
    private val inflightUg = ConcurrentHashMap.newKeySet<String>()

    /** Display scale in screen-pixels per HoYoLAB world-unit (default ~0.55 px/world-unit). */
    var worldScalePx: Float = 0.55f
        private set

    private val tileBitmapCache = object : LruCache<String, Bitmap>(64) {
        override fun entryRemoved(evicted: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
            // Keep Android GC simple; avoid recycling bitmaps potentially still in draw queue.
        }
    }
    private val inflightTiles = ConcurrentHashMap.newKeySet<String>()
    private val tileExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SmallMapTileDecoder").apply { isDaemon = true }
    }

    // Screen-space hit list for tapping pins directly on the Small Map.
    private data class DrawnPin(val pin: MapPin, val sx: Float, val sy: Float)
    private val drawnPins = ArrayList<DrawnPin>(64)

    // Pre-allocated Paints (zero allocation in onDraw)
    private val bgPaint = Paint().apply {
        color = Color.rgb(18, 22, 32)
        style = Paint.Style.FILL
    }
    private val ugScrimPaint = Paint().apply {
        color = Color.argb(128, 8, 12, 22)
        style = Paint.Style.FILL
    }
    private val routeLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 86, 224, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val routeActiveSegPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 252, 211, 77)
        style = Paint.Style.STROKE
        strokeWidth = 4.2f
        strokeCap = Paint.Cap.ROUND
    }
    private val routeStopTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(14, 18, 26)
        textSize = 13f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 211, 188, 142)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(55, 211, 188, 142)
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
    }
    private val targetLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 252, 211, 77)
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
        pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
    }
    private val conePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(72, 110, 225, 255)
        style = Paint.Style.FILL
    }
    private val arrowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(95, 240, 255)
        style = Paint.Style.FILL
    }
    private val arrowStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(12, 22, 34)
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
    }
    private val pinFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val pinStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(16, 20, 28)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val selectedRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(252, 211, 77)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 235, 225, 195)
        textSize = 18f
        textAlign = Paint.Align.CENTER
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 185, 200, 220)
        textSize = 16f
        textAlign = Paint.Align.CENTER
    }

    private val srcRect = Rect()
    private val dstRect = RectF()
    private val clipPath = Path()
    private val arrowPath = Path()
    private val diamondPath = Path()

    fun zoomIn() {
        worldScalePx = (worldScalePx * 1.28f).coerceIn(0.20f, 1.80f)
        invalidate()
    }

    fun zoomOut() {
        worldScalePx = (worldScalePx / 1.28f).coerceIn(0.20f, 1.80f)
        invalidate()
    }

    fun visibleWorldRadius(): Double {
        val side = minOf(width, height).coerceAtLeast(220)
        return (side * 0.65) / worldScalePx.toDouble()
    }

    fun updateState(
        nextPose: PoseResult?,
        nextMeta: MapMeta?,
        nextPins: List<MapPin>,
        nextSelectedPinId: String?,
        nextUgOverlay: UndergroundOverlayMeta? = ugOverlayMeta,
        nextRoute: ActiveRoute? = activeRoute,
        nextRouteIdx: Int = activeRouteIdx,
    ) {
        pose = nextPose
        mapMeta = nextMeta
        pins = nextPins
        selectedPinId = nextSelectedPinId
        ugOverlayMeta = nextUgOverlay
        activeRoute = nextRoute
        activeRouteIdx = nextRouteIdx
        postInvalidateOnAnimation()
    }

    fun shutdown() {
        tileExecutor.shutdownNow()
        tileBitmapCache.evictAll()
        inflightTiles.clear()
        ugBitmapCache.evictAll()
        inflightUg.clear()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            val tx = event.x
            val ty = event.y
            var best: DrawnPin? = null
            var bestDist = 30f
            for (dp in drawnPins) {
                val d = hypot((dp.sx - tx).toDouble(), (dp.sy - ty).toDouble()).toFloat()
                if (d < bestDist) {
                    bestDist = d
                    best = dp
                }
            }
            if (best != null) {
                onPinTapped(best.pin)
                return true
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w * 0.5f
        val cy = h * 0.5f

        val save = canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(2f, 2f, w - 2f, h - 2f, 14f, 14f, Path.Direction.CW)
        canvas.clipPath(clipPath)
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val p = pose
        val meta = mapMeta
        if (p == null || !p.hasValidCoords || meta == null) {
            val msg = when {
                p == null -> "Waiting for Genshin minimap..."
                !p.relocatorReady -> "Warming up map index..."
                else -> "Locating player..."
            }
            canvas.drawText(msg, cx, cy, hintPaint)
            canvas.restoreToCount(save)
            canvas.drawRoundRect(2f, 2f, w - 2f, h - 2f, 14f, 14f, borderPaint)
            return
        }

        // 1. Draw HoYoLAB HD color tiles centered on player (p.x, p.y)
        drawMapTiles(canvas, meta, p.x, p.y, cx, cy, w, h)

        // 1b. Draw Underground Cave Map Overlay PNG when underground
        val ug = ugOverlayMeta
        if (ug != null && ug.hasOverlay && ug.mapId == meta.mapId && ug.floorId > 0) {
            drawUndergroundOverlay(canvas, ug, p.x, p.y, cx, cy, w, h)
        }

        // 1c. Draw Active Farming Route polyline + numbered stop circles
        val route = activeRoute
        if (route != null && route.stops.isNotEmpty() && route.mapId == meta.mapId) {
            drawRouteOverlay(canvas, route, activeRouteIdx, p.x, p.y, cx, cy, w, h)
        }

        // 2. Subtle range ring
        canvas.drawCircle(cx, cy, minOf(w, h) * 0.34f, ringPaint)

        // 3. Draw nearby pins + target vector
        drawnPins.clear()
        var selectedTarget: DrawnPin? = null
        for (pin in pins) {
            val collected = collectedStore.isCollected(pin.id)
            val sx = cx + ((pin.x - p.x) * worldScalePx).toFloat()
            val sy = cy + ((pin.y - p.y) * worldScalePx).toFloat()
            if (sx < -16f || sx > w + 16f || sy < -16f || sy > h + 16f) continue

            val drawn = DrawnPin(pin, sx, sy)
            drawnPins.add(drawn)
            if (pin.id == selectedPinId) {
                selectedTarget = drawn
            }

            drawPinMarker(canvas, pin, sx, sy, collected, pin.id == selectedPinId)
        }

        // Draw dashed vector from player to selected target pin (even if off-edge, clamp to edge)
        if (selectedTarget != null) {
            canvas.drawLine(cx, cy, selectedTarget.sx, selectedTarget.sy, targetLinePaint)
        } else if (selectedPinId != null) {
            val offEdge = pins.firstOrNull { it.id == selectedPinId }
                ?: activeRoute?.stops?.getOrNull(activeRouteIdx)?.let { st ->
                    MapPin(st.id, st.labelId, st.name, "route", st.x, st.y, 0.0, st.floorId, false)
                }
            if (offEdge != null) {
                val ang = atan2(offEdge.y - p.y, offEdge.x - p.x)
                val edgeR = minOf(w, h) * 0.44f
                val ex = cx + (cos(ang) * edgeR).toFloat()
                val ey = cy + (sin(ang) * edgeR).toFloat()
                canvas.drawLine(cx, cy, ex, ey, targetLinePaint)
            }
        }

        // 4. Draw Player FOV Cone + Arrow at center (cx, cy)
        drawPlayerMarker(canvas, cx, cy, p.heading)

        // 5. North badge
        canvas.drawText("N", cx, 20f, labelPaint)

        canvas.restoreToCount(save)
        canvas.drawRoundRect(2f, 2f, w - 2f, h - 2f, 14f, 14f, borderPaint)
    }

    private fun drawUndergroundOverlay(
        canvas: Canvas,
        ug: UndergroundOverlayMeta,
        worldX: Double,
        worldY: Double,
        cx: Float,
        cy: Float,
        w: Float,
        h: Float,
    ) {
        canvas.drawRect(0f, 0f, w, h, ugScrimPaint)
        val bmp = getOrRequestUgOverlay(ug.mapId, ug.groupId, ug.floorId) ?: return
        val left = cx + ((ug.lx - worldX) * worldScalePx).toFloat()
        val right = cx + ((ug.rx - worldX) * worldScalePx).toFloat()
        val top = cy + ((ug.ly - worldY) * worldScalePx).toFloat()
        val bottom = cy + ((ug.ry - worldY) * worldScalePx).toFloat()
        if (right < 0f || left > w || bottom < 0f || top > h) return
        srcRect.set(0, 0, bmp.width, bmp.height)
        dstRect.set(left, top, right, bottom)
        canvas.drawBitmap(bmp, srcRect, dstRect, tilePaint)
    }

    private fun getOrRequestUgOverlay(mapId: Int, groupId: Int, floorId: Int): Bitmap? {
        val key = "$mapId:$groupId:$floorId"
        ugBitmapCache.get(key)?.let { return it }
        if (inflightUg.add(key)) {
            tileExecutor.execute {
                try {
                    val bytes = NativeCvBridge.nativeGetUndergroundOverlayPng(mapId, groupId, floorId)
                    if (bytes != null && bytes.isNotEmpty()) {
                        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (decoded != null) {
                            ugBitmapCache.put(key, decoded)
                            postInvalidate()
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    inflightUg.remove(key)
                }
            }
        }
        return null
    }

    private fun drawRouteOverlay(
        canvas: Canvas,
        route: ActiveRoute,
        curIdx: Int,
        worldX: Double,
        worldY: Double,
        cx: Float,
        cy: Float,
        w: Float,
        h: Float,
    ) {
        val stops = route.stops
        if (stops.isEmpty()) return
        val startIdx = (curIdx - 2).coerceAtLeast(0)
        val endIdx = (curIdx + 14).coerceAtMost(stops.lastIndex)

        var prevSx = 0f
        var prevSy = 0f
        var hasPrev = false
        for (i in startIdx..endIdx) {
            val st = stops[i]
            val sx = cx + ((st.x - worldX) * worldScalePx).toFloat()
            val sy = cy + ((st.y - worldY) * worldScalePx).toFloat()
            if (hasPrev && st.sectionIdx == stops[i - 1].sectionIdx) {
                val segPaint = if (i == curIdx || i - 1 == curIdx) routeActiveSegPaint else routeLinePaint
                canvas.drawLine(prevSx, prevSy, sx, sy, segPaint)
            }
            prevSx = sx
            prevSy = sy
            hasPrev = true
        }

        for (i in startIdx..endIdx) {
            val st = stops[i]
            val sx = cx + ((st.x - worldX) * worldScalePx).toFloat()
            val sy = cy + ((st.y - worldY) * worldScalePx).toFloat()
            if (sx < -16f || sx > w + 16f || sy < -16f || sy > h + 16f) continue
            val isCur = i == curIdx
            val done = collectedStore.isCollected(st.id) || i < curIdx
            pinFillPaint.color = when {
                isCur -> Color.rgb(252, 211, 77)
                done -> Color.argb(110, 120, 225, 160)
                st.kind == "teleport" -> Color.rgb(96, 226, 255)
                else -> Color.rgb(245, 224, 175)
            }
            val r = if (isCur) 10.5f else 8.5f
            canvas.drawCircle(sx, sy, r, pinFillPaint)
            canvas.drawCircle(sx, sy, r, pinStrokePaint)
            if (isCur) {
                canvas.drawCircle(sx, sy, 14.5f, selectedRingPaint)
            }
            canvas.drawText((i + 1).toString(), sx, sy + 4.5f, routeStopTextPaint)
        }
    }

    private fun drawMapTiles(
        canvas: Canvas,
        meta: MapMeta,
        worldX: Double,
        worldY: Double,
        cx: Float,
        cy: Float,
        w: Float,
        h: Float,
    ) {
        // Choose HoYoLAB zoom level matching current display scale (0 = 1px/world, -1 = 0.5px/world, -2 = 0.25px/world)
        val desiredZoom = when {
            worldScalePx >= 0.72f -> 0
            worldScalePx >= 0.34f -> -1
            else -> -2
        }.coerceIn(meta.minZoom, meta.maxZoom)

        val zoomScale = 2.0.pow(desiredZoom)
        val tileWorldSize = 256.0 / zoomScale
        val tileScreenSize = (tileWorldSize * worldScalePx).toFloat()
        if (tileScreenSize <= 4f) return

        val halfWorldW = (w * 0.5) / worldScalePx
        val halfWorldH = (h * 0.5) / worldScalePx
        val wxMin = worldX - halfWorldW
        val wxMax = worldX + halfWorldW
        val wyMin = worldY - halfWorldH
        val wyMax = worldY + halfWorldH

        val tx0 = floor((wxMin + meta.originX) * zoomScale / 256.0).toInt().coerceAtLeast(0)
        val tx1 = floor((wxMax + meta.originX) * zoomScale / 256.0).toInt().coerceAtLeast(tx0)
        val ty0 = floor((wyMin + meta.originY) * zoomScale / 256.0).toInt().coerceAtLeast(0)
        val ty1 = floor((wyMax + meta.originY) * zoomScale / 256.0).toInt().coerceAtLeast(ty0)

        for (ty in ty0..ty1) {
            for (tx in tx0..tx1) {
                val tileOriginWorldX = (tx * 256.0) / zoomScale - meta.originX
                val tileOriginWorldY = (ty * 256.0) / zoomScale - meta.originY
                val left = cx + ((tileOriginWorldX - worldX) * worldScalePx).toFloat()
                val top = cy + ((tileOriginWorldY - worldY) * worldScalePx).toFloat()
                dstRect.set(left, top, left + tileScreenSize + 0.5f, top + tileScreenSize + 0.5f)

                val bmp = getOrRequestTile(meta.mapId, desiredZoom, tx, ty)
                if (bmp != null) {
                    srcRect.set(0, 0, bmp.width, bmp.height)
                    canvas.drawBitmap(bmp, srcRect, dstRect, tilePaint)
                } else {
                    // Try coarser parent tile while HD tile streams in
                    drawParentFallbackTile(canvas, meta, desiredZoom, tx, ty, dstRect)
                }
            }
        }
    }

    private fun drawParentFallbackTile(
        canvas: Canvas,
        meta: MapMeta,
        zoom: Int,
        tx: Int,
        ty: Int,
        dst: RectF,
    ) {
        val parentZ = zoom - 1
        if (parentZ < meta.minZoom) return
        val ptx = Math.floorDiv(tx, 2)
        val pty = Math.floorDiv(ty, 2)
        val pBmp = getOrRequestTile(meta.mapId, parentZ, ptx, pty) ?: return
        val halfW = pBmp.width / 2
        val halfH = pBmp.height / 2
        val subX = if ((tx and 1) == 0) 0 else halfW
        val subY = if ((ty and 1) == 0) 0 else halfH
        srcRect.set(subX, subY, subX + halfW, subY + halfH)
        canvas.drawBitmap(pBmp, srcRect, dst, tilePaint)
    }

    private fun getOrRequestTile(mapId: Int, zoom: Int, tx: Int, ty: Int): Bitmap? {
        val key = "$mapId:$zoom:$tx:$ty"
        tileBitmapCache.get(key)?.let { return it }

        if (inflightTiles.add(key)) {
            tileExecutor.execute {
                try {
                    val bytes = NativeCvBridge.nativeGetColorTile(mapId, zoom, tx, ty)
                    if (bytes != null && bytes.isNotEmpty()) {
                        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (decoded != null) {
                            tileBitmapCache.put(key, decoded)
                            postInvalidate()
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    inflightTiles.remove(key)
                }
            }
        }
        return null
    }

    private fun drawPinMarker(
        canvas: Canvas,
        pin: MapPin,
        sx: Float,
        sy: Float,
        collected: Boolean,
        isSelected: Boolean,
    ) {
        val alpha = if (collected) 85 else 245
        val baseColor = when (pin.category) {
            "oculus" -> Color.argb(alpha, 255, 224, 92)
            "chest" -> Color.argb(alpha, 255, 162, 74)
            "puzzle" -> Color.argb(alpha, 198, 146, 255)
            "waypoint" -> Color.argb(alpha, 96, 226, 255)
            else -> Color.argb(alpha, 210, 220, 232)
        }
        pinFillPaint.color = baseColor

        if (pin.category == "oculus" || pin.isWaypoint) {
            val r = if (isSelected) 9f else 7f
            diamondPath.reset()
            diamondPath.moveTo(sx, sy - r)
            diamondPath.lineTo(sx + r * 0.8f, sy)
            diamondPath.lineTo(sx, sy + r)
            diamondPath.lineTo(sx - r * 0.8f, sy)
            diamondPath.close()
            canvas.drawPath(diamondPath, pinFillPaint)
            canvas.drawPath(diamondPath, pinStrokePaint)
        } else {
            val r = if (isSelected) 7.5f else 5.5f
            canvas.drawCircle(sx, sy, r, pinFillPaint)
            canvas.drawCircle(sx, sy, r, pinStrokePaint)
        }

        if (isSelected) {
            canvas.drawCircle(sx, sy, 12.5f, selectedRingPaint)
        }
    }

    private fun drawPlayerMarker(canvas: Canvas, cx: Float, cy: Float, headingDeg: Double) {
        val hdg = if (headingDeg.isNaN()) 0.0 else headingDeg
        canvas.save()
        canvas.translate(cx, cy)
        // Genshin heading: 0° = North (up), 90° = East (right)
        canvas.rotate(hdg.toFloat())

        // Camera FOV cone pointing up (-Y)
        val coneRect = RectF(-34f, -34f, 34f, 34f)
        canvas.drawArc(coneRect, -120f, 60f, true, conePaint)

        // Crisp cyan player arrow pointing up (-Y)
        arrowPath.reset()
        arrowPath.moveTo(0f, -12f)
        arrowPath.lineTo(8.5f, 8f)
        arrowPath.lineTo(0f, 3.5f)
        arrowPath.lineTo(-8.5f, 8f)
        arrowPath.close()
        canvas.drawPath(arrowPath, arrowFillPaint)
        canvas.drawPath(arrowPath, arrowStrokePaint)
        canvas.restore()
    }
}
