package com.genshinhelper.odin.overlay

import android.content.Context
import android.content.Intent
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
import com.genshinhelper.odin.capture.CropConfig
import com.genshinhelper.odin.capture.ScreenCaptureService
import com.genshinhelper.odin.capture.SessionLogger
import com.genshinhelper.odin.cloud.AccountProfileStore
import com.genshinhelper.odin.cloud.HoYoLabCloudSync
import com.genshinhelper.odin.cv.GuideTip
import com.genshinhelper.odin.cv.MapMeta
import com.genshinhelper.odin.cv.MapPin
import com.genshinhelper.odin.cv.NativeCvBridge
import com.genshinhelper.odin.cv.PinGuideInfo
import com.genshinhelper.odin.cv.PoseResult
import com.genshinhelper.odin.cv.UndergroundOverlayMeta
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

    // Window 1: Edge toggle handle + compact micro-tools (Auto-Calibrate / Sync Map + Touch-Lock)
    private var handleContainer: LinearLayout? = null
    private var handleView: TextView? = null
    private var handleToolRow: LinearLayout? = null
    private var handleCalSyncBtn: TextView? = null
    private var handleTouchLockBtn: TextView? = null
    private var handleParams: WindowManager.LayoutParams? = null

    private fun screenSize(): Pair<Int, Int> {
        val bounds = wm.maximumWindowMetrics.bounds
        return maxOf(bounds.width(), bounds.height()) to minOf(bounds.width(), bounds.height())
    }

    private fun uiScale(): Float {
        val (sw, sh) = screenSize()
        return minOf(sw / 1920f, sh / 1080f).coerceIn(0.85f, 1.85f)
    }

    private fun scaled(basePx: Int): Int = (basePx * uiScale()).toInt()

    /**
     * Extra scaling for Small Map & Mini Guide on large high-res tablets (e.g. Tab S9 FE 2304x1440)
     * while keeping 1080p handhelds (Odin 2 Pro) at 1.0x and 360° Compass at standard `uiScale()`.
     */
    private fun panelScale(): Float {
        val (_, sh) = screenSize()
        val base = uiScale()
        return if (sh >= 1200) (base * 1.38f).coerceAtMost(2.2f) else base
    }

    private fun panelScaled(basePx: Int): Int = (basePx * panelScale()).toInt()

    // Window 2: Independent Small Map overlay
    private var mapRoot: LinearLayout? = null
    private var mapParams: WindowManager.LayoutParams? = null
    private var smallMapView: SmallMapView? = null
    private var mapHeaderText: TextView? = null
    private var filterButton: Button? = null
    private var mapWidthPx: Int = prefs.getInt(KEY_MAP_W, panelScaled(DEFAULT_MAP_W))
        .coerceIn(panelScaled(MIN_MAP_W), panelScaled(MAX_MAP_W))
    private var mapHeightPx: Int = prefs.getInt(KEY_MAP_H, panelScaled(DEFAULT_MAP_H))
        .coerceIn(panelScaled(MIN_MAP_H), panelScaled(MAX_MAP_H))

    // Window 3: Independent resizable Mini Guide overlay
    private var guideRoot: LinearLayout? = null
    private var guideParams: WindowManager.LayoutParams? = null
    private var guideHeaderText: TextView? = null
    private var guideCollapseBtn: Button? = null
    private var guideBody: LinearLayout? = null
    private var guideNotesText: TextView? = null
    private var guideImageView: ImageView? = null
    private var guideDoneBtn: Button? = null
    private var guideTipBtn: Button? = null
    private var guideLockBtn: Button? = null
    private var guideWidthPx: Int = prefs.getInt(KEY_GUIDE_W, panelScaled(DEFAULT_GUIDE_W))
        .coerceIn(panelScaled(MIN_GUIDE_W), panelScaled(MAX_GUIDE_W))
    private var guideBodyHeightPx: Int = prefs.getInt(KEY_GUIDE_BODY_H, panelScaled(DEFAULT_GUIDE_BODY_H))
        .coerceIn(panelScaled(MIN_GUIDE_BODY_H), panelScaled(MAX_GUIDE_BODY_H))

    // Window 4: Compact 360° Directional Compass Bar (Mini-HUD)
    private var compassRoot: CompassBarView? = null
    private var compassParams: WindowManager.LayoutParams? = null

    // Live state
    private val routeManager = RouteManager(collectedStore)
    private var overlaysVisible: Boolean = true
    private var autoHiddenForCutscene: Boolean = false
    private var autoHiddenForDomain: Boolean = false
    private var manualOverrideAutoHide: Boolean = false
    private var gateRejectStreak: Int = 0
    private var lostSinceMs: Long = 0L
    private var domainDarkSinceMs: Long = 0L
    private var guideBodyExpanded: Boolean = true
    private var latestPose: PoseResult? = null
    private var cachedMapId: Int = -1
    private var cachedMapMeta: MapMeta? = null
    private var cachedUgOverlay: UndergroundOverlayMeta? = null
    private var manualFloorLocked: Boolean = false
    private var lastUgQueryMs: Long = 0L
    private var nearbyPins: List<MapPin> = emptyList()
    private var selectedPin: MapPin? = null
    private var lockedPinId: String? = null
    private var lockCycleVisited = HashSet<String>()
    private var lastMarkedPin: MapPin? = null
    private var lastLoadedGuidePinId: String? = null
    private var activeTips: List<GuideTip> = emptyList()
    private var activeTipIdx: Int = 0
    private var lastPinQueryMs: Long = 0L
    private var flashUntilMs: Long = 0L
    private var flashBanner: String? = null
    private var handleFlashUntilMs: Long = 0L
    private var handleFlashText: String? = null

    fun syncVisibility() {
        val cfg = CaptureState.config.get()
        val canDraw = Settings.canDrawOverlays(context)
        val shouldAttach = CaptureState.isRunning.get() &&
            canDraw &&
            (cfg.showSmallMap || cfg.showMiniGuide || cfg.showCompassBar)

        if (!shouldAttach) {
            detachAll()
            return
        }

        if (handleContainer == null) attachHandle()
        if (cfg.showSmallMap && mapRoot == null) attachSmallMapWindow()
        if (!cfg.showSmallMap && mapRoot != null) detachSmallMapWindow()
        if (cfg.showMiniGuide && guideRoot == null) attachMiniGuideWindow()
        if (!cfg.showMiniGuide && guideRoot != null) detachMiniGuideWindow()
        if (cfg.showCompassBar && compassRoot == null) attachCompassWindow()
        if (!cfg.showCompassBar && compassRoot != null) detachCompassWindow()

        if (!cfg.autoHideInCutscenes) {
            autoHiddenForCutscene = false
            autoHiddenForDomain = false
            gateRejectStreak = 0
            lostSinceMs = 0L
            domainDarkSinceMs = 0L
        }
        applyWindowVisibilities()
        applyTouchLockState()
        updateHandleLabel()
    }

    private fun applyWindowVisibilities() {
        val cfg = CaptureState.config.get()
        val isAutoHidden = autoHiddenForCutscene || autoHiddenForDomain
        val effectiveVisible = overlaysVisible && (!isAutoHidden || manualOverrideAutoHide)
        mapRoot?.visibility = if (effectiveVisible && cfg.showSmallMap) View.VISIBLE else View.GONE
        guideRoot?.visibility = if (effectiveVisible && cfg.showMiniGuide) View.VISIBLE else View.GONE
        compassRoot?.visibility = if (effectiveVisible && cfg.showCompassBar) View.VISIBLE else View.GONE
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
        val isAutoHidden = autoHiddenForCutscene || autoHiddenForDomain
        if (isAutoHidden && !manualOverrideAutoHide) {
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

    /** Called when user switches between Main and Alt profiles in MainActivity. */
    fun onProfileSwitched() {
        lastMarkedPin = null
        lockedPinId = null
        lockCycleVisited.clear()
        collectedStore.reloadFromDisk()
        ensureValidSelection()
        redrawSmallMap()
        refreshGuideHeaderOnly()
        val label = AccountProfileStore.active(context).label
        flashGuideBanner("Profile: $label (${collectedStore.count()} marked)")
    }

    private fun markPinAndSyncCloud(pin: MapPin, isDelete: Boolean, advanceAfterMark: Boolean) {
        if (isDelete) {
            collectedStore.unmark(pin.id)
        } else {
            collectedStore.markCollected(pin.id)
            if (lockedPinId == pin.id) {
                lockedPinId = null
                lockCycleVisited.clear()
            }
            if (routeManager.isActive) {
                routeManager.onPinMarked(pin.id)
                CaptureState.routeStatusText.set(routeManager.statusSummary())
                CaptureState.notifyUpdated()
            }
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

    /** Triggered by Odin 2 Right Back Button (M2) or `R3 + RB`. Advances route stop or next pin! */
    fun nextPinFromHotkey() {
        if (routeManager.isActive && routeManager.detourPin == null) {
            nextRouteStop()
            return
        }
        if (nearbyPins.isEmpty()) {
            flashGuideBanner("M2: No nearby pins")
            return
        }
        lockedPinId = null
        selectNextUncollectedPin()
        val cur = selectedPin
        flashGuideBanner("› Next: ${cur?.name ?: "Pin"}")
    }

    /** Triggered by `L3 + A` / `R3 + D-Pad` or tapping `⇅` on Small Map. Cycles underground cave floors! */
    fun cycleFloorFromHotkey() {
        ioExecutor.execute {
            val res = NativeCvBridge.cycleUndergroundFloor()
            manualFloorLocked = res.mode == "locked"
            lastUgQueryMs = 0L
            val cleanFloor = if (res.floorName.isNotBlank() && res.floorName.all { it.code < 128 }) {
                res.floorName
            } else if (res.isUnderground) {
                "B1"
            } else {
                "G"
            }
            val banner = when {
                !res.ok -> res.message.ifBlank { "Wait for position lock first" }
                res.mode == "auto" -> "Floor: Auto Detect"
                res.isUnderground -> "Floor Lock: $cleanFloor"
                else -> "Floor Lock: Surface (G)"
            }
            mainHandler.post {
                flashGuideBanner(banner)
                redrawSmallMap()
            }
        }
    }

    /**
     * Triggered by `R3 + LB` or tapping the Compass Bar / `🔒` button.
     * Locks onto the uncollected pin most directly in front of your camera (pressing again cycles
     * through pins in front of your camera near-to-far, mirroring PC `Alt + E`).
     */
    fun lockTargetFromHotkey() {
        val p = latestPose
        val uncollected = nearbyPins.filter { !collectedStore.isCollected(it.id) && !it.isWaypoint }
            .ifEmpty { nearbyPins.filter { !collectedStore.isCollected(it.id) } }
        if (p == null || !p.hasValidCoords || uncollected.isEmpty()) {
            flashGuideBanner("No pin nearby to lock")
            return
        }
        val hdg = if (p.heading.isNaN()) 0.0 else p.heading
        val scored = uncollected.map { pin ->
            val dx = pin.x - p.x
            val dy = pin.y - p.y
            val bearing = (Math.toDegrees(atan2(dx, -dy)) + 360.0) % 360.0
            val absRel = abs(CompassBarView.normalizeAngle180(bearing - hdg))
            val inFront = absRel <= 55.0
            val dist = kotlin.math.hypot(dx, dy)
            Triple(pin, inFront, absRel * 2.5 + dist)
        }.sortedWith(compareByDescending<Triple<MapPin, Boolean, Double>> { it.second }.thenBy { it.third })

        var next = scored.firstOrNull { !lockCycleVisited.contains(it.first.id) }?.first
        if (next == null) {
            lockCycleVisited.clear()
            next = scored.first().first
        }
        lockCycleVisited.add(next.id)
        lockedPinId = next.id
        selectPin(next, forceExpandGuide = false)
        flashGuideBanner("🔒 Locked: ${next.name}")
    }

    /**
     * Triggered by `L3 + X`. Clears Target Lock if locked; otherwise toggles Detour to the nearest
     * off-route collectible pin while keeping your active farming route intact!
     */
    fun detourOrClearLockFromHotkey() {
        if (lockedPinId != null) {
            lockedPinId = null
            lockCycleVisited.clear()
            ensureValidSelection()
            redrawSmallMap()
            refreshGuideHeaderOnly()
            flashGuideBanner("🔓 Target Lock cleared")
            return
        }
        if (routeManager.isActive) {
            if (routeManager.detourPin != null) {
                routeManager.clearDetour()
                ensureValidSelection()
                redrawSmallMap()
                refreshGuideHeaderOnly()
                flashGuideBanner("↩ Back on route ${routeManager.progressBadge() ?: ""}")
                return
            }
            val curStopId = routeManager.currentStop()?.id
            val offRoute = nearbyPins.firstOrNull {
                !collectedStore.isCollected(it.id) && !it.isWaypoint && it.id != curStopId
            }
            if (offRoute != null) {
                routeManager.startDetour(offRoute)
                selectPin(offRoute, forceExpandGuide = true)
                flashGuideBanner("↪ Detour: ${offRoute.name}")
            } else {
                flashGuideBanner("No nearby off-route pin")
            }
        } else {
            flashGuideBanner("No active lock or route")
        }
    }

    /** Triggered by `R3 + A` or tapping `‹ 1/N ›` on the Mini Guide card. Cycles community tips & screenshots! */
    fun nextTipFromHotkey() {
        if (activeTips.size <= 1) {
            flashGuideBanner("Only 1 guide tip for this pin")
            return
        }
        activeTipIdx = (activeTipIdx + 1) % activeTips.size
        displayActiveTip()
    }

    fun startAutoRoute() {
        val p = latestPose
        val mapId = p?.mapId ?: cachedMapId.takeIf { it > 0 } ?: 2
        val startX = p?.x ?: Double.NaN
        val startY = p?.y ?: Double.NaN
        val filterKey = PinFilterStore.activeRustFilter(context)
        val excludeCsv = collectedStore.allIdsCsv()
        flashGuideBanner("Building TSP route...")
        ioExecutor.execute {
            val route = NativeCvBridge.generateAutoRoute(mapId, filterKey, startX, startY, 45, excludeCsv)
            mainHandler.post {
                if (route.ok && route.stops.isNotEmpty()) {
                    routeManager.startRoute(route)
                    lockedPinId = null
                    CaptureState.routeStatusText.set(routeManager.statusSummary())
                    ensureValidSelection()
                    redrawSmallMap()
                    refreshGuideHeaderOnly()
                    flashGuideBanner("🧭 ${route.title}")
                    CaptureState.notifyUpdated()
                } else {
                    flashGuideBanner(route.error ?: "Could not generate route")
                }
            }
        }
    }

    fun importRouteJson(rawJson: String) {
        flashGuideBanner("Importing route...")
        ioExecutor.execute {
            val route = NativeCvBridge.importRouteJson(rawJson)
            mainHandler.post {
                if (route.ok && route.stops.isNotEmpty()) {
                    routeManager.startRoute(route)
                    lockedPinId = null
                    CaptureState.routeStatusText.set(routeManager.statusSummary())
                    ensureValidSelection()
                    redrawSmallMap()
                    refreshGuideHeaderOnly()
                    flashGuideBanner("🧭 Loaded: ${route.title} (${route.stops.size})")
                    CaptureState.notifyUpdated()
                } else {
                    flashGuideBanner(route.error ?: "Route import failed")
                }
            }
        }
    }

    fun stopRoute() {
        routeManager.stopRoute()
        CaptureState.routeStatusText.set("No active farming route")
        ensureValidSelection()
        redrawSmallMap()
        refreshGuideHeaderOnly()
        flashGuideBanner("Route stopped")
        CaptureState.notifyUpdated()
    }

    fun nextRouteStop() {
        val st = routeManager.nextStop() ?: return
        CaptureState.routeStatusText.set(routeManager.statusSummary())
        ensureValidSelection()
        redrawSmallMap()
        refreshGuideHeaderOnly()
        flashGuideBanner("🧭 ${routeManager.progressBadge() ?: ""} ${st.name}")
        CaptureState.notifyUpdated()
    }

    fun prevRouteStop() {
        val st = routeManager.prevStop() ?: return
        CaptureState.routeStatusText.set(routeManager.statusSummary())
        ensureValidSelection()
        redrawSmallMap()
        refreshGuideHeaderOnly()
        flashGuideBanner("🧭 ${routeManager.progressBadge() ?: ""} ${st.name}")
        CaptureState.notifyUpdated()
    }

    private fun flashGuideBanner(msg: String) {
        SessionLogger.log(context, "UI", msg)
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

    /**
     * Called when Full-Screen Map (`M-Map`) Auto-Sync successfully anchored the tracker.
     * Preloads the new map metadata & nearby pins while keeping overlays cleanly auto-hidden
     * until you close the in-game map, and flashes the edge pill bright green (`✓ SYNCED`).
     */
    fun onFullMapAnchored(pose: PoseResult, mapName: String?) {
        latestPose = pose
        val mapId = pose.mapId ?: 2
        val floorTag = if (pose.floorName.isNotBlank() && pose.floorName != "G") " ${pose.floorName}" else ""
        val pillMsg = "✓ SYNCED$floorTag"
        handleFlashText = pillMsg
        handleFlashUntilMs = System.currentTimeMillis() + 2_200L

        mainHandler.post {
            updateHandleLabel()
            mainHandler.postDelayed({
                if (System.currentTimeMillis() >= handleFlashUntilMs) {
                    handleFlashText = null
                    updateHandleLabel()
                }
            }, 2_250L)
        }

        ioExecutor.execute {
            if (mapId != cachedMapId || cachedMapMeta == null) {
                cachedMapId = mapId
                cachedMapMeta = NativeCvBridge.getMapMeta(mapId)
                val baseDir = (context.getExternalFilesDir(null) ?: context.filesDir).absolutePath
                if (!NativeCvBridge.nativeHasCachedPins(baseDir, mapId)) {
                    NativeCvBridge.nativeSyncMapPins(mapId)
                }
                if (HoYoLabCloudSync.isSignedIn(context)) {
                    val pull = HoYoLabCloudSync.pullMarkedPins(context, listOf(mapId))
                    if (pull.ok) {
                        collectedStore.mergeAll(pull.markedPinIds)
                    }
                }
            }
            if (pose.hasValidCoords) {
                val filterKey = PinFilterStore.activeRustFilter(context)
                val radius = ((smallMapView?.visibleWorldRadius() ?: 340.0) * 1.45).coerceIn(180.0, 900.0)
                val pins = NativeCvBridge.queryNearbyPins(mapId, pose.x, pose.y, radius, filterKey, 90)
                mainHandler.post {
                    nearbyPins = pins
                    ensureValidSelection()
                    redrawSmallMap()
                    val label = mapName?.takeIf { it.isNotBlank() } ?: "Map $mapId"
                    flashGuideBanner("✓ Map Synced ($label$floorTag)")
                }
            }
        }
    }

    fun updatePose(pose: PoseResult, darkMinimapFraction: Double = 0.0) {
        latestPose = pose
        val mapId = pose.mapId ?: 2

        // 1. Cutscene / menu / dialogue / loading / full-map auto-hide (3 frames ~0.3s)
        // 2. Domain / Spiral Abyss / Teapot auto-hide:
        //    Inside Domains, Genshin still renders a circular minimap ring AND weak Sobel edges
        //    can keep `state=Tracking` at low confidence (`conf <= 0.60, inliers=0`, bouncing
        //    between `anchor_hold`, `hd_sobel`, `template_and_phase_failed`, and `Relocating`),
        //    while the minimap disc is mostly pitch-black void (`darkMinimapFraction >= 0.48`).
        val cfg = CaptureState.config.get()
        if (cfg.autoHideInCutscenes) {
            val isGatePaused = pose.matchMethod in GATE_PAUSED_METHODS ||
                pose.reason in GATE_PAUSED_REASONS
            val isUnverifiedWeak = !isGatePaused &&
                pose.relocatorReady &&
                (
                    !pose.hasValidCoords ||
                        pose.state == "Lost" ||
                        pose.state == "Relocating" ||
                        (
                            pose.confidence <= 0.60 &&
                                pose.siftInliers == 0 &&
                                pose.matchMethod != "stationary_skip" &&
                                pose.matchMethod != "map_m_anchor"
                            )
                    )
            val isDarkDomainFrame = !isGatePaused &&
                pose.relocatorReady &&
                darkMinimapFraction >= DOMAIN_DARK_MIN_FRAC &&
                pose.confidence <= 0.65 &&
                pose.siftInliers < 4

            val isStrongOpenWorldLock = !isGatePaused &&
                pose.hasValidCoords &&
                pose.state != "Lost" &&
                (
                    pose.confidence >= 0.68 ||
                        pose.siftInliers >= 6 ||
                        pose.matchMethod == "map_m_anchor"
                    )

            var visibilityDirty = false
            if (isGatePaused) {
                gateRejectStreak++
                if (gateRejectStreak >= CUTSCENE_HIDE_STREAK && !autoHiddenForCutscene) {
                    autoHiddenForCutscene = true
                    visibilityDirty = true
                }
            } else {
                gateRejectStreak = 0
                if (autoHiddenForCutscene) {
                    autoHiddenForCutscene = false
                    if (!isUnverifiedWeak && !isDarkDomainFrame) {
                        manualOverrideAutoHide = false
                    }
                    visibilityDirty = true
                }
            }

            val nowMsHide = System.currentTimeMillis()
            if (isDarkDomainFrame) {
                if (domainDarkSinceMs == 0L) {
                    domainDarkSinceMs = nowMsHide
                } else if (!autoHiddenForDomain && (nowMsHide - domainDarkSinceMs) >= DOMAIN_DARK_HIDE_MS) {
                    autoHiddenForDomain = true
                    SessionLogger.log(
                        context,
                        "UI",
                        String.format(
                            "Auto-hide: Domain dark minimap (dark=%.0f%% conf=%.2f)",
                            darkMinimapFraction * 100.0,
                            pose.confidence,
                        ),
                    )
                    visibilityDirty = true
                }
            } else {
                domainDarkSinceMs = 0L
            }

            if (isUnverifiedWeak) {
                if (lostSinceMs == 0L) {
                    lostSinceMs = nowMsHide
                } else if (!autoHiddenForDomain && (nowMsHide - lostSinceMs) >= DOMAIN_HIDE_DELAY_MS) {
                    autoHiddenForDomain = true
                    SessionLogger.log(
                        context,
                        "UI",
                        String.format(
                            "Auto-hide: Domain / weak-lock (state=%s conf=%.2f dark=%.0f%%)",
                            pose.state,
                            pose.confidence,
                            darkMinimapFraction * 100.0,
                        ),
                    )
                    visibilityDirty = true
                }
            } else if (isStrongOpenWorldLock) {
                lostSinceMs = 0L
                domainDarkSinceMs = 0L
                if (autoHiddenForDomain || manualOverrideAutoHide) {
                    autoHiddenForDomain = false
                    manualOverrideAutoHide = false
                    visibilityDirty = true
                }
            }

            if (visibilityDirty) {
                mainHandler.post {
                    applyWindowVisibilities()
                    updateHandleLabel()
                }
            }
        }

        if (mapId != cachedMapId || cachedMapMeta == null) {
            cachedMapId = mapId
            ioExecutor.execute {
                val meta = NativeCvBridge.getMapMeta(mapId)
                cachedMapMeta = meta
                val baseDir = (context.getExternalFilesDir(null) ?: context.filesDir).absolutePath
                if (!NativeCvBridge.nativeHasCachedPins(baseDir, mapId)) {
                    mainHandler.post {
                        flashGuideBanner("Downloading ${meta?.name ?: "Map $mapId"} pins...")
                    }
                    val syncRes = NativeCvBridge.nativeSyncMapPins(mapId)
                    if (syncRes.startsWith("OK:")) {
                        lastPinQueryMs = 0L
                        mainHandler.post {
                            flashGuideBanner("Synced ${syncRes.removePrefix("OK:")} pins (${meta?.name ?: "Map $mapId"})")
                        }
                    }
                }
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
        if (pose.hasValidCoords && routeManager.isActive) {
            val advanced = routeManager.checkProximityAdvance(pose.x, pose.y)
            if (advanced != null) {
                CaptureState.routeStatusText.set(routeManager.statusSummary())
                mainHandler.post {
                    ensureValidSelection()
                    flashGuideBanner("✓ Reached · Next ${routeManager.progressBadge() ?: ""}")
                    CaptureState.notifyUpdated()
                }
            }
        }

        if (pose.hasValidCoords && (nowMs - lastUgQueryMs) >= 700L) {
            lastUgQueryMs = nowMs
            val floorId = if (pose.layerId > 0.0) pose.layerId.toInt() else 0
            ioExecutor.execute {
                val ugMeta = NativeCvBridge.getUndergroundOverlayMeta(mapId, pose.x, pose.y, floorId)
                cachedUgOverlay = ugMeta
                if (ugMeta != null) {
                    manualFloorLocked = ugMeta.manualLocked
                }
            }
        }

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

    fun flashHandlePill(msg: String, durationMs: Long = 2_000L) {
        handleFlashText = msg
        handleFlashUntilMs = System.currentTimeMillis() + durationMs
        mainHandler.post {
            updateHandleLabel()
            mainHandler.postDelayed({
                if (System.currentTimeMillis() >= handleFlashUntilMs) {
                    handleFlashText = null
                    updateHandleLabel()
                }
            }, durationMs + 50L)
        }
    }

    fun onAutoCalibrated(cfg: CropConfig, ridgeScore: Double) {
        flashHandlePill("✓ CAL ${cfg.cropSize}px", 2_400L)
        flashGuideBanner(String.format("🎯 Calibrated (%d,%d) %dpx", cfg.cropX, cfg.cropY, cfg.cropSize))
        // Re-clamp existing overlays outside the newly calibrated top-left minimap crop box.
        mapRoot?.let { root ->
            mapParams?.let { p ->
                val (sx, sy) = clampOutsideMinimapBox(p.x, p.y, mapWidthPx, mapHeightPx + 54)
                p.x = sx
                p.y = sy
                try {
                    wm.updateViewLayout(root, p)
                } catch (_: Throwable) {
                }
            }
        }
        guideRoot?.let { root ->
            guideParams?.let { p ->
                val (sx, sy) = clampOutsideMinimapBox(p.x, p.y, guideWidthPx, guideBodyHeightPx + 42)
                p.x = sx
                p.y = sy
                try {
                    wm.updateViewLayout(root, p)
                } catch (_: Throwable) {
                }
            }
        }
        compassRoot?.let { root ->
            compassParams?.let { p ->
                val (sx, sy) = clampOutsideMinimapBox(p.x, p.y, p.width, p.height)
                p.x = sx
                p.y = sy
                try {
                    wm.updateViewLayout(root, p)
                } catch (_: Throwable) {
                }
            }
        }
        SessionLogger.log(
            context,
            "UI",
            String.format("Applied auto-calibration (%d,%d) %dpx ridge=%.2f", cfg.cropX, cfg.cropY, cfg.cropSize, ridgeScore),
        )
    }

    /**
     * Toggles `FLAG_NOT_TOUCHABLE` on ALL 3 overlays (Small Map, Mini Guide, and 360° Compass)
     * so touches pass straight through into Genshin Impact during Touchscreen gameplay/combat.
     * The floating right-edge pill stays clickable so you can tap `🔒` anytime to unlock.
     */
    fun applyTouchLockState() {
        val locked = CaptureState.config.get().touchLockOverlays
        mapRoot?.let { root ->
            mapParams?.let { p ->
                val nextFlags = if (locked) {
                    p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                } else {
                    p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                }
                if (p.flags != nextFlags) {
                    p.flags = nextFlags
                    try {
                        wm.updateViewLayout(root, p)
                    } catch (_: Throwable) {
                    }
                }
                root.background = makeRoundedBg(
                    Color.argb(if (locked) 210 else 232, 18, 22, 32),
                    if (locked) Color.argb(145, 130, 225, 255) else Color.argb(185, 211, 188, 142),
                    12f,
                )
            }
        }
        guideRoot?.let { root ->
            guideParams?.let { p ->
                val nextFlags = if (locked) {
                    p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                } else {
                    p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                }
                if (p.flags != nextFlags) {
                    p.flags = nextFlags
                    try {
                        wm.updateViewLayout(root, p)
                    } catch (_: Throwable) {
                    }
                }
                root.background = makeRoundedBg(
                    Color.argb(if (locked) 212 else 236, 20, 24, 34),
                    if (locked) Color.argb(145, 130, 225, 255) else Color.argb(190, 211, 188, 142),
                    12f,
                )
            }
        }
        compassRoot?.let { root ->
            compassParams?.let { p ->
                val nextFlags = if (locked) {
                    p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                } else {
                    p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                }
                if (p.flags != nextFlags) {
                    p.flags = nextFlags
                    try {
                        wm.updateViewLayout(root, p)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        updateHandleLabel()
    }

    /**
     * Clears saved overlay positions & custom sizes so all 3 overlays snap back to fresh
     * screen-scaled defaults (useful on tablets or after dragging an overlay off-corner).
     */
    fun resetLayoutToDefaults() {
        prefs.edit()
            .remove(KEY_HANDLE_Y)
            .remove(KEY_MAP_X)
            .remove(KEY_MAP_Y)
            .remove(KEY_MAP_W)
            .remove(KEY_MAP_H)
            .remove(KEY_GUIDE_X)
            .remove(KEY_GUIDE_Y)
            .remove(KEY_GUIDE_W)
            .remove(KEY_GUIDE_BODY_H)
            .remove(KEY_COMPASS_X)
            .remove(KEY_COMPASS_Y)
            .apply()

        mapWidthPx = panelScaled(DEFAULT_MAP_W).coerceIn(panelScaled(MIN_MAP_W), panelScaled(MAX_MAP_W))
        mapHeightPx = panelScaled(DEFAULT_MAP_H).coerceIn(panelScaled(MIN_MAP_H), panelScaled(MAX_MAP_H))
        guideWidthPx = panelScaled(DEFAULT_GUIDE_W).coerceIn(panelScaled(MIN_GUIDE_W), panelScaled(MAX_GUIDE_W))
        guideBodyHeightPx = panelScaled(DEFAULT_GUIDE_BODY_H)
            .coerceIn(panelScaled(MIN_GUIDE_BODY_H), panelScaled(MAX_GUIDE_BODY_H))

        detachAll()
        syncVisibility()
        redrawSmallMap()
        refreshGuideHeaderOnly()
        flashHandlePill("✓ RESET SIZE", 2_000L)
    }

    fun detachAll() {
        handleContainer?.let { safeRemoveView(it) }
        handleContainer = null
        handleView = null
        handleToolRow = null
        handleCalSyncBtn = null
        handleTouchLockBtn = null
        handleParams = null
        detachSmallMapWindow()
        detachMiniGuideWindow()
        detachCompassWindow()
    }

    private fun detachCompassWindow() {
        compassRoot?.let { safeRemoveView(it) }
        compassRoot = null
        compassParams = null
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
        guideTipBtn = null
        guideLockBtn = null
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
        val stack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        val pill = TextView(context).apply {
            text = "● HIDE"
            textSize = 10f
            setTextColor(Color.rgb(245, 224, 175))
            gravity = Gravity.CENTER
            setPadding(10, 7, 10, 7)
            background = makeRoundedBg(Color.argb(220, 22, 27, 38), Color.argb(195, 211, 188, 142), 18f)
        }
        stack.addView(pill)

        // Compact micro-dock directly under the edge pill:
        // [🎯] Auto-Calibrate in gameplay (switches to [↻] Force Full-Map Sync when map is open)
        // [👆/🔒] Touch-Through Lock on Small Map & Compass for Touchscreen mode
        val toolRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, 4, 0, 0)
        }
        val calSyncBtn = TextView(context).apply {
            text = "🎯"
            textSize = 11f
            setTextColor(Color.rgb(245, 224, 175))
            gravity = Gravity.CENTER
            setPadding(7, 4, 7, 4)
            background = makeRoundedBg(Color.argb(215, 22, 27, 38), Color.argb(175, 165, 210, 240), 12f)
            setOnClickListener {
                val action = if (autoHiddenForCutscene && !manualOverrideAutoHide) {
                    ScreenCaptureService.ACTION_FORCE_FULL_MAP_SYNC
                } else {
                    ScreenCaptureService.ACTION_AUTO_CALIBRATE
                }
                context.startService(Intent(context, ScreenCaptureService::class.java).setAction(action))
            }
        }
        val touchLockBtn = TextView(context).apply {
            text = "👆"
            textSize = 11f
            setTextColor(Color.rgb(245, 224, 175))
            gravity = Gravity.CENTER
            setPadding(7, 4, 7, 4)
            background = makeRoundedBg(Color.argb(215, 22, 27, 38), Color.argb(175, 211, 188, 142), 12f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = 4
            }
            setOnClickListener {
                context.startService(
                    Intent(context, ScreenCaptureService::class.java)
                        .setAction(ScreenCaptureService.ACTION_TOGGLE_TOUCH_LOCK),
                )
            }
        }
        toolRow.addView(calSyncBtn)
        toolRow.addView(touchLockBtn)
        stack.addView(toolRow)

        val (_, sh) = screenSize()
        val savedY = prefs.getInt(KEY_HANDLE_Y, scaled(108)).coerceIn(24, sh - 120)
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
                    params.y = (startY + dy).coerceIn(24, sh - 120)
                    try {
                        wm.updateViewLayout(stack, params)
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
            wm.addView(stack, params)
            handleContainer = stack
            handleView = pill
            handleToolRow = toolRow
            handleCalSyncBtn = calSyncBtn
            handleTouchLockBtn = touchLockBtn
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
            text = "G · ..."
            textSize = 10f
            setTextColor(Color.rgb(245, 224, 175))
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val floorBtn = makeMiniBtn("⇅") {
            cycleFloorFromHotkey()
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
        topBar.addView(floorBtn)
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
        val defaultX = sw - mapWidthPx - scaled(72)
        val defaultY = scaled(180)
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
                    val newW = (startW + (event.rawX - downX).toInt()).coerceIn(panelScaled(MIN_MAP_W), panelScaled(MAX_MAP_W))
                    val newH = (startH + (event.rawY - downY).toInt()).coerceIn(panelScaled(MIN_MAP_H), panelScaled(MAX_MAP_H))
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

        // Bottom action bar: horizontally scrollable buttons on the left + ALWAYS-visible resize grip (⤡) on the right
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 5, 0, 0)
        }
        val btnScroll = android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }
        val btnInner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val doneBtn = makeMiniBtn("✓ Done") {
            val cur = selectedPin ?: return@makeMiniBtn
            val unmark = collectedStore.isCollected(cur.id)
            if (!unmark) lastMarkedPin = cur
            markPinAndSyncCloud(cur, isDelete = unmark, advanceAfterMark = !unmark)
        }
        val nextBtn = makeMiniBtn("Next ›") {
            if (routeManager.isActive && routeManager.detourPin == null) {
                nextRouteStop()
            } else {
                selectNextUncollectedPin()
            }
        }
        val tipBtn = makeMiniBtn("Tip 1/1") {
            nextTipFromHotkey()
        }
        val lockBtn = makeMiniBtn("🔒") {
            if (lockedPinId != null) {
                detourOrClearLockFromHotkey()
            } else {
                lockTargetFromHotkey()
            }
        }
        val resizeGrip = TextView(context).apply {
            text = "⤡"
            textSize = 16f
            setTextColor(Color.rgb(252, 211, 77))
            gravity = Gravity.CENTER
            setPadding(12, 4, 6, 4)
        }
        btnInner.addView(doneBtn)
        btnInner.addView(nextBtn)
        btnInner.addView(tipBtn)
        btnInner.addView(lockBtn)
        btnScroll.addView(btnInner)
        btnRow.addView(btnScroll)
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
                    val newW = (startW + (event.rawX - downX).toInt()).coerceIn(panelScaled(MIN_GUIDE_W), panelScaled(MAX_GUIDE_W))
                    val newH = (startBodyH + (event.rawY - downY).toInt()).coerceIn(panelScaled(MIN_GUIDE_BODY_H), panelScaled(MAX_GUIDE_BODY_H))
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
            guideTipBtn = tipBtn
            guideLockBtn = lockBtn
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to attach Mini Guide window: ${t.message}")
        }
    }

    private fun attachCompassWindow() {
        val bar = CompassBarView(context)
        val (sw, _) = screenSize()
        val barW = scaled(330)
        val barH = scaled(44)
        val defaultX = (sw - barW) / 2
        val defaultY = scaled(14)
        val rawX = prefs.getInt(KEY_COMPASS_X, defaultX)
        val rawY = prefs.getInt(KEY_COMPASS_Y, defaultY)
        val (safeX, safeY) = clampOutsideMinimapBox(rawX, rawY, barW, barH)

        val params = WindowManager.LayoutParams(
            barW,
            barH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = safeX
            y = safeY
        }

        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var dragged = false
        bar.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragged = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) dragged = true
                    val (sx, sy) = clampOutsideMinimapBox(startX + dx, startY + dy, barW, barH)
                    params.x = sx
                    params.y = sy
                    try {
                        wm.updateViewLayout(bar, params)
                    } catch (_: Throwable) {
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (dragged) {
                        prefs.edit()
                            .putInt(KEY_COMPASS_X, params.x)
                            .putInt(KEY_COMPASS_Y, params.y)
                            .apply()
                    } else {
                        lockTargetFromHotkey()
                    }
                    true
                }

                else -> false
            }
        }

        try {
            wm.addView(bar, params)
            compassRoot = bar
            compassParams = params
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to attach 360° Compass window: ${t.message}")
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
        val p = latestPose
        // 1. Target Lock takes highest priority until marked or unlocked
        val lockedId = lockedPinId
        if (lockedId != null) {
            if (collectedStore.isCollected(lockedId)) {
                lockedPinId = null
            } else {
                val lockedMatch = nearbyPins.firstOrNull { it.id == lockedId }
                if (lockedMatch != null) {
                    if (selectedPin?.id != lockedMatch.id) {
                        selectPin(lockedMatch, forceExpandGuide = false)
                    } else {
                        selectedPin = lockedMatch
                    }
                    return
                }
            }
        }

        // 2. Active Farming Route (or Detour) takes next priority
        if (routeManager.isActive) {
            val routeTarget = routeManager.currentTargetAsPin(p?.x ?: Double.NaN, p?.y ?: Double.NaN)
            if (routeTarget != null) {
                if (selectedPin?.id != routeTarget.id) {
                    selectPin(routeTarget, forceExpandGuide = false)
                } else {
                    selectedPin = routeTarget
                }
                return
            }
        }

        // 3. Normal nearby pin selection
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
        if (routeManager.isActive && routeManager.detourPin == null) {
            nextRouteStop()
            return
        }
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
        activeTips = emptyList()
        activeTipIdx = 0
        guideTipBtn?.text = "Tip ..."

        // If this is a route stop with an inline note/image, seed it immediately!
        val stopNote = routeManager.currentStop()?.takeIf { it.id == pin.id }
        if (stopNote != null && stopNote.note.isNotBlank()) {
            guideNotesText?.text = stopNote.note
        } else {
            guideNotesText?.text = "Loading HoYoLAB guide & community tips..."
        }
        guideImageView?.visibility = View.GONE

        val mapId = latestPose?.mapId ?: cachedMapId.takeIf { it > 0 } ?: 2
        ioExecutor.execute {
            val tips = NativeCvBridge.fetchPinTips(pin.id, mapId).toMutableList()
            if (tips.isEmpty() && stopNote != null && (stopNote.note.isNotBlank() || stopNote.imgUrl.isNotBlank())) {
                tips.add(GuideTip(1, 1, "Route", stopNote.note, stopNote.imgUrl))
            }
            mainHandler.post {
                if (selectedPin?.id != pin.id) return@post
                activeTips = tips
                activeTipIdx = 0
                if (tips.isEmpty()) {
                    guideTipBtn?.text = "Tip 0/0"
                    guideNotesText?.text = when {
                        pin.isWaypoint -> "Teleport Waypoint / Landmark (${pin.name})."
                        else -> "No HoYoLAB guide note or community tips for this pin."
                    }
                    guideImageView?.visibility = View.GONE
                } else {
                    displayActiveTip()
                }
            }
        }
    }

    private fun displayActiveTip() {
        val pin = selectedPin ?: return
        val tip = activeTips.getOrNull(activeTipIdx) ?: return
        guideTipBtn?.text = "Tip ${activeTipIdx + 1}/${activeTips.size}"

        val headerPrefix = if (tip.author.isNotBlank() && activeTips.size > 1) {
            "[${tip.author}] "
        } else {
            ""
        }
        guideNotesText?.text = if (tip.text.isNotBlank()) {
            "$headerPrefix${tip.text}"
        } else {
            "${headerPrefix}Screenshot tip (${activeTipIdx + 1}/${activeTips.size})"
        }

        val url = tip.imageUrl
        if (url.isBlank()) {
            guideImageView?.visibility = View.GONE
            return
        }

        val expectedPinId = pin.id
        val expectedTipIdx = activeTipIdx
        ioExecutor.execute {
            val bytes = if (expectedTipIdx == 0) {
                NativeCvBridge.nativeGetPinGuideImage(expectedPinId)
                    ?: NativeCvBridge.nativeFetchGuideImageByUrl(url)
            } else {
                NativeCvBridge.nativeFetchGuideImageByUrl(url)
            }
            val bmp = if (bytes != null && bytes.isNotEmpty()) {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } else {
                null
            }
            mainHandler.post {
                if (selectedPin?.id != expectedPinId || activeTipIdx != expectedTipIdx) return@post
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
        smallMapView?.updateState(
            nextPose = p,
            nextMeta = cachedMapMeta,
            nextPins = nearbyPins,
            nextSelectedPinId = selectedPin?.id,
            nextUgOverlay = cachedUgOverlay,
            nextRoute = routeManager.activeRoute,
            nextRouteIdx = routeManager.currentIndex,
        )
        compassRoot?.updateState(
            nextPose = p,
            nextPin = selectedPin,
            locked = lockedPinId != null,
            nextRouteBadge = routeManager.progressBadge(),
            detour = routeManager.detourPin != null,
        )
        val floor = p?.floorName ?: "G"
        val lockIcon = if (manualFloorLocked) "🔒" else ""
        val confStr = if (p != null && p.hasValidCoords) {
            String.format("%.0f%%", p.confidence * 100.0)
        } else {
            "..."
        }
        mapHeaderText?.text = "$floor$lockIcon · $confStr"
        guideLockBtn?.text = if (lockedPinId != null) "🔓" else "🔒"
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
        val badge = buildString {
            if (lockedPinId != null) append("🔒 ")
            if (routeManager.detourPin != null) append("↪ ")
            else routeManager.progressBadge()?.let { append("$it ") }
        }
        guideHeaderText?.text = "$badge${pin.name} · $distText"
        guideDoneBtn?.isEnabled = true
        guideDoneBtn?.text = if (isDone) "Undo" else "✓ Done"
    }

    private fun updateHandleLabel() {
        val touchLocked = CaptureState.config.get().touchLockOverlays
        val isAutoHidden = autoHiddenForCutscene || autoHiddenForDomain
        val shown = overlaysVisible && (!isAutoHidden || manualOverrideAutoHide)

        // Update micro-tool row: show during active gameplay OR full-map auto-hide (for 1-tap Sync).
        handleToolRow?.visibility = if (overlaysVisible && !autoHiddenForDomain) View.VISIBLE else View.GONE
        handleCalSyncBtn?.text = if (autoHiddenForCutscene && !manualOverrideAutoHide) "↻" else "🎯"
        handleTouchLockBtn?.text = if (touchLocked) "🔒" else "👆"
        handleTouchLockBtn?.background = makeRoundedBg(
            Color.argb(215, if (touchLocked) 30 else 22, if (touchLocked) 48 else 27, if (touchLocked) 62 else 38),
            if (touchLocked) Color.argb(210, 120, 235, 255) else Color.argb(175, 211, 188, 142),
            12f,
        )

        val flash = handleFlashText
        if (flash != null && System.currentTimeMillis() < handleFlashUntilMs) {
            handleView?.text = flash
            handleView?.setTextColor(Color.rgb(120, 255, 165))
            return
        }
        val p = latestPose
        val dot = if (p != null && p.hasValidCoords && !isAutoHidden) "●" else "○"
        handleView?.text = when {
            autoHiddenForDomain && !autoHiddenForCutscene && !manualOverrideAutoHide -> "○ DOM"
            isAutoHidden && !manualOverrideAutoHide -> "○ AUTO"
            shown -> "$dot HIDE"
            else -> "$dot MAP"
        }
        handleView?.setTextColor(
            when {
                isAutoHidden && !manualOverrideAutoHide -> Color.argb(175, 190, 200, 220)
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
        private const val KEY_COMPASS_X = "compass_x"
        private const val KEY_COMPASS_Y = "compass_y"

        private const val DEFAULT_MAP_W = 204
        private const val DEFAULT_MAP_H = 186
        private const val MIN_MAP_W = 150
        private const val MAX_MAP_W = 460
        private const val MIN_MAP_H = 136
        private const val MAX_MAP_H = 440

        private const val DEFAULT_GUIDE_W = 312
        private const val DEFAULT_GUIDE_BODY_H = 190
        private const val MIN_GUIDE_W = 190
        private const val MAX_GUIDE_W = 680
        private const val MIN_GUIDE_BODY_H = 110
        private const val MAX_GUIDE_BODY_H = 560

        // Upstream `gh-app/src/tracking_loop.rs` cutscene / menu / loading-screen auto-hide constants
        private const val CUTSCENE_HIDE_STREAK = 3
        private const val DOMAIN_DARK_MIN_FRAC = 0.48
        private const val DOMAIN_DARK_HIDE_MS = 1_200L
        private const val DOMAIN_HIDE_DELAY_MS = 3_000L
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
