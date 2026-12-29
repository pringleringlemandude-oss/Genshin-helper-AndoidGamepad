package com.genshinhelper.odin.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.genshinhelper.odin.capture.CaptureState
import com.genshinhelper.odin.capture.CropConfig
import com.genshinhelper.odin.capture.ScreenCaptureService
import com.genshinhelper.odin.capture.SessionLogger
import com.genshinhelper.odin.cloud.AccountProfile
import com.genshinhelper.odin.cloud.AccountProfileStore
import com.genshinhelper.odin.cloud.HoYoLabCloudSync
import com.genshinhelper.odin.cv.NativeCvBridge
import com.genshinhelper.odin.input.HotkeyConfig
import com.genshinhelper.odin.input.LearnTarget
import com.genshinhelper.odin.input.OdinBackButtonService
import com.genshinhelper.odin.overlay.CollectedPinsStore
import com.genshinhelper.odin.overlay.PinFilterStore
import kotlin.concurrent.thread

/**
 * Landscape control panel for AYN Odin 2 Pro (1920x1080) — v0.6.6:
 * - On-device HoYoLAB map, submap, cave overlay & pin sync (rustls)
 * - Separate, drag-to-resize Small Map + 360° Compass Bar + Mini Guide overlays
 * - Full-Screen Map (M) Auto-Sync, Farming Routes, Main/Alt Profile Switcher & Opt-In Debug Log
 */
