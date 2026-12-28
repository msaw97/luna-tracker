package pl.lunatracker.app.maps

import org.junit.Assert.*
import org.junit.Test
import org.maplibre.geojson.Feature
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import pl.lunatracker.app.protocol.Fix

class TrackerTrailTest {
    private val fixes = (1..10).map { Fix(1.0, it.toDouble(), it.toLong(), it.toLong()) }
    private val map: Fixes = Fixes(fixes, TrailSettings(), owner = 2.0 to 4.0, stale = false)
    private fun Fixes.features(): List<Feature> = trailGeometry().features.features().orEmpty()
    private fun Feature.alpha() = getNumberProperty("alpha").toFloat()

    @Test fun defaultDotsFadeWithAgeAndDoNotDuplicateTheCurrentMarker() {
        val dots = map.features()
        assertEquals(9, dots.size)
        dots.forEachIndexed { index, dot ->
            assertEquals(Point.fromLngLat(index + 1.0, 1.0), dot.geometry())
            assertEquals((index + 1) / 10f, dot.alpha(), 0.0001f)
        }
        assertEquals(listOf(1.0 to 10.0, 2.0 to 4.0), map.points)
        assertEquals(TRACKER_COLOR, map.trackerColor)
        assertEquals(STALE_COLOR, map.copy(stale = true).trackerColor)
    }

    @Test fun pathReplacesDotsAndEndsAtLatestEvenWithShorterWindow() {
        val path = map.copy(trail = TrailSettings(count = 4, connected = true))
        val line = path.features().single().geometry() as LineString
        assertEquals((7..10).map { Point.fromLngLat(it.toDouble(), 1.0) }, line.coordinates())
        assertEquals(listOf(0.25f, 0.5f, 0.75f, 1f), path.trailGeometry().gradient.map { it.alpha })
        assertEquals(map.points, path.points)
        assertEquals(map.tracker, path.copy(trail = path.trail.copy(enabled = false)).tracker)
    }

    @Test fun gradientUsesFixAgeEvenWithUnevenSpacing() {
        val path = map.copy(recent = listOf(fixes[0], fixes[1], fixes[5]), trail = TrailSettings(connected = true))
        assertEquals(listOf(FadeStop(0f, 0.8f), FadeStop(0.2f, 0.9f), FadeStop(1f, 1f)), path.trailGeometry().gradient)
    }

    @Test fun shortHistoriesUseAgeAndHidingTheTrailLeavesTheCurrentMarker() {
        for (connected in listOf(false, true)) {
            val style = TrailSettings(connected = connected)
            val start = map.copy(trail = style, recent = fixes.take(2))
            assertTrue(start.copy(recent = emptyList()).features().isEmpty())
            assertTrue(start.copy(recent = fixes.take(1)).features().isEmpty())
            fun Fixes.oldestAlpha() = if (connected) trailGeometry().gradient.first().alpha else features().single().alpha()
            assertEquals(0.9f, start.oldestAlpha(), 0.0001f)
            assertEquals(0.5f, start.copy(trail = style.copy(count = 2)).oldestAlpha(), 0.0001f)
            val hidden = start.copy(trail = style.copy(enabled = false))
            assertTrue(hidden.features().isEmpty())
            assertEquals(start.points, hidden.points)
        }
    }

    @Test fun coincidentReadingsDoNotStackOrCreateZeroLengthLines() {
        val stationary = map.copy(recent = listOf(fixes[0], fixes[1].copy(lon = 1.0), fixes[2]))
        assertEquals(0.9f, stationary.features().single().alpha(), 0.0001f)
        val path = stationary.copy(trail = TrailSettings(connected = true))
        assertEquals(listOf(FadeStop(0f, 0.9f), FadeStop(1f, 1f)), path.trailGeometry().gradient)
        assertTrue(path.copy(recent = stationary.recent.take(2)).features().isEmpty())
    }

    @Test fun longTrailsKeepTheSelectedWindowInBothStyles() {
        val recent = List(550) { Fix(1.0, it / 1000.0, it.toLong(), it.toLong()) }
        val dots = map.copy(recent = recent, trail = TrailSettings(count = 500))
        val features = dots.features()
        assertEquals(499, features.size)
        assertEquals(Point.fromLngLat(0.05, 1.0), features.first().geometry())
        val path = dots.copy(trail = dots.trail.copy(connected = true)).trailGeometry()
        val line = path.features.features()!!.single().geometry() as LineString
        assertEquals(500, line.coordinates().size)
        assertEquals(Point.fromLngLat(0.549, 1.0), line.coordinates().last())
        assertEquals(FadeStop(0f, 1f / 500), path.gradient.first())
        assertEquals(FadeStop(1f, 1f), path.gradient.last())
        assertTrue(path.gradient.zipWithNext().all { (a, b) -> a.progress < b.progress && a.alpha < b.alpha })
    }

    @Test fun pathNeverBridgesAnUnprojectableFixOrWrapsAcrossTheMap() {
        val path = map.copy(trail = TrailSettings(connected = true))
        val pole = fixes[1].copy(lat = 90.0)
        assertTrue(path.copy(recent = listOf(fixes[0], pole, fixes[2])).features().isEmpty())
        assertTrue(path.copy(recent = listOf(fixes[0].copy(lon = -179.9), fixes[1].copy(lon = 179.9))).features().isEmpty())
        val outside = path.copy(recent = fixes + pole)
        assertNull(outside.tracker)
        assertTrue(outside.features().isEmpty())
    }
}
