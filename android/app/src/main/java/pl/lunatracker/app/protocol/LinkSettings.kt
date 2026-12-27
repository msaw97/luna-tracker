package pl.lunatracker.app.protocol

import kotlin.math.abs

/** The editor can compare 200 ms. The USB and RF formats only accept real operating points. */
data class SettingsReview(
    val applicable: LinkSettings?,
    val minRadioMs: Int,
    val suggestedRadioMs: Int,
    val airtimePercent: Double,
    val aligned: Boolean,
)

data class LinkSettings(val gpsMs: Int = 1000, val radioSeconds: Int = 10, val sf: Int = 7) {
    val wire: String get() = "$gpsMs:$radioSeconds:$sf"
    val canApply: Boolean get() = gpsMs in gpsOptions && gpsMs >= 1000 &&
        radioSeconds in 1..300 && radioSeconds * 1000 in radioOptions && sf in 7..10 &&
        fits(radioSeconds * 1000, sf) && aligned(gpsMs, radioSeconds * 1000)

    companion object {
        val gpsOptions = listOf(200, 1000, 5000, 10000, 30000, 60000, 300000)
        val radioOptions = listOf(200, 1000, 2000, 3000, 5000, 10000, 15000, 30000, 60000, 120000, 300000)

        // 40 bytes, BW250, explicit header, CRC, preamble 16, CR 4/5. See docs/radio-evidence.md.
        private val airtimeUs = intArrayOf(45184, 85248, 160256, 300032)
        private fun fits(ms: Int, sf: Int) = airtimeUs[sf - 7] <= ms * 80 // 8% report budget
        private fun aligned(a: Int, b: Int) = maxOf(a, b) % minOf(a, b) == 0

        fun review(gpsMs: Int, radioMs: Int, sf: Int): SettingsReview {
            require(gpsMs in gpsOptions && radioMs in radioOptions && sf in 7..10)
            val min = radioOptions.first { fits(it, sf) }
            val suggested = radioOptions.filter { it >= min && aligned(gpsMs, it) }.minBy { abs(it - radioMs) }
            val selected = LinkSettings(gpsMs, radioMs / 1000, sf).takeIf { it.canApply }
            return SettingsReview(selected, min, suggested, airtimeUs[sf - 7] / (radioMs * 10.0), aligned(gpsMs, radioMs))
        }

        fun parse(token: String): LinkSettings? {
            when (token) {
                "1" -> return LinkSettings(radioSeconds = 1)
                "10" -> return LinkSettings()
                "300" -> return LinkSettings(300000, 300, 7)
            }
            if (token.length !in 8..13) return null
            val parts = token.split(':', limit = 4)
            if (parts.size != 3) return null
            val config = LinkSettings(
                parts[0].toIntOrNull() ?: return null,
                parts[1].toIntOrNull() ?: return null,
                parts[2].toIntOrNull() ?: return null,
            )
            return config.takeIf { it.wire == token && it.canApply }
        }
    }
}
