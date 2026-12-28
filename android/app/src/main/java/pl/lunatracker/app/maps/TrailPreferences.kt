package pl.lunatracker.app.maps

import android.content.Context
import androidx.core.content.edit
import pl.lunatracker.app.protocol.DEFAULT_RECENT_FIXES
import pl.lunatracker.app.protocol.RECENT_FIX_COUNTS

/** Shared by the settings panel and the USB reader. No coordinates are stored here. */
internal class TrailPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
    val count: Int get() = prefs.getInt("trail_count", DEFAULT_RECENT_FIXES).coerceIn(RECENT_FIX_COUNTS)

    fun read() = TrailSettings(
        enabled = prefs.getBoolean("trail_enabled", true),
        count = count,
        connected = prefs.getBoolean("trail_connected", false),
    )

    fun save(value: TrailSettings) = prefs.edit {
        putBoolean("trail_enabled", value.enabled)
        putInt("trail_count", value.count)
        putBoolean("trail_connected", value.connected)
    }
}
