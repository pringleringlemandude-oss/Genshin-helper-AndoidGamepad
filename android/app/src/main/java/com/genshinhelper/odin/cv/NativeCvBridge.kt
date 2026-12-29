package com.genshinhelper.odin.cv

import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject

data class PoseResult(
    val x: Double,
    val y: Double,
    val heading: Double,
    val confidence: Double,
    val layerId: Double,
    val state: String,
    val mapId: Int?,
    val floorName: String,
    val matchMethod: String,
    val siftInliers: Int,
    val reason: String?,
    val relocatorReady: Boolean,
    val cvMs: Double,
) {
    val hasValidCoords: Boolean
        get() = !x.isNaN() && !y.isNaN()

    fun formatCompact(): String {
        val xy = if (hasValidCoords) String.format("X:%.1f Y:%.1f", x, y) else "X:-- Y:--"
        val hdg = if (!heading.isNaN()) String.format("%.0f°", heading) else "--°"
        val layer = if (layerId < 0) "?" else layerId.toInt().toString()
        val reloc = if (relocatorReady) "OK" else "indexing..."
        return "$state | $xy | H:$hdg\nConf:${String.format("%.2f", confidence)} L:$layer ($floorName) | ${String.format("%.1f", cvMs)}ms | Idx:$reloc"
    }

    fun formatLogcat(): String {
        val xStr = if (x.isNaN()) "NaN" else String.format("%.2f", x)
        val yStr = if (y.isNaN()) "NaN" else String.format("%.2f", y)
        val hStr = if (heading.isNaN()) "NaN" else String.format("%.1f", heading)
        return String.format(
            "POS x=%s y=%s hdg=%s conf=%.3f layer=%.0f state=%s map=%s floor=%s method=%s inliers=%d cv=%.1fms reloc=%s reason=%s",
            xStr,
            yStr,
            hStr,
            confidence,
            layerId,
            state,
            mapId?.toString() ?: "none",
            floorName,
            matchMethod,
            siftInliers,
            cvMs,
            if (relocatorReady) "ready" else "warming",
            reason ?: "none",
        )
    }
}

data class MapMeta(
    val mapId: Int,
    val name: String,
    val mapVersion: String,
    val originX: Double,
    val originY: Double,
    val totalW: Double,
    val totalH: Double,
    val minZoom: Int,
    val maxZoom: Int,
)

data class MapPin(
    val id: String,
    val labelId: Int,
    val name: String,
    val category: String,
    val x: Double,
    val y: Double,
    val dist: Double,
    val floorId: Int?,
    val isWaypoint: Boolean,
)

data class PinLabelSummary(
    val labelId: Int,
    val name: String,
    val category: String,
    val count: Int,
)

data class PinGuideInfo(
    val ok: Boolean,
    val pinId: String,
    val description: String,
    val imageUrl: String,
    val hasImage: Boolean,
    val lang: String,
)

data class GuideTip(
    val index: Int,
    val total: Int,
    val author: String,
    val text: String,
    val imageUrl: String,
)

data class UndergroundOverlayMeta(
    val hasOverlay: Boolean,
    val mapId: Int,
    val groupId: Int,
    val floorId: Int,
    val floorShort: String,
    val floorName: String,
    val lx: Double,
    val rx: Double,
    val ly: Double,
    val ry: Double,
    val overlappingCount: Int,
    val manualLocked: Boolean,
)

data class FloorCycleResult(
    val ok: Boolean,
    val mode: String,
    val isUnderground: Boolean,
    val floorId: Int?,
    val floorName: String,
    val totalFloors: Int,
    val message: String,
)

data class RouteStop(
    val id: String,
    val name: String,
    val x: Double,
    val y: Double,
    val kind: String,
    val labelId: Int,
    val floorId: Int?,
    val floorName: String,
    val isUnderground: Boolean,
    val note: String,
    val imgUrl: String,
    val sectionIdx: Int,
    val sectionName: String,
    val sectionColor: String,
)

data class ActiveRoute(
    val ok: Boolean,
    val error: String?,
    val filename: String?,
    val title: String,
    val mapId: Int,
    val mapName: String,
    val totalSections: Int,
    val stops: List<RouteStop>,
)

