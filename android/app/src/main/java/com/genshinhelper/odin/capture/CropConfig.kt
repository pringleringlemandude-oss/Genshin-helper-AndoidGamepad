package com.genshinhelper.odin.capture

import android.content.Context
import android.view.WindowManager
import kotlin.math.roundToInt

/**
 * Calibrated top-left minimap crop box, capture throttle, and overlay toggles.
 *
 * Baseline reference is measured directly from an AYN Odin 2 Pro 1920x1080 landscape screenshot
 * (verified identical in both Controller and Touch modes):
 * - Minimap center: (210, 155)
 * - Minimap outer rim diameter: 270 px -> crop rect (75, 20, 270, 270)
 *
 * For other resolutions & aspect ratios (e.g. Samsung Galaxy Tab S9 FE 2304x1440 16:10,
 * 20:9 phones, or 720p handhelds), defaults scale automatically via Unity's CanvasScaler
 * `min(w / 1920, h / 1080)` and calibrations are saved per-resolution (`"${w}x${h}"`).
 */
data class CropConfig(
    val cropX: Int = DEFAULT_CROP_X,
    val cropY: Int = DEFAULT_CROP_Y,
    val cropSize: Int = DEFAULT_CROP_SIZE,
    val targetFps: Int = DEFAULT_TARGET_FPS,
    val showSmallMap: Boolean = true,
    val showMiniGuide: Boolean = true,
    val showCompassBar: Boolean = true,
    val autoHideInCutscenes: Boolean = true,
    val autoSyncFullMap: Boolean = true,
    val touchLockOverlays: Boolean = false,
    val saveDebugLog: Boolean = false,
    val showDebugCropOverlay: Boolean = false,
) {
    fun clamped(screenWidth: Int, screenHeight: Int): CropConfig {
        val maxDim = minOf(screenWidth, screenHeight).coerceAtLeast(64)
        val size = cropSize.coerceIn(MIN_CROP_SIZE, minOf(MAX_CROP_SIZE, maxDim))
        val x = cropX.coerceIn(0, (screenWidth - size).coerceAtLeast(0))
        val y = cropY.coerceIn(0, (screenHeight - size).coerceAtLeast(0))
        val fps = targetFps.coerceIn(MIN_FPS, MAX_FPS)
        return copy(cropX = x, cropY = y, cropSize = size, targetFps = fps)
    }

    companion object {
        const val DEFAULT_CROP_X = 75
        const val DEFAULT_CROP_Y = 20
        const val DEFAULT_CROP_SIZE = 270
        const val DEFAULT_TARGET_FPS = 10

        const val MIN_CROP_SIZE = 120
        const val MAX_CROP_SIZE = 560
        const val MIN_FPS = 5
        const val MAX_FPS = 15

        private const val PREFS_NAME = "genshin_helper_odin_crop"
        private const val KEY_X = "crop_x"
        private const val KEY_Y = "crop_y"
        private const val KEY_SIZE = "crop_size"
        private const val KEY_FPS = "target_fps"
        private const val KEY_SMALL_MAP = "show_small_map"
        private const val KEY_MINI_GUIDE = "show_mini_guide"
        private const val KEY_COMPASS_BAR = "show_compass_bar"
        private const val KEY_AUTO_HIDE = "auto_hide_cutscenes"
        private const val KEY_AUTO_SYNC_FULL_MAP = "auto_sync_full_map"
        private const val KEY_TOUCH_LOCK = "touch_lock_overlays"
        private const val KEY_SAVE_DEBUG_LOG = "save_debug_log"
        private const val KEY_DEBUG_CROP = "show_debug_crop_overlay"

        fun detectLandscapeScreenSize(context: Context): Pair<Int, Int> {
            return try {
                val wm = context.getSystemService(WindowManager::class.java)
                val b = wm.maximumWindowMetrics.bounds
                maxOf(b.width(), b.height()) to minOf(b.width(), b.height())
            } catch (_: Throwable) {
                1920 to 1080
            }
        }

        /**
         * Computes a smart resolution-scaled default minimap rect using Unity CanvasScaler
         * `min(w / 1920, h / 1080)`. Exact `(75, 20, 270)` on 1920x1080 (Odin 2 Pro),
         * `(90, 24, 324)` on 2304x1440 (Samsung Galaxy Tab S9 FE 16:10), etc.
         */
        fun defaultForScreen(screenWidth: Int, screenHeight: Int): CropConfig {
            val w = maxOf(screenWidth, screenHeight).coerceAtLeast(640)
            val h = minOf(screenWidth, screenHeight).coerceAtLeast(360)
            val uiScale = minOf(w / 1920.0, h / 1080.0).coerceIn(0.55, 2.2)
            val aspect = w.toDouble() / h.toDouble()
            // Match Genshin's ultrawide safe-area inset on >16:9 screens (e.g. 20:9 / 21:9 phones)
            val extraCanvasW = if (aspect > (1920.0 / 1080.0) + 0.02) {
                ((w / (h / 1080.0)) - 1920.0).coerceAtLeast(0.0)
            } else {
                0.0
            }
            val ultrawideInsetX = (extraCanvasW * (72.0 / 640.0)).coerceAtMost(72.0) * (h / 1080.0)
            val x = (DEFAULT_CROP_X * uiScale + ultrawideInsetX).roundToInt()
            val y = (DEFAULT_CROP_Y * uiScale).roundToInt()
            val size = (DEFAULT_CROP_SIZE * uiScale).roundToInt()
            return CropConfig(cropX = x, cropY = y, cropSize = size).clamped(w, h)
        }

        private fun resPrefix(screenWidth: Int, screenHeight: Int): String {
            val w = maxOf(screenWidth, screenHeight)
            val h = minOf(screenWidth, screenHeight)
            return "${w}x${h}_"
        }

        fun load(context: Context): CropConfig {
            val (w, h) = detectLandscapeScreenSize(context)
            return loadForScreen(context, w, h)
        }

        fun loadForScreen(context: Context, screenWidth: Int, screenHeight: Int): CropConfig {
            val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val pfx = resPrefix(screenWidth, screenHeight)
            val def = defaultForScreen(screenWidth, screenHeight)
            val is1080p = maxOf(screenWidth, screenHeight) == 1920 && minOf(screenWidth, screenHeight) == 1080

            val x = when {
                p.contains("$pfx$KEY_X") -> p.getInt("$pfx$KEY_X", def.cropX)
                is1080p && p.contains(KEY_X) -> p.getInt(KEY_X, def.cropX)
                else -> def.cropX
            }
            val y = when {
                p.contains("$pfx$KEY_Y") -> p.getInt("$pfx$KEY_Y", def.cropY)
                is1080p && p.contains(KEY_Y) -> p.getInt(KEY_Y, def.cropY)
                else -> def.cropY
            }
            val size = when {
                p.contains("$pfx$KEY_SIZE") -> p.getInt("$pfx$KEY_SIZE", def.cropSize)
                is1080p && p.contains(KEY_SIZE) -> p.getInt(KEY_SIZE, def.cropSize)
                else -> def.cropSize
            }

            return CropConfig(
                cropX = x,
                cropY = y,
                cropSize = size,
                targetFps = p.getInt(KEY_FPS, DEFAULT_TARGET_FPS),
                showSmallMap = p.getBoolean(KEY_SMALL_MAP, true),
                showMiniGuide = p.getBoolean(KEY_MINI_GUIDE, true),
                showCompassBar = p.getBoolean(KEY_COMPASS_BAR, true),
                autoHideInCutscenes = p.getBoolean(KEY_AUTO_HIDE, true),
                autoSyncFullMap = p.getBoolean(KEY_AUTO_SYNC_FULL_MAP, true),
                touchLockOverlays = p.getBoolean(KEY_TOUCH_LOCK, false),
                saveDebugLog = p.getBoolean(KEY_SAVE_DEBUG_LOG, false),
                showDebugCropOverlay = p.getBoolean(KEY_DEBUG_CROP, false),
            ).clamped(screenWidth, screenHeight)
        }

        fun save(context: Context, config: CropConfig, screenWidth: Int = 0, screenHeight: Int = 0) {
            val (w, h) = if (screenWidth > 0 && screenHeight > 0) {
                maxOf(screenWidth, screenHeight) to minOf(screenWidth, screenHeight)
            } else {
                detectLandscapeScreenSize(context)
            }
            val pfx = resPrefix(w, h)
            val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt("$pfx$KEY_X", config.cropX)
                .putInt("$pfx$KEY_Y", config.cropY)
                .putInt("$pfx$KEY_SIZE", config.cropSize)
                .putInt(KEY_FPS, config.targetFps)
                .putBoolean(KEY_SMALL_MAP, config.showSmallMap)
                .putBoolean(KEY_MINI_GUIDE, config.showMiniGuide)
                .putBoolean(KEY_COMPASS_BAR, config.showCompassBar)
                .putBoolean(KEY_AUTO_HIDE, config.autoHideInCutscenes)
                .putBoolean(KEY_AUTO_SYNC_FULL_MAP, config.autoSyncFullMap)
                .putBoolean(KEY_TOUCH_LOCK, config.touchLockOverlays)
                .putBoolean(KEY_SAVE_DEBUG_LOG, config.saveDebugLog)
                .putBoolean(KEY_DEBUG_CROP, config.showDebugCropOverlay)
            if (w == 1920 && h == 1080) {
                editor.putInt(KEY_X, config.cropX)
                    .putInt(KEY_Y, config.cropY)
                    .putInt(KEY_SIZE, config.cropSize)
            }
            editor.apply()
        }
    }
}
