package com.genshinhelper.odin.capture

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.genshinhelper.odin.cloud.HoYoLabCloudSync
import com.genshinhelper.odin.cv.NativeCvBridge
import com.genshinhelper.odin.overlay.CollectedPinsStore
import com.genshinhelper.odin.overlay.OverlayManager
import com.genshinhelper.odin.ui.CropPreviewView
import com.genshinhelper.odin.ui.MainActivity
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Android 13 foreground service (`foregroundServiceType="mediaProjection"`) that:
 * 1. Captures the display at ~10 FPS (configurable 5-15 FPS)
 * 2. Extracts ONLY the calibrated top-left minimap crop box (zero full-screen copy)
 * 3. Sends the cropped Bitmap zero-copy into Rust via JNI (`AndroidBitmap_lockPixels`)
 * 4. Feeds live coordinates to the right-side Small Map + collapsible Mini Guide overlays
 *    and logs real-time pose updates to `adb logcat -s GenshinCoords`
 */
class ScreenCaptureService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var cvThread: HandlerThread? = null
    private var cvHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var captureWidth: Int = 1920
    private var captureHeight: Int = 1080
    private var lastAcceptedFrameNs: Long = 0L
    private var fpsWindowStartNs: Long = 0L
    private var fpsWindowFrames: Int = 0
    private var measuredFps: Double = 0.0
    private var totalFrames: Long = 0L

    private var cropRowBytes: ByteArray = ByteArray(0)
    private var cropPixels: IntArray = IntArray(0)
    private var cropBuffers: Array<Bitmap?> = arrayOfNulls(3)
    private var cropBufferIndex: Int = 0
    private var allocatedCropSize: Int = 0

    private val cvBusy = AtomicBoolean(false)
    private var cvInputBitmap: Bitmap? = null
    private var lastLogcatNs: Long = 0L

    // Milestone 4: Floating Small Map + collapsible Mini Guide overlays (right side)
    private var overlayManager: OverlayManager? = null

    // Optional Milestone 2/3 debug crop preview overlay (off by default)
    private var windowManager: WindowManager? = null
    private var debugOverlayRoot: LinearLayout? = null
    private var debugPreview: CropPreviewView? = null
    private var debugLabel: TextView? = null
    private var debugCoordsLabel: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCaptureAndSelf()
                return START_NOT_STICKY
            }

            ACTION_UPDATE_OVERLAY -> {
                mainHandler.post {
                    overlayManager?.syncVisibility()
                    syncDebugCropOverlay()
                }
                return START_NOT_STICKY
            }

            ACTION_INIT_TRACKER -> {
                cvHandler?.post { initTrackerIfDataReady() }
                return START_NOT_STICKY
            }

            ACTION_SYNC_PINS -> {
                triggerPinSyncAsync(2)
                return START_NOT_STICKY
            }

            ACTION_CLEAR_COLLECTED -> {
                mainHandler.post { overlayManager?.clearCollectedPins() }
                return START_NOT_STICKY
            }

            ACTION_MARK_CURRENT_PIN -> {
                mainHandler.post { overlayManager?.markCurrentPinFromHotkey() }
                return START_NOT_STICKY
            }

            ACTION_NEXT_PIN -> {
                mainHandler.post { overlayManager?.nextPinFromHotkey() }
                return START_NOT_STICKY
            }

            ACTION_UNDO_LAST_MARK -> {
                mainHandler.post { overlayManager?.undoLastMarkFromHotkey() }
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_GUIDE -> {
                mainHandler.post { overlayManager?.toggleGuideFromHotkey() }
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_SMALL_MAP -> {
                mainHandler.post { overlayManager?.toggleSmallMapFromHotkey() }
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_OVERLAYS -> {
                mainHandler.post { overlayManager?.toggleOverlaysFromHotkey() }
                return START_NOT_STICKY
            }

            ACTION_CLOUD_PULL -> {
                triggerCloudPullAsync()
                return START_NOT_STICKY
            }

            ACTION_REFRESH_FILTER -> {
                mainHandler.post { overlayManager?.refreshAfterPinSync() }
                return START_NOT_STICKY
            }

            ACTION_SAVE_SNAPSHOT -> {
                saveLatestCropSnapshot()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    Log.e(TAG, "Missing MediaProjection consent intent")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundWithNotification()
                startProjection(resultCode, resultData)
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundWithNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Genshin Helper Overlay",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Passive minimap tracking, Small Map, and Mini Guide"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("Genshin Helper Active")
            .setContentText("Small Map + Mini Guide overlay running (~10 FPS)")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    null,
                    "Stop",
                    stopIntent,
                ).build(),
            )
            .build()

        startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
    }

    private fun startProjection(resultCode: Int, resultData: Intent) {
        teardownProjectionOnly()

        val wm = getSystemService(WindowManager::class.java)
        windowManager = wm
        val bounds = wm.maximumWindowMetrics.bounds
        captureWidth = maxOf(bounds.width(), bounds.height())
        captureHeight = minOf(bounds.width(), bounds.height())
        val densityDpi = resources.displayMetrics.densityDpi

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val projection = mpm.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            Log.e(TAG, "getMediaProjection returned null")
            stopCaptureAndSelf()
            return
        }

        val capThread = HandlerThread("GenshinCaptureThread").apply { start() }
        val capHandler = Handler(capThread.looper)
        captureThread = capThread
        captureHandler = capHandler

        val workerThread = HandlerThread("GenshinCvThread").apply { start() }
        val workerHandler = Handler(workerThread.looper)
        cvThread = workerThread
        cvHandler = workerHandler
        workerHandler.post { initTrackerIfDataReady() }

        projection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "MediaProjection stopped by system")
                    mainHandler.post { stopCaptureAndSelf() }
                }
            },
            capHandler,
        )

        val reader = ImageReader.newInstance(
            captureWidth,
            captureHeight,
            PixelFormat.RGBA_8888,
            2,
        )
        reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, capHandler)

        val display = projection.createVirtualDisplay(
            "GenshinMinimapCapture",
            captureWidth,
            captureHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            capHandler,
        )

        mediaProjection = projection
        imageReader = reader
        virtualDisplay = display
        lastAcceptedFrameNs = 0L
        fpsWindowStartNs = System.nanoTime()
        fpsWindowFrames = 0
        measuredFps = 0.0
        totalFrames = 0L

        CaptureState.isRunning.set(true)
        CaptureState.config.set(CropConfig.load(this).clamped(captureWidth, captureHeight))
        if (HoYoLabCloudSync.isSignedIn(this)) {
            triggerCloudPullAsync()
        }
        mainHandler.post {
            if (overlayManager == null) {
                overlayManager = OverlayManager(this)
            }
            overlayManager?.syncVisibility()
            syncDebugCropOverlay()
            CaptureState.notifyUpdated()
        }
        Log.i(TAG, "Started MediaProjection capture at ${captureWidth}x${captureHeight}")
    }

    private fun initTrackerIfDataReady() {
        if (!NativeCvBridge.isLoaded) return
        val baseDir = (getExternalFilesDir(null) ?: filesDir).absolutePath
        val hasData = NativeCvBridge.nativeHasMapData(baseDir)
        CaptureState.mapDataReady.set(hasData)
        if (!hasData) {
            CaptureState.trackerReady.set(false)
            Log.i(TAG_COORDS, "Map data not downloaded yet in $baseDir")
            mainHandler.post { CaptureState.notifyUpdated() }
            return
        }
        if (CaptureState.trackerReady.get()) return

        Log.i(TAG_COORDS, "Initializing Rust CV tracker from $baseDir ...")
        val ok = NativeCvBridge.nativeInitTracker(baseDir, false)
        CaptureState.trackerReady.set(ok)
        CaptureState.relocatorReady.set(if (ok) NativeCvBridge.nativeIsRelocatorReady() else false)
        Log.i(TAG_COORDS, "Rust CV tracker init=$ok relocatorReady=${CaptureState.relocatorReady.get()}")

        if (ok) {
            val cachedPins = NativeCvBridge.nativeHasCachedPins(baseDir, 2)
            CaptureState.pinsSynced.set(cachedPins)
            if (cachedPins) {
                CaptureState.pinSyncStatusText.set("HoYoLAB Teyvat pins cached on device")
            } else {
                // Automatically download Teyvat pins in the background so Small Map has chests/oculi right away
                triggerPinSyncAsync(2)
            }
        }
        mainHandler.post { CaptureState.notifyUpdated() }
    }

    private fun triggerCloudPullAsync() {
        if (!HoYoLabCloudSync.isSignedIn(this)) return
        thread(name = "HoYoLabCloudPull") {
            val mapId = CaptureState.latestPose.get()?.mapId ?: 2
            val pull = HoYoLabCloudSync.pullMarkedPins(this, listOf(mapId))
            if (pull.ok) {
                CollectedPinsStore(this).mergeAll(pull.markedPinIds)
                mainHandler.post {
                    overlayManager?.reloadCollectedFromStore()
                    CaptureState.notifyUpdated()
                }
            }
        }
    }

    private fun triggerPinSyncAsync(mapId: Int) {
        if (!NativeCvBridge.isLoaded || !CaptureState.trackerReady.get()) return
        if (!CaptureState.isSyncingPins.compareAndSet(false, true)) return
        CaptureState.pinSyncStatusText.set("Downloading HoYoLAB pins for map $mapId...")
        mainHandler.post { CaptureState.notifyUpdated() }

        thread(name = "SyncHoYoPins") {
            val res = try {
                NativeCvBridge.nativeSyncMapPins(mapId)
            } catch (t: Throwable) {
                "ERR: ${t.message}"
            }
            val ok = res.startsWith("OK:")
            CaptureState.pinsSynced.set(ok)
            CaptureState.isSyncingPins.set(false)
            CaptureState.pinSyncStatusText.set(
                if (ok) {
                    "Synced ${res.removePrefix("OK:")} HoYoLAB pins (cached locally)"
                } else {
                    "Pin sync note: $res"
                },
            )
            mainHandler.post {
                overlayManager?.refreshAfterPinSync()
                CaptureState.notifyUpdated()
            }
        }
    }

    private fun onImageAvailable(reader: ImageReader) {
        val image: Image = try {
            reader.acquireLatestImage() ?: return
        } catch (t: Throwable) {
            Log.w(TAG, "acquireLatestImage error: ${t.message}")
            return
        }

        try {
            val nowNs = System.nanoTime()
            val cfg = CaptureState.config.get().clamped(image.width, image.height)
            val minIntervalNs = 1_000_000_000L / cfg.targetFps.coerceIn(CropConfig.MIN_FPS, CropConfig.MAX_FPS)
            if (lastAcceptedFrameNs != 0L && (nowNs - lastAcceptedFrameNs) < minIntervalNs) {
                return
            }
            lastAcceptedFrameNs = nowNs

            val t0 = System.nanoTime()
            val cropped = extractCropBitmap(image, cfg)
            val cropMs = (System.nanoTime() - t0) / 1_000_000.0

            totalFrames++
            fpsWindowFrames++
            val elapsedNs = nowNs - fpsWindowStartNs
            if (elapsedNs >= 1_000_000_000L) {
                measuredFps = fpsWindowFrames * 1_000_000_000.0 / elapsedNs
                fpsWindowStartNs = nowNs
                fpsWindowFrames = 0
            }

            CaptureState.latestCropBitmap.set(cropped)
            CaptureState.stats.set(
                CaptureStats(
                    captureWidth = image.width,
                    captureHeight = image.height,
                    actualFps = measuredFps,
                    lastCropMs = cropMs,
                    frameCount = totalFrames,
                    activeConfig = cfg,
                ),
            )

            if (CaptureState.trackerReady.get() && cvBusy.compareAndSet(false, true)) {
                val tsSec = nowNs / 1_000_000_000.0
                val worker = cvHandler
                if (worker != null) {
                    val bmpForCv = prepareCvBitmap(cropped)
                    worker.post {
                        try {
                            val pose = NativeCvBridge.processBitmapAndParse(bmpForCv, tsSec)
                            CaptureState.relocatorReady.set(pose.relocatorReady)
                            CaptureState.latestPose.set(pose)

                            val logNow = System.nanoTime()
                            if (pose.hasValidCoords || (logNow - lastLogcatNs) >= 1_000_000_000L) {
                                lastLogcatNs = logNow
                                Log.i(TAG_COORDS, pose.formatLogcat())
                            }

                            overlayManager?.updatePose(pose)
                            mainHandler.post {
                                debugCoordsLabel?.text = pose.formatCompact()
                                CaptureState.notifyUpdated()
                            }
                        } catch (t: Throwable) {
                            Log.e(TAG_COORDS, "CV step exception: ${t.message}")
                        } finally {
                            cvBusy.set(false)
                        }
                    }
                } else {
                    cvBusy.set(false)
                }
            }

            mainHandler.post {
                debugPreview?.updateBitmap(cropped, guides = true)
                debugLabel?.text = String.format(
                    "Crop %d,%d %dx%d | %.1f fps (%.1fms)",
                    cfg.cropX,
                    cfg.cropY,
                    cfg.cropSize,
                    cfg.cropSize,
                    measuredFps,
                    cropMs,
                )
                CaptureState.notifyUpdated()
            }
        } finally {
            image.close()
        }
    }

    private fun prepareCvBitmap(cropped: Bitmap): Bitmap {
        val w = cropped.width
        val h = cropped.height
        var dst = cvInputBitmap
        if (dst == null || dst.isRecycled || dst.width != w || dst.height != h) {
            dst?.recycle()
            dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            cvInputBitmap = dst
        }
        dst.setPixels(cropPixels, 0, w, 0, 0, w, h)
        return dst
    }

    private fun extractCropBitmap(image: Image, cfg: CropConfig): Bitmap {
        val size = cfg.cropSize
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowByteLen = size * pixelStride
        ensureCropBuffers(size, rowByteLen)

        val rowBytes = cropRowBytes
        val pixels = cropPixels
        val limit = buffer.limit()
        var dstIdx = 0
        for (row in 0 until size) {
            val rowOffset = (cfg.cropY + row) * rowStride + cfg.cropX * pixelStride
            if (rowOffset < 0 || rowOffset + rowByteLen > limit) {
                pixels.fill(0, dstIdx, dstIdx + size)
                dstIdx += size
                continue
            }
            buffer.position(rowOffset)
            buffer.get(rowBytes, 0, rowByteLen)
            var srcOff = 0
            for (col in 0 until size) {
                val r = rowBytes[srcOff].toInt() and 0xFF
                val g = rowBytes[srcOff + 1].toInt() and 0xFF
                val b = rowBytes[srcOff + 2].toInt() and 0xFF
                val a = rowBytes[srcOff + 3].toInt() and 0xFF
                pixels[dstIdx++] = (a shl 24) or (r shl 16) or (g shl 8) or b
                srcOff += pixelStride
            }
        }

        val bmp = cropBuffers[cropBufferIndex]!!
        cropBufferIndex = (cropBufferIndex + 1) % cropBuffers.size
        bmp.setPixels(pixels, 0, size, 0, 0, size, size)
        return bmp
    }

    private fun ensureCropBuffers(size: Int, rowByteLen: Int) {
        if (cropRowBytes.size < rowByteLen) {
            cropRowBytes = ByteArray(rowByteLen)
        }
        if (allocatedCropSize == size && cropBuffers.all { it != null }) {
            return
        }
        cropBuffers.forEach { it?.recycle() }
        cropPixels = IntArray(size * size)
        for (i in cropBuffers.indices) {
            cropBuffers[i] = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        }
        allocatedCropSize = size
        cropBufferIndex = 0
    }

    private fun syncDebugCropOverlay() {
        val show = CaptureState.isRunning.get() &&
            CaptureState.config.get().showDebugCropOverlay &&
            Settings.canDrawOverlays(this)

        if (!show) {
            removeDebugCropOverlay()
            return
        }
        if (debugOverlayRoot != null) return

        val wm = windowManager ?: getSystemService(WindowManager::class.java)
        windowManager = wm

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(215, 16, 20, 28))
            setPadding(8, 8, 8, 8)
        }
        val preview = CropPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(170, 170)
        }
        val label = TextView(this).apply {
            text = "Debug crop"
            textSize = 10f
            setTextColor(Color.argb(235, 190, 235, 255))
            setPadding(2, 4, 2, 0)
        }
        val coordsLabel = TextView(this).apply {
            text = "Waiting for CV..."
            textSize = 10f
            setTextColor(Color.argb(245, 145, 255, 175))
            setPadding(2, 2, 2, 0)
        }
        container.addView(preview)
        container.addView(label)
        container.addView(coordsLabel)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.END or Gravity.BOTTOM
            x = 370
            y = 24
        }

        try {
            wm.addView(container, params)
            debugOverlayRoot = container
            debugPreview = preview
            debugLabel = label
            debugCoordsLabel = coordsLabel
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to attach debug crop overlay: ${t.message}")
        }
    }

    private fun removeDebugCropOverlay() {
        val root = debugOverlayRoot ?: return
        try {
            windowManager?.removeView(root)
        } catch (_: Throwable) {
        }
        debugOverlayRoot = null
        debugPreview = null
        debugLabel = null
        debugCoordsLabel = null
    }

    private fun saveLatestCropSnapshot() {
        val bmp = CaptureState.latestCropBitmap.get() ?: return
        val dir = getExternalFilesDir(null) ?: filesDir
        val outFile = File(dir, "crop_preview.png")
        try {
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
            Log.i(TAG, "Saved crop snapshot to ${outFile.absolutePath}")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to save crop snapshot: ${t.message}")
        }
    }

    private fun teardownProjectionOnly() {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Throwable) {
        }
        imageReader = null

        try {
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
        mediaProjection = null

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null

        val worker = cvHandler
        if (worker != null && NativeCvBridge.isLoaded) {
            worker.post {
                try {
                    NativeCvBridge.nativeDestroyTracker()
                } catch (_: Throwable) {
                }
            }
        }
        CaptureState.trackerReady.set(false)
        CaptureState.relocatorReady.set(false)
        CaptureState.latestPose.set(null)
        cvThread?.quitSafely()
        cvThread = null
        cvHandler = null
    }

    private fun stopCaptureAndSelf() {
        CaptureState.isRunning.set(false)
        teardownProjectionOnly()
        overlayManager?.detachAll()
        overlayManager = null
        removeDebugCropOverlay()
        CaptureState.latestCropBitmap.set(null)
        CaptureState.notifyUpdated()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        CaptureState.isRunning.set(false)
        teardownProjectionOnly()
        overlayManager?.detachAll()
        overlayManager = null
        removeDebugCropOverlay()
        cropBuffers.forEach { it?.recycle() }
        cropBuffers = arrayOfNulls(3)
        cvInputBitmap?.recycle()
        cvInputBitmap = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GenshinCapture"
        private const val TAG_COORDS = "GenshinCoords"
        private const val CHANNEL_ID = "genshin_capture_channel"
        private const val NOTIFICATION_ID = 2001

        const val ACTION_START = "com.genshinhelper.odin.action.START"
        const val ACTION_STOP = "com.genshinhelper.odin.action.STOP"
        const val ACTION_UPDATE_OVERLAY = "com.genshinhelper.odin.action.UPDATE_OVERLAY"
        const val ACTION_INIT_TRACKER = "com.genshinhelper.odin.action.INIT_TRACKER"
        const val ACTION_SYNC_PINS = "com.genshinhelper.odin.action.SYNC_PINS"
        const val ACTION_CLEAR_COLLECTED = "com.genshinhelper.odin.action.CLEAR_COLLECTED"
        const val ACTION_MARK_CURRENT_PIN = "com.genshinhelper.odin.action.MARK_CURRENT_PIN"
        const val ACTION_NEXT_PIN = "com.genshinhelper.odin.action.NEXT_PIN"
        const val ACTION_UNDO_LAST_MARK = "com.genshinhelper.odin.action.UNDO_LAST_MARK"
        const val ACTION_TOGGLE_GUIDE = "com.genshinhelper.odin.action.TOGGLE_GUIDE"
        const val ACTION_TOGGLE_SMALL_MAP = "com.genshinhelper.odin.action.TOGGLE_SMALL_MAP"
        const val ACTION_TOGGLE_OVERLAYS = "com.genshinhelper.odin.action.TOGGLE_OVERLAYS"
        const val ACTION_CLOUD_PULL = "com.genshinhelper.odin.action.CLOUD_PULL"
        const val ACTION_REFRESH_FILTER = "com.genshinhelper.odin.action.REFRESH_FILTER"
        const val ACTION_SAVE_SNAPSHOT = "com.genshinhelper.odin.action.SAVE_SNAPSHOT"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        fun createStartIntent(context: Context, resultCode: Int, data: Intent): Intent {
            return Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
        }
    }
}
