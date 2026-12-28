package pl.lunatracker.app.ui

import android.content.Context
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import pl.lunatracker.app.AppLanguage
import pl.lunatracker.app.R
import pl.lunatracker.app.appLanguage
import pl.lunatracker.app.selectLanguage
import pl.lunatracker.app.maps.TRACKER_COLOR
import pl.lunatracker.app.maps.TrailPreferences
import pl.lunatracker.app.maps.TrailSettings
import pl.lunatracker.app.protocol.RECENT_FIX_COUNTS

internal fun parseTrailCount(text: String): Int? =
    text.takeIf { it.all(Char::isDigit) }?.toIntOrNull()?.takeIf { it in RECENT_FIX_COUNTS }

/** Local display preferences only. No positions or pending radio commands are saved here. */
internal class AppSettings(context: Context) {
    private val prefs = TrailPreferences(context)
    var trail by mutableStateOf(prefs.read())
        private set

    fun saveTrail(value: TrailSettings) {
        if (value == trail) return
        trail = value
        prefs.save(value)
    }
}

@Composable
internal fun AppSettingsPanel(app: AppSettings) {
    val trail = app.trail
    Text(stringResource(R.string.settings_app_title), Modifier.semantics { heading() },
        style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.settings_app_hint), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    LanguagePicker()
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(horizontal = 14.dp)) {
            Row(Modifier.fillMaxWidth().toggleable(trail.enabled, role = Role.Switch,
                onValueChange = { app.saveTrail(app.trail.copy(enabled = it)) }).padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.settings_trail), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(checked = trail.enabled, onCheckedChange = null)
            }
            if (trail.enabled) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf(R.string.settings_trail_dots, R.string.settings_trail_path).forEachIndexed { index, label ->
                        val connected = index == 1
                        SegmentedButton(selected = trail.connected == connected,
                            onClick = { app.saveTrail(app.trail.copy(connected = connected)) },
                            shape = SegmentedButtonDefaults.itemShape(index, 2)) { Text(stringResource(label)) }
                    }
                }
                TrailCountField(app)
            }
        }
    }
    if (trail.enabled) {
        Text(stringResource(R.string.settings_trail_hint),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun LanguagePicker() {
    val activity = LocalActivity.current ?: return
    val focus = LocalFocusManager.current
    var selected by remember(activity) { mutableStateOf(activity.appLanguage()) }
    // A switch between System and the same explicit language need not recreate the activity.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { selected = activity.appLanguage() }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.settings_language), style = MaterialTheme.typography.titleMedium)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            AppLanguage.entries.forEachIndexed { index, language ->
                SegmentedButton(
                    selected = selected == language,
                    onClick = {
                        focus.clearFocus()
                        selected = language
                        activity.selectLanguage(language)
                    },
                    shape = SegmentedButtonDefaults.itemShape(index, AppLanguage.entries.size),
                ) { Text(stringResource(language.label)) }
            }
        }
    }
}

@Composable
private fun TrailCountField(app: AppSettings) {
    val focus = LocalFocusManager.current
    var draft by rememberSaveable { mutableStateOf<String?>(null) }
    val text = draft ?: app.trail.count.toString()
    val count = parseTrailCount(text)
    // Don't trim a live trail to 2 while the user is still typing 200.
    fun finish() {
        draft?.let(::parseTrailCount)?.let { app.saveTrail(app.trail.copy(count = it)) }
        draft = null
    }
    DisposableEffect(app) { onDispose { finish() } }
    TrailPreview(app.trail.copy(count = count ?: app.trail.count))
    OutlinedTextField(
        value = text,
        onValueChange = { draft = it },
        modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp).onFocusChanged { if (!it.isFocused) finish() },
        label = { Text(stringResource(R.string.settings_trail_count)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { if (count != null) focus.clearFocus() }),
        isError = count == null,
        supportingText = if (count != null) null else ({
            Text(stringResource(R.string.settings_trail_count_error, RECENT_FIX_COUNTS.first, RECENT_FIX_COUNTS.last))
        }),
    )
}

@Composable
private fun TrailPreview(trail: TrailSettings) {
    Canvas(Modifier.fillMaxWidth().height(64.dp)) {
        val width = (size.width - 16.dp.toPx()).coerceAtLeast(1f)
        val intervals = minOf(trail.count - 1, (width / 12.dp.toPx()).toInt().coerceAtLeast(1))
        val step = minOf(26.dp.toPx(), width / intervals)
        fun point(i: Int) = Offset(center.x + (intervals / 2f - i) * step, center.y)
        val ink = Color(TRACKER_COLOR)
        if (trail.connected) {
            val start = point(intervals)
            val fade = Brush.horizontalGradient(listOf(ink.copy(alpha = trail.alpha(trail.count - 1)), ink), start.x, point(0).x)
            drawLine(fade, start, point(0), 4.dp.toPx(), StrokeCap.Round)
        } else for (i in intervals downTo 1) {
            val age = i * (trail.count - 1) / intervals
            drawCircle(ink.copy(alpha = trail.alpha(age)), 4.dp.toPx(), point(i))
        }
        drawCircle(ink, 7.dp.toPx(), point(0))
    }
}
