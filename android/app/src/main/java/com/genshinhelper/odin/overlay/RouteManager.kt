package com.genshinhelper.odin.overlay

import com.genshinhelper.odin.cv.ActiveRoute
import com.genshinhelper.odin.cv.MapPin
import com.genshinhelper.odin.cv.RouteStop
import kotlin.math.hypot

/**
 * Stateful in-game Farming Route runner (supports PC `.ghroute.json` imports and 1-click TSP auto-routes).
 *
 * Features:
 * - Tracks active stop index and auto-skips already-collected stops
 * - Auto-advances when you mark a stop collected OR walk within 14 m of a waypoint/teleport stop
 * - **Detour** mode: temporarily lock onto a nearby off-route chest/oculus and resume right where you left off!
 */
class RouteManager(private val collectedStore: CollectedPinsStore) {

    var activeRoute: ActiveRoute? = null
        private set

    var currentIndex: Int = 0
        private set

    var detourPin: MapPin? = null
        private set

    val isActive: Boolean
        get() = activeRoute != null && (activeRoute?.stops?.isNotEmpty() == true)

    fun startRoute(route: ActiveRoute) {
        activeRoute = route
        currentIndex = 0
        detourPin = null
        skipCollectedForward()
    }

    fun stopRoute() {
        activeRoute = null
        currentIndex = 0
        detourPin = null
    }

    fun currentStop(): RouteStop? {
        val r = activeRoute ?: return null
        if (r.stops.isEmpty()) return null
        return r.stops.getOrNull(currentIndex.coerceIn(0, r.stops.lastIndex))
    }

    fun currentTargetAsPin(playerX: Double, playerY: Double): MapPin? {
        detourPin?.let { return it }
        val st = currentStop() ?: return null
        val dist = if (!playerX.isNaN() && !playerY.isNaN()) {
            hypot(st.x - playerX, st.y - playerY)
        } else {
            0.0
        }
        return MapPin(
            id = st.id,
            labelId = st.labelId,
            name = st.name,
            category = when (st.kind) {
                "teleport", "waypoint" -> "waypoint"
                else -> "route"
            },
            x = st.x,
            y = st.y,
            dist = dist,
            floorId = st.floorId,
            isWaypoint = st.kind == "teleport" || st.kind == "waypoint",
        )
    }

    fun progressBadge(): String? {
        val r = activeRoute ?: return null
        if (r.stops.isEmpty()) return null
        return "[${currentIndex + 1}/${r.stops.size}]"
    }

    fun statusSummary(): String {
        val r = activeRoute ?: return "No active route"
        val done = r.stops.count { it.kind == "collectible" && collectedStore.isCollected(it.id) }
        val totalCollect = r.stops.count { it.kind == "collectible" }.coerceAtLeast(r.stops.size)
        return "${r.title} · Stop ${currentIndex + 1}/${r.stops.size} ($done/$totalCollect done)"
    }

    fun nextStop(): RouteStop? {
        val r = activeRoute ?: return null
        if (r.stops.isEmpty()) return null
        detourPin = null
        currentIndex = (currentIndex + 1) % r.stops.size
        return currentStop()
    }

    fun prevStop(): RouteStop? {
        val r = activeRoute ?: return null
        if (r.stops.isEmpty()) return null
        detourPin = null
        currentIndex = if (currentIndex <= 0) r.stops.lastIndex else currentIndex - 1
        return currentStop()
    }

    /** Called after the player marks a pin collected; clears detour or advances the route cleanly. */
    fun onPinMarked(pinId: String) {
        val detour = detourPin
        if (detour != null && detour.id == pinId) {
            detourPin = null
            return
        }
        val cur = currentStop() ?: return
        if (cur.id == pinId) {
            val r = activeRoute ?: return
            if (currentIndex + 1 < r.stops.size) {
                currentIndex++
                skipCollectedForward()
            }
        }
    }

    /**
     * Auto-advances teleport/waypoint stops (and non-HoYoLAB route markers) once the player
     * arrives within `14` world units. Returns the new stop if advanced.
     */
    fun checkProximityAdvance(playerX: Double, playerY: Double): RouteStop? {
        if (detourPin != null || playerX.isNaN() || playerY.isNaN()) return null
        val r = activeRoute ?: return null
        val cur = currentStop() ?: return null
        if (currentIndex + 1 >= r.stops.size) return null

        val isWaypointOrNoId = cur.kind == "teleport" || cur.kind == "waypoint" || !cur.id.all { it.isDigit() }
        if (!isWaypointOrNoId) return null

        val d = hypot(cur.x - playerX, cur.y - playerY)
        if (d <= 16.0) {
            currentIndex++
            skipCollectedForward()
            return currentStop()
        }
        return null
    }

    fun startDetour(pin: MapPin) {
        detourPin = pin
    }

    fun clearDetour() {
        detourPin = null
    }

    private fun skipCollectedForward() {
        val r = activeRoute ?: return
        while (currentIndex + 1 < r.stops.size) {
            val st = r.stops[currentIndex]
            if (st.kind == "collectible" && collectedStore.isCollected(st.id)) {
                currentIndex++
            } else {
                break
            }
        }
    }
}
