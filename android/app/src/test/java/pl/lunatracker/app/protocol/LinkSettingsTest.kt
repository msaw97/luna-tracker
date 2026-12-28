package pl.lunatracker.app.protocol

import org.junit.Assert.*
import org.junit.Test

class LinkSettingsTest {
    private val fast = setOf(
        "200:1000:7", "200:800:7", "500:1000:7", "500:500:6", "200:400:6", "200:200:5",
        "200:1000:6", "200:400:5", "200:2000:8", "200:3000:9", "200:5000:10", "200:10000:7",
    )

    @Test fun allLegacyOperatingPointsRetainTheirWireFormatAndDefaults() {
        assertEquals(LinkSettings(1000, 10000, 7), LinkSettings())
        var count = 0
        for (gps in listOf(1000, 5000, 10000, 30000, 60000, 300000)) {
            for (seconds in listOf(1, 2, 3, 5, 10, 15, 30, 60, 120, 300)) for (sf in 7..10) {
                val radio = seconds * 1000
                val expected = seconds >= listOf(1, 2, 3, 5)[sf - 7] && (gps % radio == 0 || radio % gps == 0)
                val token = "$gps:$seconds:$sf"
                val value = LinkSettings(gps, radio, sf).takeIf { expected }
                assertEquals(value, LinkSettings.review(gps, radio, sf).applicable)
                assertEquals(value, LinkSettings.parse(token))
                assertEquals(value, LinkSettings.parse(token, receiverCfg2 = true))
                if (value != null) {
                    assertFalse(value.cfg2)
                    assertEquals(token, value.wire)
                    assertEquals(token, value.commandValue)
                    count++
                }
            }
        }
        assertEquals(188, count)
    }

    @Test fun everySliderCombinationHasAValidSuggestionAndOnlyTwelveAreNew() {
        val extended = mutableSetOf<String>()
        var applied = 0
        for (gps in LinkSettings.gpsOptions) for (radio in LinkSettings.radioOptions) for (sf in 5..10) {
            val review = LinkSettings.review(gps, radio, sf)
            assertEquals(listOf(200, 400, 800, 2000, 3000, 5000)[sf - 5], review.minRadioMs)
            val us = listOf(14752, 25664, 45184, 85248, 160256, 300032)[sf - 5]
            assertEquals(us / (radio * 10.0), review.airtimePercent, 0.00001)
            assertEquals(gps % radio == 0 || radio % gps == 0, review.aligned)
            val suggestion = review.suggestion
            assertEquals(sf, suggestion.sf)
            val next = LinkSettings.review(suggestion.gpsMs, suggestion.radioMs, suggestion.sf)
            assertTrue(next.aligned && next.airtimePercent <= 8.0)
            assertEquals(suggestion, next.applicable)
            review.applicable?.let {
                assertEquals(suggestion, it)
                assertEquals(LinkSettings(gps, radio, sf), it)
                assertEquals(it, LinkSettings.parse(it.wire, receiverCfg2 = true))
                if (it.cfg2) {
                    extended.add(it.commandValue)
                    assertEquals("M$gps:$radio:$sf", it.wire)
                    assertNull(LinkSettings.parse(it.wire))
                    assertNull(LinkSettings.parse(it.commandValue, receiverCfg2 = true))
                }
                applied++
            }
        }
        assertEquals(fast, extended)
        assertEquals(188 + fast.size, applied)
        assertEquals(22.592, LinkSettings.review(1000, 200, 7).airtimePercent, 0.00001)
        assertEquals(7.376, LinkSettings.review(200, 200, 5).airtimePercent, 0.00001)
    }

    @Test fun nearestValidRadioOrACompleteAlternativeIfGpsAndSfCannotWorkTogether() {
        assertEquals(LinkSettings(200, 800, 7), LinkSettings.review(200, 500, 7).suggestion)
        assertEquals(LinkSettings(200, 400, 6), LinkSettings.review(200, 500, 6).suggestion)
        assertEquals(LinkSettings(1000, 1000, 7), LinkSettings.review(1000, 800, 7).suggestion)
        assertEquals(LinkSettings(1000, 5000, 10), LinkSettings.review(1000, 1000, 10).suggestion)
        assertEquals(LinkSettings(200, 200, 5), LinkSettings.review(1000, 200, 5).suggestion)
        assertEquals(LinkSettings(500, 500, 6), LinkSettings.review(1000, 500, 6).suggestion)
    }

    @Test fun exactTokensOnly() {
        assertEquals(LinkSettings(), LinkSettings.parse("10"))
        assertEquals(LinkSettings(300000, 300000), LinkSettings.parse("300"))
        assertEquals(LinkSettings(1000, 1000), LinkSettings.parse("1"))
        for (bad in listOf("0.2", "1:1:7", "200:10:7", "1000:0:7", "1000:1:8", "1000:1:11",
            "1000:01:7", "1000:+1:7", "1000:1:7:", "1000:1:7 ", "001000:1:7", "300000:120:8",
            "M200:500:6", "M200:200:6", "M500:500:5", "M200:0800:7", "M200:800:07", "M200:800:7 ",
            "M200:800:7:", "M1000:1000:7", "M1000:1:7", "U200:800:7", "M10", "m200:800:7")) {
            assertNull(bad, LinkSettings.parse(bad, receiverCfg2 = true))
        }
    }
}
