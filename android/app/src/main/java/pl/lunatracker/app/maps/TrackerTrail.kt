package pl.lunatracker.app.maps

import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.hypot
import kotlin.math.tan
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import pl.lunatracker.app.protocol.DEFAULT_RECENT_FIXES
import pl.lunatracker.app.protocol.Fix

internal val OWNER_COLOR = 0xff1255b5.toInt()
internal val TRACKER_COLOR = 0xffb30d58.toInt()
internal val STALE_COLOR = 0xff754e18.toInt()

internal data class TrailSettings(
    val enabled: Boolean = true,
    val count: Int = DEFAULT_RECENT_FIXES,
    val connected: Boolean = false,
) {
    // Age is measured in accepted fixes. Zero is the full-opacity current marker.
    fun alpha(age: Int) = (count - age).toFloat() / count
}

internal data class FadeStop(val progress: Float, val alpha: Float)
internal data class TrailGeometry(val features: FeatureCollection, val gradient: List<FadeStop> = emptyList())

internal data class Fixes(
    val recent: List<Fix>,
    val trail: TrailSettings,
    val owner: Pair<Double, Double>?,
    val stale: Boolean,
) : MapOverlay {
    val tracker = recent.lastOrNull()?.let { it.lat to it.lon }?.takeIf { it.validPoint() }
    // Only the two main markers affect camera fitting and coverage warnings.
    override val points = listOfNotNull(tracker, owner)
    val trackerColor get() = if (stale) STALE_COLOR else TRACKER_COLOR

    fun trailGeometry(): TrailGeometry {
        if (!trail.enabled || tracker == null || recent.size < 2) return emptyTrail
        val visible = recent.takeLast(trail.count).map { fix ->
            if ((fix.lat to fix.lon).validPoint()) Point.fromLngLat(fix.lon, fix.lat) else null
        }
        if (trail.connected) return path(visible)
        // Keep only the newest occurrence of each position in one pass, including the marker.
        val seen = hashSetOf(visible.last())
        val dots = (visible.lastIndex - 1 downTo 0).mapNotNull { index ->
            val point = visible[index] ?: return@mapNotNull null
            if (!seen.add(point)) return@mapNotNull null
            Feature.fromGeometry(point).apply {
                addNumberProperty("alpha", trail.alpha(visible.lastIndex - index))
            }
        }.asReversed()
        return TrailGeometry(FeatureCollection.fromFeatures(dots))
    }

    private fun path(visible: List<Point?>): TrailGeometry {
        // One continuous stroke avoids dark overlaps at the joins of translucent segments.
        val indices = mutableListOf<Int>()
        for (i in visible.indices.reversed()) {
            val point = visible[i] ?: break
            val newer = visible.getOrNull(i + 1)
            if (newer != null && abs(newer.longitude() - point.longitude()) > 180) break
            if (point != newer) indices.add(i)
        }
        if (indices.size < 2) return emptyTrail
        indices.reverse()
        val points = indices.map { visible[it]!! }
        // MapLibre line-progress measures Web Mercator distance. Use sample ages for the fade.
        fun Point.y() = asinh(tan(Math.toRadians(latitude())))
        val lengths = points.zipWithNext { a, b ->
            hypot(Math.toRadians(b.longitude() - a.longitude()), b.y() - a.y())
        }.runningFold(0.0, Double::plus)
        // Bound the MapLibre style expression, not the number of vertices in the path.
        val steps = minOf(indices.lastIndex, 128)
        val stops = (0..steps).map { step ->
            val i = step * indices.lastIndex / steps
            FadeStop((lengths[i] / lengths.last()).toFloat(), trail.alpha(visible.lastIndex - indices[i]))
        }.distinctBy { it.progress }
        val line = Feature.fromGeometry(LineString.fromLngLats(points))
        return TrailGeometry(FeatureCollection.fromFeature(line), stops)
    }
}

private val emptyTrail = TrailGeometry(FeatureCollection.fromFeatures(emptyList()))
