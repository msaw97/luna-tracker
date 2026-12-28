package pl.lunatracker.app.ui

import org.junit.Assert.*
import org.junit.Test
import pl.lunatracker.app.protocol.RECENT_FIX_COUNTS

class TrailCountTest {
    @Test fun acceptsWholeNumbersBeyondTheOldSlider() {
        for (n in listOf(2, 10, 11, 50, 200, RECENT_FIX_COUNTS.last)) {
            assertEquals(n, parseTrailCount(n.toString()))
        }
    }

    @Test fun rejectsIncompleteMalformedAndOversizedInputInsteadOfClamping() {
        for (value in listOf("", "0", "1", "-3", "+4", "1.5", "2x", "9999999999999",
            (RECENT_FIX_COUNTS.last + 1).toString())) {
            assertNull(value, parseTrailCount(value))
        }
    }
}
