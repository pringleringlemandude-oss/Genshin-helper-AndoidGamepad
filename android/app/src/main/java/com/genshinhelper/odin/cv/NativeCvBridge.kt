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

    external fun nativeDestroyTracker()
}
