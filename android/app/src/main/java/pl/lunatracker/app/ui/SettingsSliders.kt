package pl.lunatracker.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import pl.lunatracker.app.R
import pl.lunatracker.app.protocol.LinkSettings

private val Teal = Color(0xFF086F62)
private val ThumbSize = 24.dp
private val factors = (7..10).toList()

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsSliders(draft: SettingsDraft, onEdit: (SettingsDraft) -> Unit) {
    val gps = LinkSettings.gpsOptions
    val radio = LinkSettings.radioOptions
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(horizontal = 14.dp)) {
            SettingSlider(
                label = R.string.settings_gps,
                value = stringResource(if (draft.gpsMs == 200) R.string.settings_five_hz else R.string.settings_every,
                    interval(draft.gpsMs)),
                ticks = gps.map { interval(it) }, index = gps.indexOf(draft.gpsMs),
            ) { onEdit(draft.copy(gpsMs = gps[it])) }
            HorizontalDivider()
            SettingSlider(
                label = R.string.settings_radio,
                value = stringResource(R.string.settings_every, interval(draft.radioMs)),
                ticks = radio.map { if (it == 200) interval(it) else (it / 1000).toString() },
                index = radio.indexOf(draft.radioMs),
            ) { onEdit(draft.copy(radioMs = radio[it])) }
            HorizontalDivider()
            SettingSlider(
                label = R.string.settings_range,
                value = stringResource(R.string.settings_sf, draft.sf),
                ticks = factors.map { stringResource(R.string.settings_sf, it) },
                index = factors.indexOf(draft.sf),
            ) { onEdit(draft.copy(sf = factors[it])) }
            FlowRow(Modifier.fillMaxWidth().padding(bottom = 14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.settings_short_packet), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.settings_long_range), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun SettingSlider(label: Int, value: String, ticks: List<String>, index: Int, select: (Int) -> Unit) {
    val title = stringResource(label)
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val dragged by interactions.collectIsDraggedAsState()
    val colors = SliderDefaults.colors(activeTrackColor = Teal, inactiveTrackColor = Color(0xFFDCE8E0),
        activeTickColor = Color.White, inactiveTickColor = MaterialTheme.colorScheme.outline)
    Column(Modifier.padding(top = 14.dp, bottom = 10.dp)) {
        // Move the entire value badge to its own line rather than squeezing the label or the value.
        FlowRow(Modifier.fillMaxWidth().clearAndSetSemantics { }, horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SettingIcon(label)
                Text(title, style = MaterialTheme.typography.titleSmall)
            }
            Surface(color = Color(0xFFE8F4EC), contentColor = Teal, shape = MaterialTheme.shapes.medium) {
                Text(value, Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            }
        }
        Slider(
            value = index.toFloat(),
            onValueChange = { select(it.roundToInt().coerceIn(ticks.indices)) },
            valueRange = 0f..ticks.lastIndex.toFloat(), steps = ticks.size - 2,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                contentDescription = title
                stateDescription = value
            },
            interactionSource = interactions, colors = colors,
            thumb = {
                Surface(Modifier.size(ThumbSize), shape = CircleShape, color = Color.White,
                    shadowElevation = if (focused || dragged) 5.dp else 1.dp,
                    border = BorderStroke(if (focused || dragged) 8.dp else 6.dp, Teal)) { }
            },
            track = { state ->
                SliderDefaults.Track(sliderState = state, modifier = Modifier.height(6.dp),
                    colors = colors, thumbTrackGapSize = 0.dp)
            },
        )
        TickLabels(ticks, index)
    }
}

/** Align labels to thumb centres. Stagger only when the measured text would collide at this font scale. */
@Composable
private fun TickLabels(ticks: List<String>, selected: Int) {
    Layout(modifier = Modifier.fillMaxWidth().clearAndSetSemantics { }, content = {
        ticks.forEachIndexed { index, text ->
            Text(text, maxLines = 1, softWrap = false, fontSize = 12.sp, lineHeight = 16.sp,
                color = if (selected == index) Teal else MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = if (selected == index) FontWeight.Bold else FontWeight.Normal)
        }
    }) { measurables, constraints ->
        val labels = measurables.map { it.measure(constraints.copy(minWidth = 0)) }
        val width = constraints.maxWidth
        val radius = ThumbSize.toPx() / 2
        val positions = labels.mapIndexed { i, label ->
            val center = radius + (width - 2 * radius) * i / labels.lastIndex
            (center - label.width / 2f).roundToInt().coerceIn(0, width - label.width)
        }
        val gap = 3.dp.roundToPx()
        val rows = (1..labels.size).first { stride ->
            (stride..labels.lastIndex).all { i ->
                positions[i] >= positions[i - stride] + labels[i - stride].width + gap
            }
        }
        val lineHeight = labels.maxOf { it.height }
        layout(width, rows * lineHeight) {
            labels.forEachIndexed { i, label -> label.placeRelative(positions[i], i % rows * lineHeight) }
        }
    }
}

@Composable
private fun SettingIcon(label: Int) {
    Canvas(Modifier.size(20.dp)) {
        val d = size.width / 24
        val pen = Stroke(2*d, cap = StrokeCap.Round)
        when (label) {
            R.string.settings_trail_count -> for (i in 0..2) {
                drawCircle(Teal.copy(alpha = (i + 1) / 3f), 2.8f*d, Offset((4 + 8*i)*d, 12*d))
            }
            R.string.settings_gps -> {
                drawCircle(Teal, 7.5f*d, style = pen)
                drawCircle(Teal, 2.5f*d, style = pen)
                for (i in listOf(2, 20)) {
                    drawLine(Teal, Offset(i*d, 12*d), Offset((i+2)*d, 12*d), pen.width)
                    drawLine(Teal, Offset(12*d, i*d), Offset(12*d, (i+2)*d), pen.width)
                }
            }
            R.string.settings_radio -> {
                drawCircle(Teal, 2.4f*d)
                drawLine(Teal, center, Offset(12*d, 22*d), pen.width)
                for (r in listOf(6*d, 10*d)) {
                    for (start in listOf(-45f, 135f)) drawArc(Teal, start, 90f, false,
                        Offset(center.x - r, center.y - r), Size(2*r, 2*r), style = pen)
                }
            }
            R.string.settings_range -> for (i in 0..3) {
                val x = (4 + 5.3f*i)*d
                drawLine(Teal, Offset(x, 19*d), Offset(x, (17 - 4.3f*i)*d), 3*d, StrokeCap.Round)
            }
        }
    }
}
