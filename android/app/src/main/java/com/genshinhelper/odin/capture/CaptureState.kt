package com.genshinhelper.odin.capture

import android.graphics.Bitmap
import com.genshinhelper.odin.cv.PoseResult
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class CaptureStats(
    val captureWidth: Int = 0,
    val captureHeight: Int = 0,
    val actualFps: Double = 0.0,
    val lastCropMs: Double = 0.0,
    val frameCount: Long = 0L,
    val activeConfig: CropConfig = CropConfig(),
)

/**
 * In-process shared state between `ScreenCaptureService`, CV worker, overlays, and MainActivity.
 */
object CaptureState {
    val isRunning = AtomicBoolean(false)
    val mapDataReady = AtomicBoolean(false)
    val isSyncingData = AtomicBoolean(false)
    val isSyncingPins = AtomicBoolean(false)
    val pinsSynced = AtomicBoolean(false)
    val trackerReady = AtomicBoolean(false)
    val relocatorReady = AtomicBoolean(false)

    val syncStatusText = AtomicReference("Not checked")
    val pinSyncStatusText = AtomicReference("Waypoints ready (sync pins for chests/oculi)")
    val routeStatusText = AtomicReference("No active farming route")
    val config = AtomicReference(CropConfig())
    val stats = AtomicReference(CaptureStats())
    val latestCropBitmap = AtomicReference<Bitmap?>(null)
    val latestPose = AtomicReference<PoseResult?>(null)

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun notifyUpdated() {
        for (l in listeners) {
            l.invoke()
        }
    }
}