class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var mapDataText: TextView
    private lateinit var pinDataText: TextView
    private lateinit var cloudStatusText: TextView
    private lateinit var hotkeyStatusText: TextView
    private lateinit var coordsText: TextView
    private lateinit var telemetryText: TextView
    private lateinit var cropSummaryText: TextView
    private lateinit var previewView: CropPreviewView
    private lateinit var startStopButton: Button
    private lateinit var downloadMapButton: Button
    private lateinit var syncPinsButton: Button
    private lateinit var choosePinsButton: Button
    private lateinit var cloudLoginButton: Button
    private lateinit var cloudSyncNowButton: Button
    private lateinit var cloudSignOutButton: Button
    private lateinit var profileMainButton: Button
    private lateinit var profileAltButton: Button
    private lateinit var clearDoneButton: Button
    private lateinit var bindM1Button: Button
    private lateinit var bindM2Button: Button
    private lateinit var enableAccessibilityButton: Button
    private lateinit var upstreamChordsCheck: CheckBox
    private lateinit var smallMapCheck: CheckBox
    private lateinit var miniGuideCheck: CheckBox
    private lateinit var compassBarCheck: CheckBox
    private lateinit var autoHideCheck: CheckBox
    private lateinit var autoSyncFullMapCheck: CheckBox
    private lateinit var touchLockCheck: CheckBox
    private lateinit var debugCropCheck: CheckBox
    private lateinit var saveDebugLogCheck: CheckBox
    private lateinit var diagStatusText: TextView
    private lateinit var exportLogButton: Button
    private lateinit var clearLogButton: Button
    private lateinit var routeStatusText: TextView
    private lateinit var autoRouteButton: Button
    private lateinit var importRouteButton: Button
    private lateinit var stopRouteButton: Button
    private lateinit var xValueText: TextView
    private lateinit var yValueText: TextView
    private lateinit var sizeValueText: TextView
    private lateinit var fpsValueText: TextView

    private lateinit var collectedStore: CollectedPinsStore
    private var config: CropConfig = CropConfig()
    private val uiHandler = Handler(Looper.getMainLooper())

    private val stateListener: () -> Unit = {
        runOnUiThread { refreshUi() }
    }

    private val syncProgressPoller = object : Runnable {
        override fun run() {
            if (!CaptureState.isSyncingData.get()) return
            if (NativeCvBridge.isLoaded) {
                CaptureState.syncStatusText.set(NativeCvBridge.nativeSyncProgress())
                refreshUi()
            }
            uiHandler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        collectedStore = CollectedPinsStore(this)
        HotkeyConfig.load(this)
        config = CropConfig.load(this)
        CaptureState.config.set(config)

        HotkeyConfig.onLearnCompleted = { target, binding ->
            runOnUiThread {
                val label = if (target == LearnTarget.MARK_DONE_M1) "M1 (Mark Done)" else "M2 (Next Pin)"
                Toast.makeText(this, "Bound $label -> ${binding.formatLabel()}", Toast.LENGTH_SHORT).show()
                refreshUi()
            }
        }

        setContentView(buildLayout())
        requestNotificationPermissionIfNeeded()
        checkLocalDataAsync()
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        CaptureState.addListener(stateListener)
        checkLocalDataAsync()
        refreshUi()
    }

    override fun onPause() {
        CaptureState.removeListener(stateListener)
        uiHandler.removeCallbacks(syncProgressPoller)
        HotkeyConfig.learningTarget.set(LearnTarget.NONE)
        super.onPause()
    }

    override fun onDestroy() {
        HotkeyConfig.onLearnCompleted = null
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (HotkeyConfig.learningTarget.get() != LearnTarget.NONE) {
            if (HotkeyConfig.tryCaptureForLearning(this, event)) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun appDataBaseDir(): String = (getExternalFilesDir(null) ?: filesDir).absolutePath

    private fun checkLocalDataAsync() {
        if (!NativeCvBridge.isLoaded || CaptureState.isSyncingData.get()) return
        val dir = appDataBaseDir()
        thread(name = "CheckMapData") {
            val ready = NativeCvBridge.nativeHasMapData(dir)
            val pinsCached = NativeCvBridge.nativeHasCachedPins(dir, 2)
            CaptureState.mapDataReady.set(ready)
            CaptureState.pinsSynced.set(pinsCached)
            CaptureState.syncStatusText.set(
                if (ready) "Map data READY on device" else "Map data NOT downloaded — tap 'Download Map Data'",
            )
            if (pinsCached && !CaptureState.isSyncingPins.get()) {
                CaptureState.pinSyncStatusText.set("HoYoLAB Teyvat pins cached locally")
            }
            runOnUiThread { refreshUi() }
        }
    }

    private fun startMapDataDownload() {
        if (!NativeCvBridge.isLoaded) return
        if (!CaptureState.isSyncingData.compareAndSet(false, true)) return

        val dir = appDataBaseDir()
        CaptureState.syncStatusText.set("Connecting to HoYoLAB public map API...")
        refreshUi()
        uiHandler.post(syncProgressPoller)

        thread(name = "HoYoLABMapSync") {
            val result = try {
                NativeCvBridge.nativeSyncMapData(dir)
            } catch (t: Throwable) {
                "ERR: ${t.message}"
            }
            val ready = NativeCvBridge.nativeHasMapData(dir)
            CaptureState.mapDataReady.set(ready)
            CaptureState.isSyncingData.set(false)
            CaptureState.syncStatusText.set(
                if (result == "OK" && ready) "Map data downloaded & verified!" else "Download error: $result",
            )
            runOnUiThread {
                uiHandler.removeCallbacks(syncProgressPoller)
                refreshUi()
                if (ready && CaptureState.isRunning.get()) {
                    startService(
                        Intent(this, ScreenCaptureService::class.java)
                            .setAction(ScreenCaptureService.ACTION_INIT_TRACKER),
                    )
                }
            }
        }
    }

    private fun buildLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.rgb(15, 18, 26))
            setPadding(24, 14, 24, 14)
        }

        val leftScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.25f)
        }
        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 20, 0)
        }

        val title = TextView(this).apply {
            text = "Genshin Helper — Android (v1.0.0)"
            textSize = 18f
            setTextColor(Color.rgb(245, 224, 175))
        }
        leftCol.addView(title)

        val rustStatus = TextView(this).apply {
            text = "Rust CV: ${NativeCvBridge.statusSummary()}"
            textSize = 11f
            setTextColor(
                if (NativeCvBridge.isLoaded) Color.rgb(120, 235, 160) else Color.rgb(255, 120, 120),
            )
            setPadding(0, 2, 0, 2)
        }
        leftCol.addView(rustStatus)

        mapDataText = TextView(this).apply {
            textSize = 11.5f
            setPadding(0, 2, 0, 1)
        }
        leftCol.addView(mapDataText)

        pinDataText = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.rgb(165, 215, 250))
            setPadding(0, 0, 0, 4)
        }
        leftCol.addView(pinDataText)

        statusText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.rgb(200, 220, 245))
            setPadding(0, 0, 0, 6)
        }
        leftCol.addView(statusText)

        // Primary action row
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        startStopButton = makeButton("Start Overlay") {
            if (CaptureState.isRunning.get()) {
                startService(Intent(this, ScreenCaptureService::class.java).setAction(ScreenCaptureService.ACTION_STOP))
            } else {
                if (!Settings.canDrawOverlays(this)) {
                    requestOverlayPermission()
                }
                requestScreenCapture()
            }
        }
        downloadMapButton = makeButton("Download Map Data") {
            startMapDataDownload()
        }
        syncPinsButton = makeButton("Sync Pins") {
            if (!CaptureState.isRunning.get()) {
                Toast.makeText(this, "Tap 'Start Overlay' first — pins also auto-sync on start!", Toast.LENGTH_LONG).show()
            } else {
                startService(Intent(this, ScreenCaptureService::class.java).setAction(ScreenCaptureService.ACTION_SYNC_PINS))
            }
        }
        choosePinsButton = makeButton("Choose Pins...") {
            val intent = Intent(this, PinPickerActivity::class.java).apply {
                putExtra(PinPickerActivity.EXTRA_MAP_ID, CaptureState.latestPose.get()?.mapId ?: 2)
            }
            startActivityForResult(intent, REQ_PIN_PICKER)
        }
        actionRow.addView(startStopButton)
        actionRow.addView(downloadMapButton)
        actionRow.addView(syncPinsButton)
        actionRow.addView(choosePinsButton)
        leftCol.addView(actionRow)

        // Overlay toggles
        val toggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 6, 0, 2)
        }
        smallMapCheck = CheckBox(this).apply {
            text = "Small Map"
            textSize = 11.5f
            setTextColor(Color.rgb(225, 232, 245))
            isChecked = config.showSmallMap
            setOnCheckedChangeListener { _, checked ->
                updateConfig(config.copy(showSmallMap = checked))
                notifyOverlayConfigChanged()
            }
        }
        miniGuideCheck = CheckBox(this).apply {
            text = "Mini Guide"
            textSize = 11.5f
            setTextColor(Color.rgb(225, 232, 245))
            isChecked = config.showMiniGuide
            setPadding(10, 0, 0, 0)
            setOnCheckedChangeListener { _, checked ->
                updateConfig(config.copy(showMiniGuide = checked))
                notifyOverlayConfigChanged()
            }
        }
        compassBarCheck = CheckBox(this).apply {
            text = "360° Compass"
            textSize = 11.5f
            setTextColor(Color.rgb(130, 235, 255))
            isChecked = config.showCompassBar
            setPadding(10, 0, 0, 0)
            setOnCheckedChangeListener { _, checked ->
                updateConfig(config.copy(showCompassBar = checked))
                notifyOverlayConfigChanged()
            }
        }
        autoHideCheck = CheckBox(this).apply {
            text = "Auto-Hide"
            textSize = 11.5f
            setTextColor(Color.rgb(225, 232, 245))
            isChecked = config.autoHideInCutscenes
            setPadding(10, 0, 0, 0)
            setOnCheckedChangeListener { _, checked ->
                updateConfig(config.copy(autoHideInCutscenes = checked))
                notifyOverlayConfigChanged()
            }
        }
        autoSyncFullMapCheck = CheckBox(this).apply {
            text = "Full-Map Sync"
            textSize = 11.5f
            setTextColor(Color.rgb(155, 240, 185))
            isChecked = config.autoSyncFullMap
            setPadding(10, 0, 0, 0)
            setOnCheckedChangeListener { _, checked ->
                updateConfig(config.copy(autoSyncFullMap = checked))
                notifyOverlayConfigChanged()
            }
        }
        touchLockCheck = CheckBox(this).apply {
            text = "Touch-Lock"
            textSize = 11.5f
            setTextColor(Color.rgb(252, 211, 77))
            isChecked = config.touchLockOverlays
            setPadding(10, 0, 0, 0)
            setOnCheckedChangeListener { _, checked ->
                updateConfig(config.copy(touchLockOverlays = checked))
                notifyOverlayConfigChanged()
            }
        }
        debugCropCheck = CheckBox(this).apply {
            text = "Debug"
            textSize = 11.5f
            setTextColor(Color.rgb(175, 190, 210))
            isChecked = config.showDebugCropOverlay
            setPadding(10, 0, 0, 0)
            setOnCheckedChangeListener { _, checked ->
                updateConfig(config.copy(showDebugCropOverlay = checked))
                notifyOverlayConfigChanged()
            }
        }
        toggleRow.addView(smallMapCheck)
        toggleRow.addView(miniGuideCheck)
        toggleRow.addView(compassBarCheck)
        toggleRow.addView(autoHideCheck)
        toggleRow.addView(autoSyncFullMapCheck)
        toggleRow.addView(touchLockCheck)
        toggleRow.addView(debugCropCheck)
        leftCol.addView(toggleRow)

        // HoYoLAB Cloud Sync card (two-way PC <-> Odin 2 pin sync)
        val cloudBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(22, 32, 46))
            setPadding(10, 8, 10, 8)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                setMargins(0, 4, 0, 6)
            }
        }
        cloudStatusText = TextView(this).apply {
            textSize = 11.5f
            setTextColor(Color.rgb(252, 211, 77))
            setPadding(0, 0, 0, 4)
        }
        cloudBox.addView(cloudStatusText)

        // 1-Tap Account Profile Switcher (Main vs Alt — separate HoYoLAB cookies & local pins!)
        val profileRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 4)
        }
        profileMainButton = makeButton("Main") { switchAccountProfile(AccountProfile.MAIN) }
        profileAltButton = makeButton("Alt") { switchAccountProfile(AccountProfile.ALT) }
        profileRow.addView(profileMainButton)
        profileRow.addView(profileAltButton)
        cloudBox.addView(profileRow)

        val cloudRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        cloudLoginButton = makeButton("Sign in to HoYoLAB") {
            startActivityForResult(Intent(this, HoYoLabLoginActivity::class.java), REQ_HOYOLAB_LOGIN)
        }
        cloudSyncNowButton = makeButton("Sync Cloud Now") {
            syncHoYoLabCloudNow()
        }
        cloudSignOutButton = makeButton("Sign Out") {
            HoYoLabCloudSync.signOut(this)
            Toast.makeText(this, "Signed out of HoYoLAB Cloud", Toast.LENGTH_SHORT).show()
            refreshUi()
        }
        cloudRow.addView(cloudLoginButton)
        cloudRow.addView(cloudSyncNowButton)
        cloudRow.addView(cloudSignOutButton)
        cloudBox.addView(cloudRow)
        leftCol.addView(cloudBox)

        // Farming Routes card (1-click TSP Auto-Route + PC .ghroute.json import)
        val routeBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(20, 34, 42))
            setPadding(10, 8, 10, 8)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                setMargins(0, 2, 0, 6)
            }
        }
        routeStatusText = TextView(this).apply {
            textSize = 11.5f
            setTextColor(Color.rgb(130, 235, 255))
            setPadding(0, 0, 0, 4)
        }
        routeBox.addView(routeStatusText)
        val routeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        autoRouteButton = makeButton("Auto-Route Nearby") {
            if (!CaptureState.isRunning.get()) {
                Toast.makeText(this, "Tap 'Start Overlay' first!", Toast.LENGTH_SHORT).show()
            } else {
                startService(
                    Intent(this, ScreenCaptureService::class.java)
                        .setAction(ScreenCaptureService.ACTION_START_AUTO_ROUTE),
                )
            }
        }
        importRouteButton = makeButton("Import .ghroute.json") {
            if (!CaptureState.isRunning.get()) {
                Toast.makeText(this, "Tap 'Start Overlay' first!", Toast.LENGTH_SHORT).show()
            } else {
                val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                startActivityForResult(pick, REQ_IMPORT_ROUTE)
            }
        }
        stopRouteButton = makeButton("Stop Route") {
            if (CaptureState.isRunning.get()) {
                startService(
                    Intent(this, ScreenCaptureService::class.java)
                        .setAction(ScreenCaptureService.ACTION_STOP_ROUTE),
                )
            }
        }
        routeRow.addView(autoRouteButton)
        routeRow.addView(importRouteButton)
        routeRow.addView(stopRouteButton)
        routeBox.addView(routeRow)
        leftCol.addView(routeBox)

        // Odin 2 Pro M1/M2 Back Buttons card
        val hotkeyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(24, 30, 44))
            setPadding(10, 8, 10, 8)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                setMargins(0, 4, 0, 6)
            }
        }
        hotkeyStatusText = TextView(this).apply {
            textSize = 11.5f
            setTextColor(Color.rgb(252, 211, 77))
            setPadding(0, 0, 0, 4)
        }
        hotkeyBox.addView(hotkeyStatusText)

        val hkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        bindM1Button = makeButton("Bind M1 (Mark)") {
            HotkeyConfig.learningTarget.set(LearnTarget.MARK_DONE_M1)
            refreshUi()
            Toast.makeText(this, "Press your Left Back Button (M1) now...", Toast.LENGTH_SHORT).show()
        }
        bindM2Button = makeButton("Bind M2 (Next)") {
            HotkeyConfig.learningTarget.set(LearnTarget.NEXT_PIN_M2)
            refreshUi()
            Toast.makeText(this, "Press your Right Back Button (M2) now...", Toast.LENGTH_SHORT).show()
        }
        enableAccessibilityButton = makeButton("Enable Key Service") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(
                this,
                "Enable 'Genshin Helper Gamepad Hotkeys' under Installed / Downloaded Apps",
                Toast.LENGTH_LONG,
            ).show()
        }
        hkRow.addView(bindM1Button)
        hkRow.addView(bindM2Button)
        hkRow.addView(enableAccessibilityButton)
        hotkeyBox.addView(hkRow)

        upstreamChordsCheck = CheckBox(this).apply {
            text = "Gamepad Chords (No Y/Burst!): R3+X Mark · R3+B Undo · R3+RB Next · R3+LB Lock · R3+A Tip · L3+A Floor · L3+B Guide · L3+X Detour · L3+RB Map · L3+LB Hide"
            textSize = 10f
            setTextColor(Color.rgb(210, 225, 245))
            isChecked = HotkeyConfig.upstreamChordsEnabled.get()
            setPadding(0, 4, 0, 0)
            setOnCheckedChangeListener { _, checked ->
                HotkeyConfig.setUpstreamChordsEnabled(this@MainActivity, checked)
                refreshUi()
            }
        }
        hotkeyBox.addView(upstreamChordsCheck)

        val hkTip = TextView(this).apply {
            text = "Works with Xbox / PS4 / PS5 / GameSir / Backbone controllers (R3/L3 chords) + optional rear paddles (M1/M2)."
            textSize = 10f
            setTextColor(Color.rgb(160, 175, 200))
            setPadding(0, 2, 0, 0)
        }
        hotkeyBox.addView(hkTip)
        leftCol.addView(hotkeyBox)

        // Live coordinate box
        coordsText = TextView(this).apply {
            textSize = 11.5f
            setTextColor(Color.rgb(145, 255, 175))
            setBackgroundColor(Color.rgb(22, 30, 42))
            setPadding(10, 6, 10, 6)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                setMargins(0, 2, 0, 6)
            }
        }
        leftCol.addView(coordsText)

        // Calibration rows
        val (xRow, xVal) = buildStepperRow("Crop X (px)", -5, -1, 1, 5) { delta ->
            updateConfig(config.copy(cropX = config.cropX + delta))
        }
        xValueText = xVal
        leftCol.addView(xRow)

        val (yRow, yVal) = buildStepperRow("Crop Y (px)", -5, -1, 1, 5) { delta ->
            updateConfig(config.copy(cropY = config.cropY + delta))
        }
        yValueText = yVal
        leftCol.addView(yRow)

        val (sRow, sVal) = buildStepperRow("Crop Size (px)", -10, -2, 2, 10) { delta ->
            updateConfig(config.copy(cropSize = config.cropSize + delta))
        }
        sizeValueText = sVal
        leftCol.addView(sRow)

        val (fRow, fVal) = buildStepperRow("Capture FPS", -5, -1, 1, 5) { delta ->
            updateConfig(config.copy(targetFps = config.targetFps + delta))
        }
        fpsValueText = fVal
        leftCol.addView(fRow)

        val footerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 6, 0, 0)
        }
        val autoCalBtn = makeButton("🎯 Auto-Calibrate") {
            if (!CaptureState.isRunning.get()) {
                Toast.makeText(
                    this,
                    "Tap 'Start Overlay', switch into Genshin open-world, then tap 🎯 on the right edge pill!",
                    Toast.LENGTH_LONG,
                ).show()
            } else {
                Toast.makeText(
                    this,
                    "Switch to Genshin open-world and tap 🎯 on the right edge pill (calibrating in 3s...)",
                    Toast.LENGTH_LONG,
                ).show()
                uiHandler.postDelayed({
                    if (CaptureState.isRunning.get()) {
                        startService(
                            Intent(this, ScreenCaptureService::class.java)
                                .setAction(ScreenCaptureService.ACTION_AUTO_CALIBRATE),
                        )
                    }
                }, 3_000L)
            }
        }
        val resetBtn = makeButton("Reset Crop") {
            val (sw, sh) = CropConfig.detectLandscapeScreenSize(this)
            val def = CropConfig.defaultForScreen(sw, sh)
            updateConfig(
                config.copy(
                    cropX = def.cropX,
                    cropY = def.cropY,
                    cropSize = def.cropSize,
                    targetFps = CropConfig.DEFAULT_TARGET_FPS,
                ),
            )
            notifyOverlayConfigChanged()
        }
        val resetLayoutBtn = makeButton("Reset Layout") {
            getSharedPreferences("genshin_helper_odin_overlay_pos", MODE_PRIVATE)
                .edit()
                .clear()
                .apply()
            if (CaptureState.isRunning.get()) {
                startService(
                    Intent(this, ScreenCaptureService::class.java)
                        .setAction(ScreenCaptureService.ACTION_RESET_OVERLAY_LAYOUT),
                )
            }
            Toast.makeText(this, "Reset Small Map, Guide & Compass to screen defaults", Toast.LENGTH_SHORT).show()
        }
        clearDoneButton = makeButton("Clear Collected (0)") {
            collectedStore.clearAll()
            if (CaptureState.isRunning.get()) {
                startService(
                    Intent(this, ScreenCaptureService::class.java)
                        .setAction(ScreenCaptureService.ACTION_CLEAR_COLLECTED),
                )
            }
            refreshUi()
        }
        footerRow.addView(autoCalBtn)
        footerRow.addView(resetBtn)
        footerRow.addView(resetLayoutBtn)
        footerRow.addView(clearDoneButton)
        leftCol.addView(footerRow)

        // Privacy-first Diagnostics card (RAM-only by default; opt-in disk log + Export / Clear)
        val diagBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(22, 27, 38))
            setPadding(10, 8, 10, 8)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                setMargins(0, 6, 0, 4)
            }
        }
        diagStatusText = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.rgb(175, 200, 225))
            setPadding(0, 0, 0, 4)
        }
        diagBox.addView(diagStatusText)

        val diagRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        saveDebugLogCheck = CheckBox(this).apply {
            text = "Save Debug Log"
            textSize = 11f
            setTextColor(Color.rgb(215, 225, 240))
            isChecked = config.saveDebugLog
            setOnCheckedChangeListener { _, checked ->
                updateConfig(config.copy(saveDebugLog = checked))
                Toast.makeText(
                    this@MainActivity,
                    if (checked) {
                        "Opt-in disk logging ON (files/logs/session.log — zero cookies/UIDs)"
                    } else {
                        "Disk logging OFF (RAM-only ring buffer)"
                    },
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        exportLogButton = makeButton("Export Log") {
            val file = SessionLogger.exportBugReport(this, "v1.0.0")
            if (file != null) {
                Toast.makeText(
                    this,
                    "Saved scrubbed report: logs/${file.name}",
                    Toast.LENGTH_LONG,
                ).show()
            } else {
                Toast.makeText(this, "Could not write diagnostic report", Toast.LENGTH_SHORT).show()
            }
            refreshUi()
        }
        clearLogButton = makeButton("Clear Log") {
            val removed = SessionLogger.clearLogs(this)
            Toast.makeText(
                this,
                "Cleared RAM log & deleted $removed file(s)",
                Toast.LENGTH_SHORT,
            ).show()
            refreshUi()
        }
        diagRow.addView(saveDebugLogCheck)
        diagRow.addView(exportLogButton)
        diagRow.addView(clearLogButton)
        diagBox.addView(diagRow)
        leftCol.addView(diagBox)

        leftScroll.addView(leftCol)
        root.addView(leftScroll)

        // Right side: Live minimap crop preview + telemetry
        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.75f)
            setBackgroundColor(Color.rgb(22, 27, 38))
            setPadding(12, 10, 12, 10)
        }

        cropSummaryText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.rgb(130, 235, 255))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 6)
        }
        rightCol.addView(cropSummaryText)

        previewView = CropPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        rightCol.addView(previewView)

        telemetryText = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.rgb(190, 205, 225))
            gravity = Gravity.CENTER
            setPadding(0, 6, 0, 0)
        }
        rightCol.addView(telemetryText)

        root.addView(rightCol)
        return root
    }

    private fun syncHoYoLabCloudNow() {
        if (!HoYoLabCloudSync.isSignedIn(this)) {
            Toast.makeText(this, "Tap 'Sign in to HoYoLAB' first", Toast.LENGTH_SHORT).show()
            return
        }
        cloudSyncNowButton.isEnabled = false
        cloudStatusText.text = "HoYoLAB Cloud: Pulling your marked pins from PC/cloud..."
        thread(name = "ManualHoYoLabPull") {
            val pull = HoYoLabCloudSync.pullMarkedPins(this, listOf(2))
            if (pull.ok) {
                collectedStore.reloadFromDisk()
                collectedStore.replaceAll(pull.markedPinIds)
                if (CaptureState.isRunning.get()) {
                    startService(
                        Intent(this, ScreenCaptureService::class.java)
                            .setAction(ScreenCaptureService.ACTION_CLOUD_PULL),
                    )
                }
            }
            runOnUiThread {
                cloudSyncNowButton.isEnabled = true
                Toast.makeText(
                    this,
                    if (pull.ok) pull.message else "Cloud sync failed: ${pull.message}",
                    Toast.LENGTH_LONG,
                ).show()
                refreshUi()
            }
        }
    }

    private fun switchAccountProfile(profile: AccountProfile) {
        if (AccountProfileStore.active(this) == profile) return
        AccountProfileStore.setActive(this, profile)
        collectedStore.reloadFromDisk()
        if (CaptureState.isRunning.get()) {
            startService(
                Intent(this, ScreenCaptureService::class.java)
                    .setAction(ScreenCaptureService.ACTION_PROFILE_SWITCHED),
            )
        }
        Toast.makeText(
            this,
            "Switched to ${profile.label} profile (${collectedStore.count()} marked pins)",
            Toast.LENGTH_SHORT,
        ).show()
        refreshUi()
    }

    private fun notifyOverlayConfigChanged() {
        if (CaptureState.isRunning.get()) {
            startService(
                Intent(this, ScreenCaptureService::class.java)
                    .setAction(ScreenCaptureService.ACTION_UPDATE_OVERLAY),
            )
        }
    }

    private fun buildStepperRow(
        label: String,
        bigMinus: Int,
        smallMinus: Int,
        smallPlus: Int,
        bigPlus: Int,
        onDelta: (Int) -> Unit,
    ): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 2, 0, 2)
        }
        val labelView = TextView(this).apply {
            text = label
            textSize = 11f
            setTextColor(Color.rgb(215, 222, 235))
            layoutParams = LinearLayout.LayoutParams(115, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val valueView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.rgb(252, 211, 77))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(52, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        row.addView(labelView)
        row.addView(makeSmallButton(bigMinus.toString()) { onDelta(bigMinus) })
        row.addView(makeSmallButton(smallMinus.toString()) { onDelta(smallMinus) })
        row.addView(valueView)
        row.addView(makeSmallButton("+$smallPlus") { onDelta(smallPlus) })
        row.addView(makeSmallButton("+$bigPlus") { onDelta(bigPlus) })
        return row to valueView
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                setMargins(0, 0, 8, 0)
            }
        }
    }

    private fun makeSmallButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 10.5f
            isAllCaps = false
            minimumWidth = 0
            minWidth = 50
            setPadding(7, 2, 7, 2)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                setMargins(3, 0, 3, 0)
            }
        }
    }

    private fun updateConfig(next: CropConfig) {
        val stats = CaptureState.stats.get()
        val (dw, dh) = CropConfig.detectLandscapeScreenSize(this)
        val w = if (stats.captureWidth > 0) stats.captureWidth else dw
        val h = if (stats.captureHeight > 0) stats.captureHeight else dh
        config = next.clamped(w, h)
        CropConfig.save(this, config, w, h)
        CaptureState.config.set(config)
        refreshUi()
    }

    private fun refreshUi() {
        val running = CaptureState.isRunning.get()
        val syncing = CaptureState.isSyncingData.get()
        val dataReady = CaptureState.mapDataReady.get()
        val stats = CaptureState.stats.get()
        val pose = CaptureState.latestPose.get()

        downloadMapButton.isEnabled = !syncing
        downloadMapButton.text = when {
            syncing -> "Downloading..."
            dataReady -> "Refresh Map"
            else -> "Download Map Data"
        }

        syncPinsButton.isEnabled = running && !CaptureState.isSyncingPins.get()
        syncPinsButton.text = if (CaptureState.isSyncingPins.get()) "Syncing Pins..." else "Sync Pins"
        choosePinsButton.text = "Pins: ${PinFilterStore.activeShortLabel(this)}"

        mapDataText.text = "Map Data: ${CaptureState.syncStatusText.get()}"
        mapDataText.setTextColor(
            when {
                syncing -> Color.rgb(130, 220, 255)
                dataReady -> Color.rgb(120, 235, 160)
                else -> Color.rgb(252, 211, 77)
            },
        )
        pinDataText.text = "Pins: ${CaptureState.pinSyncStatusText.get()}"

        // HoYoLAB Cloud Sync + Main / Alt Profile Switcher status
        val activeProfile = AccountProfileStore.active(this)
        val mainSigned = HoYoLabCloudSync.isSignedIn(this, AccountProfile.MAIN)
        val altSigned = HoYoLabCloudSync.isSignedIn(this, AccountProfile.ALT)
        profileMainButton.text = buildString {
            append(if (activeProfile == AccountProfile.MAIN) "● Main" else "○ Main")
            if (mainSigned) append(" (${HoYoLabCloudSync.uidHint(this@MainActivity, AccountProfile.MAIN)})")
        }
        profileAltButton.text = buildString {
            append(if (activeProfile == AccountProfile.ALT) "● Alt" else "○ Alt")
            if (altSigned) append(" (${HoYoLabCloudSync.uidHint(this@MainActivity, AccountProfile.ALT)})")
        }
        profileMainButton.setTextColor(
            if (activeProfile == AccountProfile.MAIN) Color.rgb(120, 250, 165) else Color.rgb(185, 195, 215),
        )
        profileAltButton.setTextColor(
            if (activeProfile == AccountProfile.ALT) Color.rgb(120, 250, 165) else Color.rgb(185, 195, 215),
        )

        val signedIn = HoYoLabCloudSync.isSignedIn(this, activeProfile)
        cloudStatusText.text = if (signedIn) {
            "[${activeProfile.label}] HoYoLAB Cloud (ON): ${HoYoLabCloudSync.lastSyncText(this, activeProfile)}"
        } else {
            "[${activeProfile.label}] HoYoLAB Cloud (OFF): Local marks only — sign in to sync ${activeProfile.label} with PC"
        }
        cloudStatusText.setTextColor(
            if (signedIn) Color.rgb(120, 235, 160) else Color.rgb(252, 211, 77),
        )
        cloudLoginButton.text = if (signedIn) "Re-Sign ${activeProfile.label}" else "Sign in (${activeProfile.label})"
        cloudSyncNowButton.isEnabled = signedIn
        cloudSignOutButton.isEnabled = signedIn

        // Back button hotkey status
        val svcEnabled = OdinBackButtonService.isEnabledInSettings(this)
        val learning = HotkeyConfig.learningTarget.get()
        val m1Label = HotkeyConfig.m1MarkDone.get().formatLabel()
        val m2Label = HotkeyConfig.m2NextPin.get().formatLabel()
        hotkeyStatusText.text = when (learning) {
            LearnTarget.MARK_DONE_M1 -> "LISTENING: Press Left Back Button (M1) now..."
            LearnTarget.NEXT_PIN_M2 -> "LISTENING: Press Right Back Button (M2) now..."
            LearnTarget.NONE ->
                "Gamepad Hotkeys (${if (svcEnabled) "ACTIVE" else "OFF"}): M1[Mark]=$m1Label | M2[Next]=$m2Label"
        }
        hotkeyStatusText.setTextColor(
            when {
                learning != LearnTarget.NONE -> Color.rgb(130, 235, 255)
                svcEnabled -> Color.rgb(120, 235, 160)
                else -> Color.rgb(252, 211, 77)
            },
        )
        bindM1Button.text = if (learning == LearnTarget.MARK_DONE_M1) "Press M1..." else "Bind M1 (Mark)"
        bindM2Button.text = if (learning == LearnTarget.NEXT_PIN_M2) "Press M2..." else "Bind M2 (Next)"
        enableAccessibilityButton.text = if (svcEnabled) "Key Service: ON" else "Enable Key Service"

        startStopButton.text = if (running) "Stop Overlay" else "Start Overlay"
        statusText.text = when {
            running && CaptureState.trackerReady.get() ->
                "Overlay: ACTIVE — drag headers to move, drag ⤡ corners to resize!"
            running ->
                "Overlay: RUNNING (download map data to enable CV tracking)"
            else ->
                "Overlay: STOPPED — tip: tap 'Start Overlay' BEFORE launching Genshin so Android doesn't reload the game"
        }

        coordsText.text = pose?.formatCompact()
            ?: "Live Coords: Waiting for Genshin minimap..."
        routeStatusText.text = "Route: ${CaptureState.routeStatusText.get()}"

        collectedStore.reloadFromDisk()
        clearDoneButton.text = "Clear Collected (${collectedStore.count()})"

        val ramEvents = SessionLogger.bufferedEventCount()
        val diskKb = SessionLogger.diskLogBytes(this) / 1024L
        diagStatusText.text = if (config.saveDebugLog) {
            "Diagnostics: Disk Log ON (RAM: $ramEvents events · Disk: ${diskKb} KB · zero cookies/UIDs)"
        } else {
            "Diagnostics: RAM-only ($ramEvents events · Disk: OFF${if (diskKb > 0) ", ${diskKb} KB saved" else ""})"
        }

        config = CaptureState.config.get()
        if (touchLockCheck.isChecked != config.touchLockOverlays) {
            touchLockCheck.isChecked = config.touchLockOverlays
        }

        xValueText.text = config.cropX.toString()
        yValueText.text = config.cropY.toString()
        sizeValueText.text = config.cropSize.toString()
        fpsValueText.text = config.targetFps.toString()

        cropSummaryText.text = "Crop: (${config.cropX}, ${config.cropY}) ${config.cropSize}x${config.cropSize} px"
        val (dispW, dispH) = CropConfig.detectLandscapeScreenSize(this)
        telemetryText.text = if (running) {
            String.format(
                "%dx%d | %.1f FPS | Crop %.2f ms | Frames %d",
                stats.captureWidth,
                stats.captureHeight,
                stats.actualFps,
                stats.lastCropMs,
                stats.frameCount,
            )
        } else {
            "Screen: ${dispW}x${dispH} — tap 🎯 on edge pill in-game to Auto-Calibrate"
        }

        previewView.updateBitmap(CaptureState.latestCropBitmap.get(), guides = true)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        }
    }

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        startActivity(intent)
        Toast.makeText(
            this,
            "Enable 'Display over other apps' for Genshin Helper",
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun requestScreenCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
    }

    @Deprecated("Using framework Activity result API to avoid AndroidX overhead")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                val intent = ScreenCaptureService.createStartIntent(this, resultCode, data)
                startForegroundService(intent)
            } else {
                Toast.makeText(this, "Screen capture permission was canceled", Toast.LENGTH_SHORT).show()
            }
        } else if (requestCode == REQ_HOYOLAB_LOGIN && resultCode == RESULT_OK) {
            collectedStore.reloadFromDisk()
            if (CaptureState.isRunning.get()) {
                startService(
                    Intent(this, ScreenCaptureService::class.java)
                        .setAction(ScreenCaptureService.ACTION_CLOUD_PULL),
                )
            }
            refreshUi()
        } else if (requestCode == REQ_PIN_PICKER && resultCode == RESULT_OK) {
            if (CaptureState.isRunning.get()) {
                startService(
                    Intent(this, ScreenCaptureService::class.java)
                        .setAction(ScreenCaptureService.ACTION_REFRESH_FILTER),
                )
            }
            refreshUi()
        } else if (requestCode == REQ_IMPORT_ROUTE && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri != null && CaptureState.isRunning.get()) {
                try {
                    val raw = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    if (!raw.isNullOrBlank()) {
                        startService(
                            Intent(this, ScreenCaptureService::class.java)
                                .setAction(ScreenCaptureService.ACTION_IMPORT_ROUTE_JSON)
                                .putExtra(ScreenCaptureService.EXTRA_ROUTE_JSON, raw),
                        )
                    }
                } catch (t: Throwable) {
                    Toast.makeText(this, "Could not read route file: ${t.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    companion object {
        private const val REQ_MEDIA_PROJECTION = 1001
        private const val REQ_NOTIFICATIONS = 1002
        private const val REQ_HOYOLAB_LOGIN = 1003
        private const val REQ_PIN_PICKER = 1004
        private const val REQ_IMPORT_ROUTE = 1005
    }
}
