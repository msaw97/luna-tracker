package pl.lunatracker.app.protocol

import org.junit.Assert.*
import org.junit.Test

class LinkSettingsTest {
    @Test fun everySliderCombinationUsesTheRadioAndSamplingLimits() {
        var applied = 0
        for (gps in LinkSettings.gpsOptions) for (radio in LinkSettings.radioOptions) for (sf in 7..10) {
            val review = LinkSettings.review(gps, radio, sf)
            val min = listOf(1000, 2000, 3000, 5000)[sf - 7]
            assertEquals(min, review.minRadioMs)
            val aligned = gps % radio == 0 || radio % gps == 0
            assertEquals(aligned, review.aligned)
            assertEquals(gps != 200 && aligned && radio >= min, review.applicable != null)
            val next = LinkSettings.review(gps, review.suggestedRadioMs, sf)
            assertTrue(next.aligned && next.airtimePercent <= 8.0)
            review.applicable?.let {
                assertEquals(it, LinkSettings.parse(it.wire))
                assertEquals(radio, it.radioSeconds * 1000)
                applied++
            }
        }
        assertEquals(188, applied)
        assertEquals(22.592, LinkSettings.review(1000, 200, 7).airtimePercent, 0.00001)
    }

    @Test fun exactTokensOnly() {
        assertEquals(LinkSettings(), LinkSettings.parse("10"))
        assertEquals(LinkSettings(300000, 300), LinkSettings.parse("300"))
        assertEquals(LinkSettings(1000, 1), LinkSettings.parse("1"))
        for (bad in listOf("0.2", "1:1:7", "200:10:7", "1000:0:7", "1000:1:8", "1000:1:11",
            "1000:01:7", "1000:+1:7", "1000:1:7:", "1000:1:7 ", "001000:1:7", "300000:120:8")) {
            assertNull(bad, LinkSettings.parse(bad))
        }
    }
}
