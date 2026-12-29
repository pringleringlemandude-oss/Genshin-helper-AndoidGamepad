package com.genshinhelper.odin.capture

import android.content.Context

/**
 * Calibrated top-left minimap crop box, capture throttle, and overlay toggles.
 *
 * Defaults are measured directly from an AYN Odin 2 Pro 1920x1080 landscape screenshot
 * running Genshin Impact in native controller mode:
 * - Minimap center: (210, 155)
 * - Minimap outer rim diameter: 270 px -> crop rect (75, 20, 270, 270)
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
        const val MAX_CROP_SIZE = 420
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
        private const val KEY_SAVE_DEBUG_LOG = "save_debug_log"
        private const val KEY_DEBUG_CROP = "show_debug_crop_overlay"

        fun load(context: Context): CropConfig {
            val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return CropConfig(
                cropX = p.getInt(KEY_X, DEFAULT_CROP_X),
                cropY = p.getInt(KEY_Y, DEFAULT_CROP_Y),
                cropSize = p.getInt(KEY_SIZE, DEFAULT_CROP_SIZE),
                targetFps = p.getInt(KEY_FPS, DEFAULT_TARGET_FPS),
                showSmallMap = p.getBoolean(KEY_SMALL_MAP, true),
                showMiniGuide = p.getBoolean(KEY_MINI_GUIDE, true),
                showCompassBar = p.getBoolean(KEY_COMPASS_BAR, true),
                autoHideInCutscenes = p.getBoolean(KEY_AUTO_HIDE, true),
                autoSyncFullMap = p.getBoolean(KEY_AUTO_SYNC_FULL_MAP, true),
                saveDebugLog = p.getBoolean(KEY_SAVE_DEBUG_LOG, false),
                showDebugCropOverlay = p.getBoolean(KEY_DEBUG_CROP, false),
            )
        }

        fun save(context: Context, config: CropConfig) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_X, config.cropX)
                .putInt(KEY_Y, config.cropY)
                .putInt(KEY_SIZE, config.cropSize)
                .putInt(KEY_FPS, config.targetFps)
                .putBoolean(KEY_SMALL_MAP, config.showSmallMap)
                .putBoolean(KEY_MINI_GUIDE, config.showMiniGuide)
                .putBoolean(KEY_COMPASS_BAR, config.showCompassBar)
                .putBoolean(KEY_AUTO_HIDE, config.autoHideInCutscenes)
                .putBoolean(KEY_AUTO_SYNC_FULL_MAP, config.autoSyncFullMap)
                .putBoolean(KEY_SAVE_DEBUG_LOG, config.saveDebugLog)
                .putBoolean(KEY_DEBUG_CROP, config.showDebugCropOverlay)
                .apply()
        }
    }
}
