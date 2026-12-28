package pl.lunatracker.app.ui

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import pl.lunatracker.app.history.RouteSummary

class RouteDatesTest {
    private val zone = ZoneId.of("Europe/Warsaw")
    private val dates = RouteDates(Locale.forLanguageTag("pl-PL"), zone)
    private val start = Instant.parse("2026-12-26T22:59:15Z").toEpochMilli()

    @Test fun shortWalkDoesNotShowTwoIdenticalMinutes() {
        val route = RouteSummary(1, start, start + 10_000, 20.0, 2)
        assertEquals("23:59:15", dates.start(route))
        assertEquals("23:59:25", dates.end(route))
    }

    @Test fun crossingLocalMidnightShowsTheEndDateOnlyWhenNeeded() {
        val route = RouteSummary(1, start, start + 60_000, 20.0, 2)
        assertEquals("23:59", dates.start(route))
        assertEquals("${dates.day(route.endMs)} · 00:00", dates.end(route))
        assertNotEquals(dates.day(route.startMs), dates.day(route.endMs))
        val utc = RouteDates(Locale.US, ZoneId.of("UTC"))
        assertEquals("23:00", utc.end(route))
    }
}
