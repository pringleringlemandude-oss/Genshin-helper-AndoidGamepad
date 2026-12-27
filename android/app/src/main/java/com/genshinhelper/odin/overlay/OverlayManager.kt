package com.genshinhelper.odin.overlay

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.genshinhelper.odin.capture.CaptureState
import com.genshinhelper.odin.cloud.HoYoLabCloudSync
import com.genshinhelper.odin.cv.MapMeta
import com.genshinhelper.odin.cv.MapPin
import com.genshinhelper.odin.cv.NativeCvBridge
import com.genshinhelper.odin.cv.PinGuideInfo
import com.genshinhelper.odin.cv.PoseResult
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2

/**
 * Manages three lightweight, independent floating overlay windows for AYN Odin 2 Pro:
 * 1. Tiny right-edge Toggle Pill (`● HIDE` / `● MAP`) to collapse/expand both overlays at once
 * 2. **Small Map** window — independently draggable & drag-to-resize (`⤡` corner grip)
 * 3. **Mini Guide** window — independently draggable & drag-to-resize (`⤡` corner grip) so you can
 *    stretch it large across the top-right screen area or shrink it down as compact as you like.
 *
 * Key guarantees:
 * - Always uses `TYPE_APPLICATION_OVERLAY` + `FLAG_NOT_FOCUSABLE` so Odin 2 physical controller input
 *   passes straight through to Genshin Impact.
 * - Tight self-capture avoidance: clamps ONLY outside the actual top-left minimap crop box + 16 px
 *   margin (`[cropX-16 .. cropX+cropSize+16, cropY-16 .. cropY+cropSize+16]`).
 * - Supports instant Odin 2 M1 (`markCurrentPinFromHotkey`) & M2 (`nextPinFromHotkey`) actions.
 */
class OverlayManager(private val context: Context) {

