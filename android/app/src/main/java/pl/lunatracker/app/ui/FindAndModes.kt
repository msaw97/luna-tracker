package pl.lunatracker.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import pl.lunatracker.app.R
import pl.lunatracker.app.tracking.Direction

@Composable
internal fun FindCard(target: Direction?, historical: Boolean, ageMs: Long?) {
    CardBlock(R.string.find_title) {
        if (historical) Text(stringResource(R.string.historical_fix), color = MaterialTheme.colorScheme.error)
        Text(stringResource(R.string.since_gps) + ": " + timeAgo(ageMs))
        if (target == null) {
            Text(stringResource(R.string.need_positions))
            return@CardBlock
        }
        Text(distance(target.distanceM), style = MaterialTheme.typography.displayMedium)
        if (target.near) {
            Text(stringResource(R.string.near))
            return@CardBlock
        }
        val turn = target.turn
        if (turn != null) {
            val ink = MaterialTheme.colorScheme.primary
            val field = MaterialTheme.colorScheme.secondaryContainer
            Canvas(Modifier.align(Alignment.CenterHorizontally).size(156.dp).rotate(turn.toFloat())) {
                val r = size.minDimension / 2
                drawCircle(field)
                drawPath(Path().apply {
                    moveTo(r, r * 0.18f)
                    lineTo(r * 1.53f, r * 1.55f)
                    lineTo(r, r * 1.29f)
                    lineTo(r * 0.47f, r * 1.55f)
                    close()
                }, ink)
            }
            Text(when {
                abs(turn) < 7 -> stringResource(R.string.straight)
                turn > 0 -> stringResource(R.string.turn_right, turn.roundToInt())
                else -> stringResource(R.string.turn_left, abs(turn).roundToInt())
            }, style = MaterialTheme.typography.titleLarge)
        } else Text(stringResource(R.string.no_heading))
        Text(stringResource(R.string.bearing, target.bearing.roundToInt() % 360))
    }
}

private enum class Mode(val label: Int, val gps: Int, val fixed: Int, val regular: Int, val early: Int, val metres: Int) {
    WALK(R.string.mode_walk, 30, 60, 60, 30, 75),
    ACTIVE(R.string.mode_fast, 1, 10, 30, 10, 25),
    ECO(R.string.mode_eco, 120, 300, 300, 120, 150),
}

@Composable
internal fun Modes() {
    var mode by rememberSaveable { mutableStateOf(Mode.WALK) }
    var adaptive by rememberSaveable { mutableStateOf(false) }
    Text(stringResource(R.string.mode_preview), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.mode_help))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Mode.entries.forEach { option ->
            FilterChip(mode == option, { mode = option }, { Text(stringResource(option.label)) })
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.adaptive), Modifier.weight(1f))
        Switch(checked = adaptive, onCheckedChange = { adaptive = it })
    }
    Text(stringResource(R.string.timing, mode.gps, if (adaptive) mode.regular else mode.fixed),
        style = MaterialTheme.typography.titleMedium)
    if (adaptive) Text(stringResource(R.string.adaptive_rule, mode.early, mode.metres))
    Text(stringResource(R.string.power_cost))
}
