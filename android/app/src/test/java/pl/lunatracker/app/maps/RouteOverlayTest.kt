package pl.lunatracker.app.maps

import org.junit.Assert.*
import org.junit.Test
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

class RouteOverlayTest {
    @Test fun aLoopFitsAllVerticesAndDoesNotFadeOrTruncateTheLine() {
        val path = (1..100).map { (it % 5).toDouble() to it.toDouble() } + (1.0 to 1.0)
        val overlay = RouteOverlay(path)
        assertEquals(overlay.start, overlay.end)
        assertEquals(listOf(0.0 to 1.0, 4.0 to 100.0), overlay.points)
        val line = overlay.line.features()!!.single().geometry() as LineString
        assertEquals(path.map { Point.fromLngLat(it.second, it.first) }, line.coordinates())
    }

    @Test fun aSingleFixAndStationaryReadingsNeedOnlyAMarker() {
        for (size in listOf(1, 10)) {
            val overlay = RouteOverlay(List(size) { 5.0 to 8.0 })
            assertEquals(listOf(5.0 to 8.0), overlay.points)
            assertTrue(overlay.line.features()!!.isEmpty())
        }
    }
}
