package pl.lunatracker.app.ui

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import pl.lunatracker.app.R
import pl.lunatracker.app.maps.TRACKER_COLOR
import pl.lunatracker.app.maps.TrailSettings
import pl.lunatracker.app.protocol.MAX_RECENT_FIXES

private val counts = 2..MAX_RECENT_FIXES

/** Local display preferences only. No positions or pending radio commands are saved here. */
internal class AppSettings(context: Context) {
    private val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
    var trail by mutableStateOf(TrailSettings(
        enabled = prefs.getBoolean("trail_enabled", true),
        count = prefs.getInt("trail_count", MAX_RECENT_FIXES).coerceIn(counts),
        connected = prefs.getBoolean("trail_connected", false),
    ))
        private set

    fun saveTrail(value: TrailSettings) {
        if (value == trail) return
        trail = value
        prefs.edit {
            putBoolean("trail_enabled", value.enabled)
            putInt("trail_count", value.count)
            putBoolean("trail_connected", value.connected)
        }
    }
}

@Composable
internal fun AppSettingsPanel(trail: TrailSettings, save: (TrailSettings) -> Unit) {
    Text(stringResource(R.string.settings_app_title), Modifier.semantics { heading() },
        style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.settings_app_hint), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(horizontal = 14.dp)) {
            Row(Modifier.fillMaxWidth().toggleable(trail.enabled, role = Role.Switch,
                onValueChange = { save(trail.copy(enabled = it)) }).padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.settings_trail), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(checked = trail.enabled, onCheckedChange = null)
            }
            if (trail.enabled) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf(R.string.settings_trail_dots, R.string.settings_trail_path).forEachIndexed { index, label ->
                        val connected = index == 1
                        SegmentedButton(selected = trail.connected == connected,
                            onClick = { save(trail.copy(connected = connected)) },
                            shape = SegmentedButtonDefaults.itemShape(index, 2)) { Text(stringResource(label)) }
                    }
                }
                TrailPreview(trail)
                HorizontalDivider()
                SettingSlider(R.string.settings_trail_count, trail.count.toString(),
                    counts.map { it.toString() }, trail.count - counts.first) {
                    save(trail.copy(count = counts.first + it))
                }
            }
        }
    }
    if (trail.enabled) {
        Text(stringResource(if (trail.connected) R.string.settings_path_hint else R.string.settings_trail_hint),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun TrailPreview(trail: TrailSettings) {
    Canvas(Modifier.fillMaxWidth().height(64.dp)) {
        val step = minOf(26.dp.toPx(), (size.width - 16.dp.toPx()) / (trail.count - 1))
        fun point(age: Int) = Offset(center.x + ((trail.count - 1) / 2f - age) * step, center.y)
        val ink = Color(TRACKER_COLOR)
        if (trail.connected) {
            val start = point(trail.count - 1)
            val fade = Brush.horizontalGradient(listOf(ink.copy(alpha = trail.alpha(trail.count - 1)), ink), start.x, point(0).x)
            drawLine(fade, start, point(0), 4.dp.toPx(), StrokeCap.Round)
        } else for (age in trail.count - 1 downTo 1) {
            drawCircle(ink.copy(alpha = trail.alpha(age)), 4.dp.toPx(), point(age))
        }
        drawCircle(ink, 7.dp.toPx(), point(0))
    }
}
