package pl.lunatracker.app.history

import kotlin.math.abs
import pl.lunatracker.app.maps.validPoint
import pl.lunatracker.app.protocol.Fix
import pl.lunatracker.app.tracking.distanceMeters

internal data class RouteSummary(
    val id: Long,
    val startMs: Long,
    val endMs: Long,
    val meters: Double,
    val count: Int,
)

// Even Eco can normally deliver three measurements in this window.
internal const val ROUTE_GAP_MS = 15 * 60_000L

/** Serialized with opt-in changes, session ends and deletes. Never resume a route from disk. */
internal class RouteRecorder(private val append: (RouteSummary, Fix) -> Long) {
    private var last: Fix? = null
    var current: RouteSummary? = null
        private set

    fun finish() {
        last = null
        current = null
    }

    fun record(fix: Fix) {
        if (!(fix.lat to fix.lon).validPoint()) return finish()
        val prior = last
        if (prior != null && fix.unixMs <= prior.unixMs) return
        val next = if (prior == null || fix.unixMs - prior.unixMs >= ROUTE_GAP_MS ||
            abs(fix.lon - prior.lon) > 180
        ) {
            RouteSummary(0, fix.unixMs, fix.unixMs, 0.0, 1)
        } else {
            val route = checkNotNull(current)
            route.copy(endMs = fix.unixMs, count = route.count + 1,
                meters = route.meters + distanceMeters(prior.lat, prior.lon, fix.lat, fix.lon))
        }
        // Advance only after both the point and the summary have committed.
        val id = append(next, fix)
        current = next.copy(id = id)
        last = fix
    }
}