    private val wm: WindowManager = context.getSystemService(WindowManager::class.java)
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val collectedStore = CollectedPinsStore(context)
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OverlayDataWorker").apply { isDaemon = true }
    }

    // Window 1: Edge toggle handle
    private var handleView: TextView? = null
    private var handleParams: WindowManager.LayoutParams? = null

    // Window 2: Independent Small Map overlay
    private var mapRoot: LinearLayout? = null
    private var mapParams: WindowManager.LayoutParams? = null
    private var smallMapView: SmallMapView? = null
    private var mapHeaderText: TextView? = null
    private var filterButton: Button? = null
    private var mapWidthPx: Int = prefs.getInt(KEY_MAP_W, DEFAULT_MAP_W).coerceIn(MIN_MAP_W, MAX_MAP_W)
    private var mapHeightPx: Int = prefs.getInt(KEY_MAP_H, DEFAULT_MAP_H).coerceIn(MIN_MAP_H, MAX_MAP_H)

    // Window 3: Independent resizable Mini Guide overlay
    private var guideRoot: LinearLayout? = null
    private var guideParams: WindowManager.LayoutParams? = null
    private var guideHeaderText: TextView? = null
    private var guideCollapseBtn: Button? = null
    private var guideBody: LinearLayout? = null
    private var guideNotesText: TextView? = null
    private var guideImageView: ImageView? = null
    private var guideDoneBtn: Button? = null
    private var guideWidthPx: Int = prefs.getInt(KEY_GUIDE_W, DEFAULT_GUIDE_W).coerceIn(MIN_GUIDE_W, MAX_GUIDE_W)
    private var guideBodyHeightPx: Int = prefs.getInt(KEY_GUIDE_BODY_H, DEFAULT_GUIDE_BODY_H).coerceIn(MIN_GUIDE_BODY_H, MAX_GUIDE_BODY_H)

    // Live state
    private var overlaysVisible: Boolean = true
    private var autoHiddenForCutscene: Boolean = false
    private var manualOverrideAutoHide: Boolean = false
    private var gateRejectStreak: Int = 0
    private var guideBodyExpanded: Boolean = true
    private var latestPose: PoseResult? = null
    private var cachedMapId: Int = -1
    private var cachedMapMeta: MapMeta? = null
    private var nearbyPins: List<MapPin> = emptyList()
    private var selectedPin: MapPin? = null
    private var lastMarkedPin: MapPin? = null
    private var lastLoadedGuidePinId: String? = null
    private var lastPinQueryMs: Long = 0L
    private var flashUntilMs: Long = 0L
    private var flashBanner: String? = null

    private fun screenSize(): Pair<Int, Int> {
        val bounds = wm.maximumWindowMetrics.bounds
        return maxOf(bounds.width(), bounds.height()) to minOf(bounds.width(), bounds.height())
    }

    fun syncVisibility() {
        val cfg = CaptureState.config.get()
        val canDraw = Settings.canDrawOverlays(context)
        val shouldAttach = CaptureState.isRunning.get() &&
            canDraw &&
            (cfg.showSmallMap || cfg.showMiniGuide)

        if (!shouldAttach) {
            detachAll()
            return
        }

        if (handleView == null) attachHandle()
        if (cfg.showSmallMap && mapRoot == null) attachSmallMapWindow()
        if (!cfg.showSmallMap && mapRoot != null) detachSmallMapWindow()
        if (cfg.showMiniGuide && guideRoot == null) attachMiniGuideWindow()
        if (!cfg.showMiniGuide && guideRoot != null) detachMiniGuideWindow()

        if (!cfg.autoHideInCutscenes) {
            autoHiddenForCutscene = false
            gateRejectStreak = 0
        }
        applyWindowVisibilities()
        updateHandleLabel()
    }

    private fun applyWindowVisibilities() {
        val cfg = CaptureState.config.get()
        val effectiveVisible = overlaysVisible && (!autoHiddenForCutscene || manualOverrideAutoHide)
        mapRoot?.visibility = if (effectiveVisible && cfg.showSmallMap) View.VISIBLE else View.GONE
        guideRoot?.visibility = if (effectiveVisible && cfg.showMiniGuide) View.VISIBLE else View.GONE
    }

    /** Triggered by Odin 2 Left Back Button (M1) or upstream chord `R3 + X`. */
    fun markCurrentPinFromHotkey() {
        val cur = selectedPin
        if (cur == null) {
            flashGuideBanner("No nearby pin to mark")
            return
        }
        lastMarkedPin = cur
        markPinAndSyncCloud(cur, isDelete = false, advanceAfterMark = true)
    }

    /** Triggered by upstream chord `R3 + B`. Undoes the most recently marked pin & syncs to HoYoLAB Cloud. */
    fun undoLastMarkFromHotkey() {
        val target = lastMarkedPin ?: selectedPin
        if (target == null || !collectedStore.isCollected(target.id)) {
            flashGuideBanner("Nothing to undo")
            return
        }
        selectPin(target, forceExpandGuide = false)
        markPinAndSyncCloud(target, isDelete = true, advanceAfterMark = false)
        lastMarkedPin = null
    }

    /** Triggered by upstream chord `R3 + Y`. Collapses or expands the Mini Guide body. */
    fun toggleGuideFromHotkey() {
        guideBodyExpanded = !guideBodyExpanded
        guideBody?.visibility = if (guideBodyExpanded) View.VISIBLE else View.GONE
        guideCollapseBtn?.text = if (guideBodyExpanded) "▾" else "▸"
    }

    /** Triggered by upstream chord `L3 + RB`. Toggles Small Map visibility. */
    fun toggleSmallMapFromHotkey() {
        val root = mapRoot ?: return
        val nextVisible = root.visibility != View.VISIBLE
        root.visibility = if (nextVisible) View.VISIBLE else View.GONE
        flashGuideBanner(if (nextVisible) "Small Map: ON" else "Small Map: OFF")
    }

    /** Triggered by upstream chord `L3 + LB`. Toggles both overlays on/off. */
    fun toggleOverlaysFromHotkey() {
        if (autoHiddenForCutscene && !manualOverrideAutoHide) {
            manualOverrideAutoHide = true
            overlaysVisible = true
        } else {
            overlaysVisible = !overlaysVisible
            if (!overlaysVisible) manualOverrideAutoHide = false
        }
        applyWindowVisibilities()
        updateHandleLabel()
    }

    /** Reloads collected pin IDs after a HoYoLAB Cloud pull completes. */
    fun reloadCollectedFromStore() {
        collectedStore.reloadFromDisk()
        ensureValidSelection()
        redrawSmallMap()
        refreshGuideHeaderOnly()
    }

    private fun markPinAndSyncCloud(pin: MapPin, isDelete: Boolean, advanceAfterMark: Boolean) {
        if (isDelete) {
            collectedStore.unmark(pin.id)
        } else {
            collectedStore.markCollected(pin.id)
            if (advanceAfterMark) {
                selectNextUncollectedPin()
            }
        }
        redrawSmallMap()
        refreshGuideHeaderOnly()

        val mapId = latestPose?.mapId ?: 2
        val verb = if (isDelete) "Undo" else "✓ Marked"
        if (!HoYoLabCloudSync.isSignedIn(context)) {
            flashGuideBanner("$verb (local): ${pin.name}")
            return
        }

        flashGuideBanner("$verb ☁ syncing...")
        HoYoLabCloudSync.pushMarkPinAsync(context, mapId, pin.id, isDelete) { res ->
            mainHandler.post {
                if (res.ok) {
                    flashGuideBanner("$verb ☁: ${pin.name}")
                } else if (!res.loggedIn) {
                    flashGuideBanner("$verb (local — re-sign HoYoLAB)")
                } else {
                    flashGuideBanner("$verb (local — offline)")
                }
            }
        }
    }

    /** Triggered by Odin 2 Right Back Button (M2). Advances to next nearby uncollected pin! */
    fun nextPinFromHotkey() {
        if (nearbyPins.isEmpty()) {
            flashGuideBanner("M2: No nearby pins")
            return
        }
        selectNextUncollectedPin()
        val cur = selectedPin
        flashGuideBanner("› Next: ${cur?.name ?: "Pin"}")
    }

    private fun flashGuideBanner(msg: String) {
        flashBanner = msg
        flashUntilMs = System.currentTimeMillis() + 1_100L
        guideHeaderText?.text = msg
        guideHeaderText?.setTextColor(Color.rgb(130, 250, 165))
        mainHandler.postDelayed({
            if (System.currentTimeMillis() >= flashUntilMs) {
                flashBanner = null
                guideHeaderText?.setTextColor(Color.rgb(252, 211, 77))
                refreshGuideHeaderOnly()
            }
        }, 1_150L)
    }

    fun updatePose(pose: PoseResult) {
        latestPose = pose
        val mapId = pose.mapId ?: 2

        // Mirror upstream `gh-app/src/tracking_loop.rs` lines 1993-2011:
        // Hide Small Map & Mini Guide after 3 consecutive frames without a valid minimap
        // (cutscenes, dialogue, loading screens, menus, full-screen map, or leaving the game).
        val cfg = CaptureState.config.get()
        if (cfg.autoHideInCutscenes) {
            val isGatePaused = pose.matchMethod in GATE_PAUSED_METHODS ||
                pose.reason in GATE_PAUSED_REASONS
            if (isGatePaused) {
                gateRejectStreak++
                if (gateRejectStreak >= CUTSCENE_HIDE_STREAK && !autoHiddenForCutscene) {
                    autoHiddenForCutscene = true
                    mainHandler.post {
                        applyWindowVisibilities()
                        updateHandleLabel()
                    }
                }
            } else {
                gateRejectStreak = 0
                if (autoHiddenForCutscene || manualOverrideAutoHide) {
                    autoHiddenForCutscene = false
                    manualOverrideAutoHide = false
                    mainHandler.post {
                        applyWindowVisibilities()
                        updateHandleLabel()
                    }
                }
            }
        }

        if (mapId != cachedMapId || cachedMapMeta == null) {
            cachedMapId = mapId
            ioExecutor.execute {
                val meta = NativeCvBridge.getMapMeta(mapId)
                cachedMapMeta = meta
                if (HoYoLabCloudSync.isSignedIn(context)) {
                    val pull = HoYoLabCloudSync.pullMarkedPins(context, listOf(mapId))
                    if (pull.ok) {
                        collectedStore.mergeAll(pull.markedPinIds)
                    }
                }
                mainHandler.post {
                    ensureValidSelection()
                    redrawSmallMap()
                    refreshGuideHeaderOnly()
                }
            }
        }

        val nowMs = System.currentTimeMillis()
        if (pose.hasValidCoords && (nowMs - lastPinQueryMs) >= 450L) {
            lastPinQueryMs = nowMs
            val filterKey = PinFilterStore.activeRustFilter(context)
            val radius = ((smallMapView?.visibleWorldRadius() ?: 340.0) * 1.45).coerceIn(180.0, 900.0)
            ioExecutor.execute {
                val pins = NativeCvBridge.queryNearbyPins(
                    mapId = mapId,
                    worldX = pose.x,
                    worldY = pose.y,
                    radiusWorld = radius,
                    categoryFilter = filterKey,
                    limit = 90,
                )
                mainHandler.post {
                    nearbyPins = pins
                    ensureValidSelection()
                    redrawSmallMap()
                    refreshGuideHeaderOnly()
                }
            }
        } else {
            mainHandler.post {
                redrawSmallMap()
                refreshGuideHeaderOnly()
                updateHandleLabel()
            }
        }
    }

    fun refreshAfterPinSync() {
        filterButton?.text = PinFilterStore.activeShortLabel(context)
        lastPinQueryMs = 0L
        latestPose?.let { updatePose(it) }
    }

    fun clearCollectedPins() {
        collectedStore.clearAll()
        redrawSmallMap()
        refreshGuideHeaderOnly()
    }

    fun detachAll() {
        handleView?.let { safeRemoveView(it) }
        handleView = null
        handleParams = null
        detachSmallMapWindow()
        detachMiniGuideWindow()
    }

    private fun detachSmallMapWindow() {
        smallMapView?.shutdown()
        smallMapView = null
        mapRoot?.let { safeRemoveView(it) }
        mapRoot = null
        mapParams = null
        mapHeaderText = null
        filterButton = null
    }

    private fun detachMiniGuideWindow() {
        guideRoot?.let { safeRemoveView(it) }
        guideRoot = null
        guideParams = null
        guideHeaderText = null
        guideCollapseBtn = null
        guideBody = null
        guideNotesText = null
        guideImageView = null
        guideDoneBtn = null
    }

    private fun safeRemoveView(v: View) {
        try {
            wm.removeView(v)
        } catch (_: Throwable) {
        }
    }

    /**
     * Clamps a window of size `(winW, winH)` inside screen bounds AND strictly outside the
     * top-left minimap CV crop rectangle (+16 px margin).
     */
    private fun clampOutsideMinimapBox(
        rawX: Int,
        rawY: Int,
        winW: Int,
        winH: Int,
    ): Pair<Int, Int> {
        val (sw, sh) = screenSize()
        val cfg = CaptureState.config.get().clamped(sw, sh)
        val x = rawX.coerceIn(4, (sw - winW - 4).coerceAtLeast(4))
        val y = rawY.coerceIn(4, (sh - winH - 4).coerceAtLeast(4))

        val margin = 16
        val forbidLeft = (cfg.cropX - margin).coerceAtLeast(0)
        val forbidTop = (cfg.cropY - margin).coerceAtLeast(0)
        val forbidRight = cfg.cropX + cfg.cropSize + margin
        val forbidBottom = cfg.cropY + cfg.cropSize + margin

        val overlapsX = x < forbidRight && (x + winW) > forbidLeft
        val overlapsY = y < forbidBottom && (y + winH) > forbidTop
        if (!overlapsX || !overlapsY) {
            return x to y
        }

        val pushRightX = forbidRight.coerceAtMost((sw - winW - 4).coerceAtLeast(4))
        val pushDownY = forbidBottom.coerceAtMost((sh - winH - 4).coerceAtLeast(4))
        return if (abs(pushRightX - x) <= abs(pushDownY - y)) {
            pushRightX to y
        } else {
            x to pushDownY
        }
    }

    private fun attachHandle() {
        val pill = TextView(context).apply {
            text = "● HIDE"
            textSize = 10f
            setTextColor(Color.rgb(245, 224, 175))
            gravity = Gravity.CENTER
            setPadding(10, 7, 10, 7)
            background = makeRoundedBg(Color.argb(220, 22, 27, 38), Color.argb(195, 211, 188, 142), 18f)
        }

        val (_, sh) = screenSize()
        val savedY = prefs.getInt(KEY_HANDLE_Y, 108).coerceIn(24, sh - 80)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.END or Gravity.TOP
            x = 8
            y = savedY
        }

        var startY = 0
        var touchStartY = 0f
        var dragged = false
        pill.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startY = params.y
                    touchStartY = event.rawY
                    dragged = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dy = (event.rawY - touchStartY).toInt()
                    if (abs(dy) > 8) dragged = true
                    params.y = (startY + dy).coerceIn(24, sh - 80)
                    try {
                        wm.updateViewLayout(pill, params)
                    } catch (_: Throwable) {
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (dragged) {
                        prefs.edit().putInt(KEY_HANDLE_Y, params.y).apply()
                    } else {
                        toggleOverlaysFromHotkey()
                    }
                    true
                }

                else -> false
            }
        }

        try {
            wm.addView(pill, params)
            handleView = pill
            handleParams = params
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to add toggle handle: ${t.message}")
        }
    }

    private fun attachSmallMapWindow() {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = makeRoundedBg(Color.argb(232, 18, 22, 32), Color.argb(185, 211, 188, 142), 12f)
            setPadding(6, 5, 6, 4)
        }

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(2, 0, 2, 4)
        }

        val headerTv = TextView(context).apply {
            text = "Map"
            textSize = 10f
            setTextColor(Color.rgb(245, 224, 175))
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val filterBtn = makeMiniBtn(PinFilterStore.activeShortLabel(context)) {
            PinFilterStore.cycleNextMode(context)
            filterButton?.text = PinFilterStore.activeShortLabel(context)
            lastPinQueryMs = 0L
            latestPose?.let { updatePose(it) }
        }
        filterBtn.setOnLongClickListener {
            val intent = android.content.Intent(context, com.genshinhelper.odin.ui.PinPickerActivity::class.java).apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(com.genshinhelper.odin.ui.PinPickerActivity.EXTRA_MAP_ID, latestPose?.mapId ?: 2)
            }
            context.startActivity(intent)
            true
        }
        val zoomOutBtn = makeMiniBtn("-") { smallMapView?.zoomOut() }
        val zoomInBtn = makeMiniBtn("+") { smallMapView?.zoomIn() }

        topBar.addView(headerTv)
        topBar.addView(filterBtn)
        topBar.addView(zoomOutBtn)
        topBar.addView(zoomInBtn)
        card.addView(topBar)

        val mapView = SmallMapView(context, collectedStore) { tappedPin ->
            selectPin(tappedPin, forceExpandGuide = true)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                mapHeightPx,
            )
        }
        card.addView(mapView)

        // Slim bottom bar with drag-to-resize grip (⤡) on the bottom-right corner
        val bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(2, 2, 0, 0)
        }
        val resizeHint = TextView(context).apply {
            text = "⤡"
            textSize = 13f
            setTextColor(Color.rgb(211, 188, 142))
            gravity = Gravity.CENTER
            setPadding(12, 0, 4, 0)
        }
        bottomBar.addView(resizeHint)
        card.addView(bottomBar)

        val (sw, _) = screenSize()
        val defaultX = sw - mapWidthPx - 68
        val defaultY = 152
        val rawX = prefs.getInt(KEY_MAP_X, defaultX)
        val rawY = prefs.getInt(KEY_MAP_Y, defaultY)
        val (safeX, safeY) = clampOutsideMinimapBox(rawX, rawY, mapWidthPx, mapHeightPx + 54)

        val params = WindowManager.LayoutParams(
            mapWidthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = safeX
            y = safeY
        }

        attachWindowDrag(headerTv, card, params, KEY_MAP_X, KEY_MAP_Y)

        // Smooth drag-to-resize on the Small Map bottom-right corner
        var downX = 0f
        var downY = 0f
        var startW = mapWidthPx
        var startH = mapHeightPx
        resizeHint.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startW = mapWidthPx
                    startH = mapHeightPx
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val newW = (startW + (event.rawX - downX).toInt()).coerceIn(MIN_MAP_W, MAX_MAP_W)
                    val newH = (startH + (event.rawY - downY).toInt()).coerceIn(MIN_MAP_H, MAX_MAP_H)
                    mapWidthPx = newW
                    mapHeightPx = newH
                    params.width = newW
                    mapView.layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        newH,
                    )
                    val (sx, sy) = clampOutsideMinimapBox(params.x, params.y, newW, newH + 54)
                    params.x = sx
                    params.y = sy
                    try {
                        wm.updateViewLayout(card, params)
                    } catch (_: Throwable) {
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    prefs.edit()
                        .putInt(KEY_MAP_W, mapWidthPx)
                        .putInt(KEY_MAP_H, mapHeightPx)
                        .putInt(KEY_MAP_X, params.x)
                        .putInt(KEY_MAP_Y, params.y)
                        .apply()
                    true
                }

                else -> false
            }
        }

        try {
            wm.addView(card, params)
            mapRoot = card
            mapParams = params
            smallMapView = mapView
            mapHeaderText = headerTv
            filterButton = filterBtn
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to attach Small Map window: ${t.message}")
        }
    }

    private fun attachMiniGuideWindow() {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = makeRoundedBg(Color.argb(236, 20, 24, 34), Color.argb(190, 211, 188, 142), 12f)
            setPadding(8, 5, 8, 5)
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val guideTitle = TextView(context).apply {
            text = "Guide · Drag header / resize ⤡"
            textSize = 11f
            setTextColor(Color.rgb(252, 211, 77))
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val collapseBtn = makeMiniBtn(if (guideBodyExpanded) "▾" else "▸") {
            guideBodyExpanded = !guideBodyExpanded
            guideBody?.visibility = if (guideBodyExpanded) View.VISIBLE else View.GONE
            guideCollapseBtn?.text = if (guideBodyExpanded) "▾" else "▸"
        }
        headerRow.addView(guideTitle)
        headerRow.addView(collapseBtn)
        card.addView(headerRow)

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 4, 0, 0)
            visibility = if (guideBodyExpanded) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                guideBodyHeightPx,
            )
        }

        // Scrollable notes + image share the resizable body height cleanly
        val contentScroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        val contentInner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val notesTv = TextView(context).apply {
            text = "Tap a pin on Small Map, or press M1 (Mark Done) / M2 (Next Pin)."
            textSize = 11f
            setTextColor(Color.rgb(225, 232, 245))
        }
        val imgView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = 6
            }
        }
        contentInner.addView(notesTv)
        contentInner.addView(imgView)
        contentScroll.addView(contentInner)
        body.addView(contentScroll)

        // Bottom action bar: Done / Next + drag-to-resize corner grip (⤡)
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 5, 0, 0)
        }
        val spacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        val doneBtn = makeMiniBtn("✓ Done") {
            val cur = selectedPin ?: return@makeMiniBtn
            val unmark = collectedStore.isCollected(cur.id)
            if (!unmark) lastMarkedPin = cur
            markPinAndSyncCloud(cur, isDelete = unmark, advanceAfterMark = !unmark)
        }
        val nextBtn = makeMiniBtn("Next ›") {
            selectNextUncollectedPin()
        }
        val resizeGrip = TextView(context).apply {
            text = "⤡"
            textSize = 15f
            setTextColor(Color.rgb(252, 211, 77))
            gravity = Gravity.CENTER
            setPadding(12, 2, 4, 0)
        }
        btnRow.addView(doneBtn)
        btnRow.addView(nextBtn)
        btnRow.addView(spacer)
        btnRow.addView(resizeGrip)
        body.addView(btnRow)
        card.addView(body)

        val (sw, _) = screenSize()
        // Default: top-right area (user noted top-right is open and great for a larger guide!).
        val defaultX = sw - guideWidthPx - 70
        val defaultY = 24
        val rawX = prefs.getInt(KEY_GUIDE_X, defaultX)
        val rawY = prefs.getInt(KEY_GUIDE_Y, defaultY)
        val (safeX, safeY) = clampOutsideMinimapBox(rawX, rawY, guideWidthPx, guideBodyHeightPx + 42)

        val params = WindowManager.LayoutParams(
            guideWidthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = safeX
            y = safeY
        }

        attachWindowDrag(guideTitle, card, params, KEY_GUIDE_X, KEY_GUIDE_Y)

        // Smooth drag-to-resize on the Mini Guide bottom-right corner (⤡)
        var downX = 0f
        var downY = 0f
        var startW = guideWidthPx
        var startBodyH = guideBodyHeightPx
        resizeGrip.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startW = guideWidthPx
                    startBodyH = guideBodyHeightPx
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val newW = (startW + (event.rawX - downX).toInt()).coerceIn(MIN_GUIDE_W, MAX_GUIDE_W)
                    val newH = (startBodyH + (event.rawY - downY).toInt()).coerceIn(MIN_GUIDE_BODY_H, MAX_GUIDE_BODY_H)
                    guideWidthPx = newW
                    guideBodyHeightPx = newH
                    params.width = newW
                    body.layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        newH,
                    )
                    val (sx, sy) = clampOutsideMinimapBox(params.x, params.y, newW, newH + 42)
                    params.x = sx
                    params.y = sy
                    try {
                        wm.updateViewLayout(card, params)
                    } catch (_: Throwable) {
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    prefs.edit()
                        .putInt(KEY_GUIDE_W, guideWidthPx)
                        .putInt(KEY_GUIDE_BODY_H, guideBodyHeightPx)
                        .putInt(KEY_GUIDE_X, params.x)
                        .putInt(KEY_GUIDE_Y, params.y)
                        .apply()
                    true
                }

                else -> false
            }
        }

        try {
            wm.addView(card, params)
            guideRoot = card
            guideParams = params
            guideHeaderText = guideTitle
            guideCollapseBtn = collapseBtn
            guideBody = body
            guideNotesText = notesTv
            guideImageView = imgView
            guideDoneBtn = doneBtn
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to attach Mini Guide window: ${t.message}")
        }
    }

    private fun attachWindowDrag(
        dragHandle: View,
        windowRoot: View,
        params: WindowManager.LayoutParams,
        prefKeyX: String,
        prefKeyY: String,
    ) {
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        dragHandle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val nx = startX + (event.rawX - downRawX).toInt()
                    val ny = startY + (event.rawY - downRawY).toInt()
                    val winW = if (windowRoot.width > 0) windowRoot.width else params.width.coerceAtLeast(160)
                    val winH = if (windowRoot.height > 0) windowRoot.height else 160
                    val (safeX, safeY) = clampOutsideMinimapBox(nx, ny, winW, winH)
                    params.x = safeX
                    params.y = safeY
                    try {
                        wm.updateViewLayout(windowRoot, params)
                    } catch (_: Throwable) {
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    prefs.edit()
                        .putInt(prefKeyX, params.x)
                        .putInt(prefKeyY, params.y)
                        .apply()
                    true
                }

                else -> false
            }
        }
    }

    private fun ensureValidSelection() {
        val current = selectedPin
        if (current != null && nearbyPins.any { it.id == current.id && !collectedStore.isCollected(it.id) }) {
            selectedPin = nearbyPins.first { it.id == current.id }
            return
        }
        val firstUncollected = nearbyPins.firstOrNull { !collectedStore.isCollected(it.id) }
            ?: nearbyPins.firstOrNull()
        if (firstUncollected != null && firstUncollected.id != selectedPin?.id) {
            selectPin(firstUncollected, forceExpandGuide = false)
        }
    }

    private fun selectNextUncollectedPin() {
        val candidates = nearbyPins.filter { !collectedStore.isCollected(it.id) }
        if (candidates.isEmpty()) return
        val idx = candidates.indexOfFirst { it.id == selectedPin?.id }
        val next = candidates[(idx + 1) % candidates.size]
        selectPin(next, forceExpandGuide = false)
    }

    private fun selectPin(pin: MapPin, forceExpandGuide: Boolean) {
        selectedPin = pin
        if (forceExpandGuide && !guideBodyExpanded) {
            guideBodyExpanded = true
            guideBody?.visibility = View.VISIBLE
            guideCollapseBtn?.text = "▾"
        }
        redrawSmallMap()
        refreshGuideHeaderOnly()

        if (pin.id == lastLoadedGuidePinId) return
        lastLoadedGuidePinId = pin.id

        guideNotesText?.text = "Loading HoYoLAB guide..."
        guideImageView?.visibility = View.GONE

        val mapId = latestPose?.mapId ?: 2
        ioExecutor.execute {
            val info: PinGuideInfo? = NativeCvBridge.fetchPinGuide(pin.id, mapId)
            val imgBytes = if (info?.hasImage == true) {
                NativeCvBridge.nativeGetPinGuideImage(pin.id)
            } else {
                null
            }
            val bmp = if (imgBytes != null && imgBytes.isNotEmpty()) {
                BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.size)
            } else {
                null
            }

            mainHandler.post {
                if (selectedPin?.id != pin.id) return@post
                val desc = info?.description?.trim().orEmpty()
                guideNotesText?.text = when {
                    desc.isNotEmpty() -> desc
                    pin.isWaypoint -> "Teleport Waypoint / Landmark (${pin.name})."
                    else -> "No official HoYoLAB text note for this pin."
                }
                if (bmp != null) {
                    guideImageView?.setImageBitmap(bmp)
                    guideImageView?.visibility = View.VISIBLE
                } else {
                    guideImageView?.visibility = View.GONE
                }
            }
        }
    }

    private fun redrawSmallMap() {
        val p = latestPose
        smallMapView?.updateState(p, cachedMapMeta, nearbyPins, selectedPin?.id)
        val floor = p?.floorName ?: "G"
        val confStr = if (p != null && p.hasValidCoords) {
            String.format("%.0f%%", p.confidence * 100.0)
        } else {
            "..."
        }
        mapHeaderText?.text = "$floor · $confStr"
    }

    private fun refreshGuideHeaderOnly() {
        if (flashBanner != null && System.currentTimeMillis() < flashUntilMs) {
            return
        }
        val pin = selectedPin
        val p = latestPose
        if (pin == null) {
            guideHeaderText?.text = "Guide · Walk near pins"
            guideDoneBtn?.isEnabled = false
            return
        }
        val distText = if (p != null && p.hasValidCoords) {
            val dx = pin.x - p.x
            val dy = pin.y - p.y
            val dist = kotlin.math.hypot(dx, dy)
            val compass = bearingToCompass(dx, dy)
            String.format("%.0fm %s", dist, compass)
        } else {
            String.format("%.0fm", pin.dist)
        }
        val isDone = collectedStore.isCollected(pin.id)
        guideHeaderText?.text = "${pin.name} · $distText"
        guideDoneBtn?.isEnabled = true
        guideDoneBtn?.text = if (isDone) "Undo" else "✓ Done"
    }

    private fun updateHandleLabel() {
        val p = latestPose
        val shown = overlaysVisible && (!autoHiddenForCutscene || manualOverrideAutoHide)
        val dot = if (p != null && p.hasValidCoords && !autoHiddenForCutscene) "●" else "○"
        handleView?.text = when {
            autoHiddenForCutscene && !manualOverrideAutoHide -> "○ AUTO"
            shown -> "$dot HIDE"
            else -> "$dot MAP"
        }
        handleView?.setTextColor(
            when {
                autoHiddenForCutscene && !manualOverrideAutoHide -> Color.argb(175, 190, 200, 220)
                p != null && p.hasValidCoords -> Color.rgb(130, 245, 165)
                else -> Color.rgb(245, 224, 175)
            },
        )
    }

    private fun makeMiniBtn(label: String, onClick: () -> Unit): Button {
        return Button(context).apply {
            text = label
            textSize = 9.5f
            isAllCaps = false
            setTextColor(Color.rgb(235, 240, 250))
            background = makeRoundedBg(Color.argb(220, 42, 50, 68), Color.argb(140, 180, 170, 140), 7f)
            minimumWidth = 0
            minWidth = 30
            minimumHeight = 0
            minHeight = 28
            setPadding(6, 2, 6, 2)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = 3
            }
        }
    }

    private fun makeRoundedBg(fillColor: Int, strokeColor: Int, radiusPx: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            setStroke(2, strokeColor)
            cornerRadius = radiusPx
        }
    }

    private fun bearingToCompass(dx: Double, dy: Double): String {
        val deg = (Math.toDegrees(atan2(dx, -dy)) + 360.0) % 360.0
        val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
        return dirs[((deg + 22.5) / 45.0).toInt() % 8]
    }

    companion object {
        private const val TAG = "GenshinOverlay"
        private const val PREFS_NAME = "genshin_helper_odin_overlay_pos"
        private const val KEY_HANDLE_Y = "handle_y"
        private const val KEY_MAP_X = "map_x"
        private const val KEY_MAP_Y = "map_y"
        private const val KEY_MAP_W = "map_w"
        private const val KEY_MAP_H = "map_h"
        private const val KEY_GUIDE_X = "guide_x"
        private const val KEY_GUIDE_Y = "guide_y"
        private const val KEY_GUIDE_W = "guide_w"
        private const val KEY_GUIDE_BODY_H = "guide_body_h"

        private const val DEFAULT_MAP_W = 204
        private const val DEFAULT_MAP_H = 186
        private const val MIN_MAP_W = 150
        private const val MAX_MAP_W = 460
        private const val MIN_MAP_H = 136
        private const val MAX_MAP_H = 440

        private const val DEFAULT_GUIDE_W = 280
        private const val DEFAULT_GUIDE_BODY_H = 190
        private const val MIN_GUIDE_W = 190
        private const val MAX_GUIDE_W = 680
        private const val MIN_GUIDE_BODY_H = 110
        private const val MAX_GUIDE_BODY_H = 560

        // Upstream `gh-app/src/tracking_loop.rs` cutscene / menu / loading-screen auto-hide constants
        private const val CUTSCENE_HIDE_STREAK = 3
        private val GATE_PAUSED_METHODS = setOf(
            "gate_rejected",
            "gate_hold",
            "paimon_pause",
            "loading_pause",
            "paused",
        )
        private val GATE_PAUSED_REASONS = setOf(
            "no_circular_minimap_border",
            "blank_or_flash_frame",
            "paimon_hidden",
            "loading_screen",
        )
    }
}
