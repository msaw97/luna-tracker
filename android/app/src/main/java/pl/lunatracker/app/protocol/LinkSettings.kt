package pl.lunatracker.app.protocol

import kotlin.math.abs

data class SettingsReview(
    val applicable: LinkSettings?,
    val minRadioMs: Int,
    val suggestion: LinkSettings,
    val airtimePercent: Double,
    val aligned: Boolean,
)

data class LinkSettings(val gpsMs: Int = 1000, val radioMs: Int = 10000, val sf: Int = 7) {
    val cfg2: Boolean get() = this in extensions
    val canApply: Boolean get() = this in profiles
    val staleAfterMs: Int get() = 2 * maxOf(gpsMs, radioMs)
    val silentAfterMs: Int get() = 3 * radioMs

    // Only the CFG1 wire format uses whole seconds. CONFIG2 omits the telemetry marker.
    val commandValue: String get() = "$gpsMs:${if (cfg2) radioMs else radioMs / 1000}:$sf"
    val wire: String get() = if (cfg2) "M$commandValue" else commandValue

    companion object {
        private val legacyGps = listOf(1000, 5000, 10000, 30000, 60000, 300000)
        private val legacyRadio = listOf(1000, 2000, 3000, 5000, 10000, 15000, 30000, 60000, 120000, 300000)
        val gpsOptions = listOf(200, 500) + legacyGps
        val radioOptions = listOf(200, 400, 500, 800) + legacyRadio
        val factors = 5..10

        // 40 bytes, BW250, explicit header, CRC, preamble 16, CR 4/5. See docs/radio-evidence.md.
        private val airtimeUs = intArrayOf(14752, 25664, 45184, 85248, 160256, 300032)
        private fun airtime(sf: Int) = airtimeUs[sf - factors.first]
        private fun aligned(a: Int, b: Int) = maxOf(a, b) % minOf(a, b) == 0

        // New timing points are explicit, not the Cartesian product of the new slider ticks.
        private val extensions = setOf(
            LinkSettings(200, 1000, 7), LinkSettings(200, 800, 7),
            LinkSettings(500, 1000, 7), LinkSettings(500, 500, 6),
            LinkSettings(200, 400, 6), LinkSettings(200, 200, 5),
            LinkSettings(200, 1000, 6), LinkSettings(200, 400, 5),
            LinkSettings(200, 2000, 8), LinkSettings(200, 3000, 9),
            LinkSettings(200, 5000, 10), LinkSettings(200, 10000, 7),
        )
        private val profiles = buildSet {
            for (gps in legacyGps) for (radio in legacyRadio) for (sf in 7..10) {
                if (aligned(gps, radio) && airtime(sf) <= radio * 80) add(LinkSettings(gps, radio, sf))
            }
            addAll(extensions)
        }
        private val tokens = profiles.associateBy { it.wire } + mapOf(
            "1" to LinkSettings(radioMs = 1000), "10" to LinkSettings(), "300" to LinkSettings(300000, 300000),
        )

        fun parse(token: String, receiverCfg2: Boolean = false): LinkSettings? =
            tokens[token]?.takeIf { receiverCfg2 || !it.cfg2 }

        fun review(gpsMs: Int, radioMs: Int, sf: Int): SettingsReview {
            require(gpsMs in gpsOptions && radioMs in radioOptions && sf in factors)
            val selected = LinkSettings(gpsMs, radioMs, sf).takeIf { it.canApply }
            val sameFactor = profiles.filter { it.sf == sf }
            // Keep the selected SF. Prefer a LoRa-only adjustment; if the GPS/SF row
            // is empty (e.g. SF5 with 1 Hz), suggest both intervals together.
            val candidates = sameFactor.filter { it.gpsMs == gpsMs }.ifEmpty { sameFactor }
            val suggestion = candidates.minWith(compareBy({ abs(it.radioMs - radioMs) },
                { abs(it.gpsMs - gpsMs) }, { it.radioMs }))
            return SettingsReview(selected, sameFactor.minOf { it.radioMs }, suggestion,
                airtime(sf) / (radioMs * 10.0), aligned(gpsMs, radioMs))
        }
    }
}
