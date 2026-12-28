package pl.lunatracker.app.tracking

import kotlin.math.*
import pl.lunatracker.app.protocol.Fix
import pl.lunatracker.app.transport.LinkState

internal enum class Reception { OFFLINE, WAITING, NO_FIX, SILENT, STALE, CURRENT }

internal fun LinkState.reception(now: Long): Reception {
    if (!radio.ready || status != "READY") return Reception.OFFLINE
    val periodSeconds = radio.reportSeconds ?: return Reception.WAITING
    val last = radio.contactMs ?: return Reception.WAITING
    // Status-only reports keep contact alive even when the next GPS sample is not due yet.
    val fixInterval = maxOf(periodSeconds * 1000L, radio.settings?.gpsMs?.toLong() ?: 0L)
    return when {
        now - last >= periodSeconds * 3000L -> Reception.SILENT
        radio.fix == null -> Reception.NO_FIX
        radio.fix.ageMs(now) >= fixInterval * 2 -> Reception.STALE
        else -> Reception.CURRENT
    }
}

internal data class Walker(val lat: Double, val lon: Double, val accuracyM: Float, val timeMs: Long)
internal data class Direction(val distanceM: Double, val bearing: Double, val turn: Double?, val near: Boolean)

internal fun Double.compass() = ((this % 360.0) + 360.0) % 360.0

/** Great-circle distance and initial azimuth, not a path or a prediction of movement. */
internal fun direction(owner: Walker?, fix: Fix?, heading: Double?): Direction? {
    if (owner == null || fix == null) return null
    val from = Math.toRadians(owner.lat)
    val to = Math.toRadians(fix.lat)
    val delta = Math.toRadians(fix.lon - owner.lon)
    val distance = distanceMeters(owner.lat, owner.lon, fix.lat, fix.lon)
    val bearing = Math.toDegrees(atan2(sin(delta) * cos(to),
        cos(from) * sin(to) - sin(from) * cos(to) * cos(delta))).compass()
    // The GNSS accuracy of the collar is unknown.
    val near = distance <= max(10.0, owner.accuracyM.toDouble())
    val turn = heading?.takeUnless { near }?.let { (bearing - it + 180).compass() - 180 }
    return Direction(distance, bearing, turn, near)
}

internal fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val from = Math.toRadians(lat1)
    val to = Math.toRadians(lat2)
    val delta = Math.toRadians(lon2 - lon1)
    val a = sin((to - from) / 2).pow(2) + cos(from) * cos(to) * sin(delta / 2).pow(2)
    return 12_742_000 * asin(sqrt(a.coerceIn(0.0, 1.0)))
}