data class FullMapSyncResult(
    val mapOpen: Boolean,
    val anchored: Boolean,
    val alreadySynced: Boolean,
    val mapId: Int?,
    val mapName: String?,
    val worldX: Double,
    val worldY: Double,
    val heading: Double,
    val isUnderground: Boolean,
    val floorId: Int?,
    val floorName: String,
    val sliderScore: Double,
    val sliderCcoeff: Double,
    val sliderScale: Double,
    val ratioT: Double,
    val arrowDetected: Boolean,
    val candidatesCount: Int,
    val reason: String?,
    val cvMs: Double,
)

data class MinimapCalibrationResult(
    val ok: Boolean,
    val cropX: Int,
    val cropY: Int,
    val cropSize: Int,
    val centerX: Int,
    val centerY: Int,
    val radius: Int,
    val ridgeScore: Double,
    val arrowPixels: Int,
    val screenW: Int,
    val screenH: Int,
    val reason: String?,
)

/**
 * JNI bridge to the pure-Rust `libgenshin_cv.so` library.
 *
 * Package & class name MUST stay `com.genshinhelper.odin.cv.NativeCvBridge` to match
 * the exported `Java_com_genshinhelper_odin_cv_NativeCvBridge_*` symbols in Rust.
 */
object NativeCvBridge {
    private var loadError: String? = null

    val isLoaded: Boolean

    init {
        isLoaded = try {
            System.loadLibrary("genshin_cv")
            true
        } catch (t: Throwable) {
            loadError = t.message ?: t.javaClass.simpleName
            false
        }
    }

    fun statusSummary(): String {
        return if (isLoaded) {
            try {
                nativeVersion()
            } catch (t: Throwable) {
                "Loaded, but nativeVersion() failed: ${t.message}"
            }
        } else {
            "libgenshin_cv.so load error: $loadError"
        }
    }

    fun processBitmapAndParse(bitmap: Bitmap, timestampSec: Double): PoseResult {
        val t0 = System.nanoTime()
        val arr = nativeProcessMinimapBitmap(bitmap, timestampSec)
        val cvMs = (System.nanoTime() - t0) / 1_000_000.0
        val rawJson = try {
            nativeLastDebugJson()
        } catch (_: Throwable) {
            "{}"
        }

        val x = arr.getOrElse(0) { Double.NaN }
        val y = arr.getOrElse(1) { Double.NaN }
        val heading = arr.getOrElse(2) { Double.NaN }
        val confidence = arr.getOrElse(3) { 0.0 }
        val layerId = arr.getOrElse(4) { -1.0 }

        var state = "UNKNOWN"
        var mapId: Int? = null
        var floorName = "G"
        var matchMethod = "none"
        var siftInliers = 0
        var reason: String? = null
        var relocatorReady = false

        try {
            val obj = JSONObject(rawJson)
            state = obj.optString("state", state)
            if (!obj.isNull("map_id")) mapId = obj.optInt("map_id")
            floorName = obj.optString("floor_name", floorName)
            matchMethod = obj.optString("match_method", matchMethod)
            siftInliers = obj.optInt("sift_inliers", 0)
            if (!obj.isNull("reason")) reason = obj.optString("reason")
            relocatorReady = obj.optBoolean("relocator_ready", false)
        } catch (_: Throwable) {
        }

        return PoseResult(
            x = x,
            y = y,
            heading = heading,
            confidence = confidence,
            layerId = layerId,
            state = state,
            mapId = mapId,
            floorName = floorName,
            matchMethod = matchMethod,
            siftInliers = siftInliers,
            reason = reason,
            relocatorReady = relocatorReady,
            cvMs = cvMs,
        )
    }

