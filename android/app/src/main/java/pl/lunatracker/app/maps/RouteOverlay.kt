package pl.lunatracker.app.maps

import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

internal sealed interface MapOverlay {
    /** At most two markers or diagonally opposite bounds, for camera and region checks. */
    val points: List<Pair<Double, Double>>
}

internal val START_COLOR = 0xff0b4740.toInt()

/** Independent of the live trail, phone and recency settings. Build once off the UI thread. */
internal class RouteOverlay(path: List<Pair<Double, Double>>) : MapOverlay {
    val single = path.size == 1
    val start = path.first()
    val end = path.last()
    private val southWest = path.minOf { it.first } to path.minOf { it.second }
    private val northEast = path.maxOf { it.first } to path.maxOf { it.second }
    override val points = listOf(southWest, northEast).distinct()
    val line: FeatureCollection = if (points.size == 1) FeatureCollection.fromFeatures(emptyList()) else {
        val vertices = path.map { Point.fromLngLat(it.second, it.first) }
        FeatureCollection.fromFeature(Feature.fromGeometry(LineString.fromLngLats(vertices)))
    }
}