    fun getMapMeta(mapId: Int): MapMeta? {
        if (!isLoaded) return null
        return try {
            val raw = nativeGetMapMetaJson(mapId)
            val obj = JSONObject(raw)
            if (!obj.has("origin_x")) return null
            MapMeta(
                mapId = obj.optInt("map_id", mapId),
                name = obj.optString("name", "Map $mapId"),
                mapVersion = obj.optString("map_version", ""),
                originX = obj.getDouble("origin_x"),
                originY = obj.getDouble("origin_y"),
                totalW = obj.optDouble("total_w", 0.0),
                totalH = obj.optDouble("total_h", 0.0),
                minZoom = obj.optInt("min_zoom", -3),
                maxZoom = obj.optInt("max_zoom", 0),
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun getPinLabels(dataDir: String, mapId: Int): List<PinLabelSummary> {
        if (!isLoaded) return emptyList()
        return try {
            val raw = nativeGetPinLabelsJson(dataDir, mapId)
            val arr = JSONArray(raw)
            val out = ArrayList<PinLabelSummary>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    PinLabelSummary(
                        labelId = o.optInt("label_id", 0),
                        name = o.optString("name", "Pin"),
                        category = o.optString("category", "other"),
                        count = o.optInt("count", 0),
                    ),
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun queryNearbyPins(
        mapId: Int,
        worldX: Double,
        worldY: Double,
        radiusWorld: Double,
        categoryFilter: String,
        limit: Int = 80,
    ): List<MapPin> {
        if (!isLoaded) return emptyList()
        return try {
            val raw = nativeQueryNearbyPins(mapId, worldX, worldY, radiusWorld, categoryFilter, limit)
            val arr = JSONArray(raw)
            val out = ArrayList<MapPin>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    MapPin(
                        id = o.optString("id"),
                        labelId = o.optInt("label_id", 0),
                        name = o.optString("name", "Pin"),
                        category = o.optString("category", "other"),
                        x = o.optDouble("x", 0.0),
                        y = o.optDouble("y", 0.0),
                        dist = o.optDouble("dist", 0.0),
                        floorId = if (o.isNull("floor_id")) null else o.optInt("floor_id"),
                        isWaypoint = o.optBoolean("is_waypoint", false),
                    ),
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun fetchPinGuide(pinId: String, mapId: Int): PinGuideInfo? {
        if (!isLoaded) return null
        return try {
            val raw = nativeFetchPinGuide(pinId, mapId)
            val o = JSONObject(raw)
            PinGuideInfo(
                ok = o.optBoolean("ok", false),
                pinId = o.optString("pin_id", pinId),
                description = o.optString("description", ""),
                imageUrl = o.optString("image_url", ""),
                hasImage = o.optBoolean("has_image", false),
                lang = o.optString("lang", "en"),
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun tryFullMapAnchorAndParse(bitmap: Bitmap, timestampSec: Double): FullMapSyncResult {
        val t0 = System.nanoTime()
        val raw = try {
            nativeTryFullMapAnchor(bitmap, timestampSec)
        } catch (_: Throwable) {
            "{}"
        }
        val cvMs = (System.nanoTime() - t0) / 1_000_000.0
        return try {
            val o = JSONObject(raw)
            FullMapSyncResult(
                mapOpen = o.optBoolean("map_open", false),
                anchored = o.optBoolean("anchored", false),
                alreadySynced = o.optBoolean("already_synced", false),
                mapId = if (o.isNull("map_id")) null else o.optInt("map_id"),
                mapName = if (o.isNull("map_name")) null else o.optString("map_name"),
                worldX = if (o.isNull("world_x")) Double.NaN else o.optDouble("world_x", Double.NaN),
                worldY = if (o.isNull("world_y")) Double.NaN else o.optDouble("world_y", Double.NaN),
                heading = if (o.isNull("heading")) Double.NaN else o.optDouble("heading", Double.NaN),
                isUnderground = o.optBoolean("is_underground", false),
                floorId = if (o.isNull("floor_id")) null else o.optInt("floor_id"),
                floorName = o.optString("floor_name", "G"),
                sliderScore = o.optDouble("slider_score", 0.0),
                sliderCcoeff = o.optDouble("slider_ccoeff", 0.0),
                sliderScale = o.optDouble("slider_scale", 0.0),
                ratioT = if (o.isNull("ratio_t")) Double.NaN else o.optDouble("ratio_t", Double.NaN),
                arrowDetected = o.optBoolean("arrow_detected", false),
                candidatesCount = o.optInt("candidates_count", 0),
                reason = if (o.isNull("reason")) null else o.optString("reason"),
                cvMs = cvMs,
            )
        } catch (_: Throwable) {
            FullMapSyncResult(
                mapOpen = false,
                anchored = false,
                alreadySynced = false,
                mapId = null,
                mapName = null,
                worldX = Double.NaN,
                worldY = Double.NaN,
                heading = Double.NaN,
                isUnderground = false,
                floorId = null,
                floorName = "G",
                sliderScore = 0.0,
                sliderCcoeff = 0.0,
                sliderScale = 0.0,
                ratioT = Double.NaN,
                arrowDetected = false,
                candidatesCount = 0,
                reason = "parse_error",
                cvMs = cvMs,
            )
        }
    }

    fun fetchPinTips(pinId: String, mapId: Int): List<GuideTip> {
        if (!isLoaded) return emptyList()
        return try {
            val raw = nativeFetchPinTips(pinId, mapId)
            val arr = JSONArray(raw)
            val out = ArrayList<GuideTip>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    GuideTip(
                        index = o.optInt("index", i + 1),
                        total = o.optInt("total", arr.length()),
                        author = o.optString("author", "HoYoLAB"),
                        text = o.optString("text", ""),
                        imageUrl = o.optString("image_url", ""),
                    ),
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun getUndergroundOverlayMeta(mapId: Int, worldX: Double, worldY: Double, floorId: Int): UndergroundOverlayMeta? {
        if (!isLoaded) return null
        return try {
            val raw = nativeGetUndergroundOverlayMetaJson(mapId, worldX, worldY, floorId)
            val o = JSONObject(raw)
            if (!o.has("has_overlay")) return null
            UndergroundOverlayMeta(
                hasOverlay = o.optBoolean("has_overlay", false),
                mapId = o.optInt("map_id", mapId),
                groupId = o.optInt("group_id", 0),
                floorId = o.optInt("floor_id", 0),
                floorShort = o.optString("floor_short", "G"),
                floorName = o.optString("floor_name", "Surface"),
                lx = o.optDouble("lx", 0.0),
                rx = o.optDouble("rx", 0.0),
                ly = o.optDouble("ly", 0.0),
                ry = o.optDouble("ry", 0.0),
                overlappingCount = o.optInt("overlapping_count", 0),
                manualLocked = o.optBoolean("manual_locked", false),
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun cycleUndergroundFloor(): FloorCycleResult {
        if (!isLoaded) {
            return FloorCycleResult(false, "none", false, null, "G", 0, "Native lib not loaded")
        }
        return try {
            val o = JSONObject(nativeCycleUndergroundFloor())
            FloorCycleResult(
                ok = o.optBoolean("ok", false),
                mode = o.optString("mode", "auto"),
                isUnderground = o.optBoolean("is_underground", false),
                floorId = if (o.isNull("floor_id")) null else o.optInt("floor_id"),
                floorName = o.optString("floor_name", "G"),
                totalFloors = o.optInt("total_floors", 0),
                message = o.optString("message", ""),
            )
        } catch (t: Throwable) {
            FloorCycleResult(false, "none", false, null, "G", 0, "Error: ${t.message}")
        }
    }

    fun importRouteJson(rawJson: String): ActiveRoute {
        if (!isLoaded) return ActiveRoute(false, "Native lib not loaded", null, "", 2, "", 0, emptyList())
        return parseActiveRoute(nativeImportRouteJson(rawJson))
    }

    fun generateAutoRoute(
        mapId: Int,
        filterKey: String,
        startX: Double,
        startY: Double,
        maxStops: Int,
        excludeIdsCsv: String,
    ): ActiveRoute {
        if (!isLoaded) return ActiveRoute(false, "Native lib not loaded", null, "", mapId, "", 0, emptyList())
        return parseActiveRoute(
            nativeGenerateAutoRoute(mapId, filterKey, startX, startY, maxStops, excludeIdsCsv),
        )
    }

    private fun parseActiveRoute(raw: String): ActiveRoute {
        return try {
            val o = JSONObject(raw)
            val stopsArr = o.optJSONArray("stops") ?: JSONArray()
            val stops = ArrayList<RouteStop>(stopsArr.length())
            for (i in 0 until stopsArr.length()) {
                val s = stopsArr.getJSONObject(i)
                stops.add(
                    RouteStop(
                        id = s.optString("id"),
                        name = s.optString("name", "Stop #${i + 1}"),
                        x = s.optDouble("x", 0.0),
                        y = s.optDouble("y", 0.0),
                        kind = s.optString("kind", "collectible"),
                        labelId = s.optInt("label_id", 0),
                        floorId = if (s.isNull("floor_id")) null else s.optInt("floor_id"),
                        floorName = s.optString("floor_name", ""),
                        isUnderground = s.optBoolean("is_underground", false),
                        note = s.optString("note", ""),
                        imgUrl = s.optString("img_url", ""),
                        sectionIdx = s.optInt("section_idx", 0),
                        sectionName = s.optString("section_name", ""),
                        sectionColor = s.optString("section_color", "#fde047"),
                    ),
                )
            }
            ActiveRoute(
                ok = o.optBoolean("ok", false),
                error = if (o.isNull("error")) null else o.optString("error"),
                filename = if (o.isNull("filename")) null else o.optString("filename"),
                title = o.optString("title", "Route"),
                mapId = o.optInt("map_id", 2),
                mapName = o.optString("map_name", ""),
                totalSections = o.optInt("total_sections", 1),
                stops = stops,
            )
        } catch (t: Throwable) {
            ActiveRoute(false, "Parse error: ${t.message}", null, "", 2, "", 0, emptyList())
        }
    }

    external fun nativeVersion(): String

    external fun nativeHasMapData(dataDir: String): Boolean

    external fun nativeHasCachedPins(dataDir: String, mapId: Int): Boolean

    external fun nativeSyncMapData(dataDir: String): String

    external fun nativeSyncProgress(): String

    external fun nativeInitTracker(dataDir: String, offline: Boolean): Boolean

    external fun nativeIsRelocatorReady(): Boolean

    /**
     * Zero-copy JNI call (`AndroidBitmap_lockPixels`).
     * Returns `[x, y, heading, confidence, layer_id]`.
     */
    external fun nativeProcessMinimapBitmap(bitmap: Bitmap, timestampSec: Double): DoubleArray

    external fun nativeLastDebugJson(): String

    external fun nativeGetMapMetaJson(mapId: Int): String

    external fun nativeGetColorTile(mapId: Int, zoom: Int, tx: Int, ty: Int): ByteArray?

    external fun nativeSyncMapPins(mapId: Int): String

    external fun nativeGetPinLabelsJson(dataDir: String, mapId: Int): String

    external fun nativeQueryNearbyPins(
        mapId: Int,
        worldX: Double,
        worldY: Double,
        radiusWorld: Double,
        categoryFilter: String,
        limit: Int,
    ): String

    external fun nativeFetchPinGuide(pinId: String, mapId: Int): String

    external fun nativeGetPinGuideImage(pinId: String): ByteArray?

    external fun nativeTryFullMapAnchor(bitmap: Bitmap, timestampSec: Double): String

    external fun nativeFetchPinTips(pinId: String, mapId: Int): String

    external fun nativeFetchGuideImageByUrl(url: String): ByteArray?

    external fun nativeGetUndergroundOverlayMetaJson(
        mapId: Int,
        worldX: Double,
        worldY: Double,
        floorId: Int,
    ): String

    external fun nativeGetUndergroundOverlayPng(mapId: Int, groupId: Int, floorId: Int): ByteArray?

    external fun nativeCycleUndergroundFloor(): String

    external fun nativeImportRouteJson(rawJson: String): String

    external fun nativeGenerateAutoRoute(
        mapId: Int,
        filterKey: String,
        startX: Double,
        startY: Double,
        maxStops: Int,
        excludeIdsCsv: String,
    ): String

    external fun nativeListSavedRoutes(): String

    external fun nativeLoadSavedRoute(filename: String): String

    fun autoCalibrateMinimap(bitmap: Bitmap): MinimapCalibrationResult {
        if (!isLoaded) {
            return MinimapCalibrationResult(false, 0, 0, 0, 0, 0, 0, 0.0, 0, bitmap.width, bitmap.height, "Native lib not loaded")
        }
        return try {
            val o = JSONObject(nativeAutoCalibrateMinimap(bitmap))
            MinimapCalibrationResult(
                ok = o.optBoolean("ok", false),
                cropX = o.optInt("crop_x", 0),
                cropY = o.optInt("crop_y", 0),
                cropSize = o.optInt("crop_size", 0),
                centerX = o.optInt("center_x", 0),
                centerY = o.optInt("center_y", 0),
                radius = o.optInt("radius", 0),
                ridgeScore = o.optDouble("ridge_score", 0.0),
                arrowPixels = o.optInt("arrow_pixels", 0),
                screenW = o.optInt("screen_w", bitmap.width),
                screenH = o.optInt("screen_h", bitmap.height),
                reason = if (o.isNull("reason")) null else o.optString("reason"),
            )
        } catch (t: Throwable) {
            MinimapCalibrationResult(false, 0, 0, 0, 0, 0, 0, 0.0, 0, bitmap.width, bitmap.height, "Error: ${t.message}")
        }
    }

    external fun nativeAutoCalibrateMinimap(bitmap: Bitmap): String

    external fun nativeDestroyTracker()
}
