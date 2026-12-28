package pl.lunatracker.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import pl.lunatracker.app.R
import pl.lunatracker.app.transport.LinkState

internal fun DrawScope.drawRadio(ink: Color) {
    val d = size.width / 24
    val pen = Stroke(1.8f * d)
    drawCircle(ink, 3*d, Offset(12*d, 7*d), style = pen)
    drawLine(ink, Offset(12*d, 10*d), Offset(12*d, 22*d), pen.width)
    for (start in listOf(-45f, 135f)) drawArc(ink, start, 90f, false,
        Offset(5*d, 0f), Size(14*d, 14*d), style = pen)
}

private fun DrawScope.drawPhone(ink: Color) {
    val d = size.width / 24
    drawRoundRect(ink, Offset(5*d, 2*d), Size(14*d, 20*d), CornerRadius(3*d), style = Stroke(1.8f*d))
    drawLine(ink, Offset(10*d, 18*d), Offset(14*d, 18*d), 1.8f*d)
}

private fun DrawScope.drawChip(ink: Color) {
    val d = size.width / 24
    val pen = 1.8f * d
    drawRoundRect(ink, Offset(5*d, 5*d), Size(14*d, 14*d), CornerRadius(2*d), style = Stroke(pen))
    drawRect(ink, Offset(9*d, 9*d), Size(6*d, 6*d), style = Stroke(pen))
    for (i in 8..16 step 4) {
        val p = i * d
        drawLine(ink, Offset(p, 2*d), Offset(p, 5*d), pen)
        drawLine(ink, Offset(p, 19*d), Offset(p, 22*d), pen)
        drawLine(ink, Offset(2*d, p), Offset(5*d, p), pen)
        drawLine(ink, Offset(19*d, p), Offset(22*d, p), pen)
    }
}

internal enum class EquipmentSection(val title: Int, val subtitle: Int) {
    SOFTWARE(R.string.section_software, R.string.app_name),
    FIRMWARE(R.string.section_firmware, R.string.radio_name),
    HARDWARE(R.string.section_hardware, R.string.hardware_title),
}

@Composable
internal fun EquipmentCard(section: EquipmentSection, content: @Composable ColumnScope.() -> Unit) {
    CardBlock {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val ink = MaterialTheme.colorScheme.primary
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceVariant) {
                Canvas(Modifier.padding(10.dp).size(24.dp)) {
                    when (section) {
                        EquipmentSection.SOFTWARE -> drawPhone(ink)
                        EquipmentSection.FIRMWARE -> drawRadio(ink)
                        EquipmentSection.HARDWARE -> drawChip(ink)
                    }
                }
            }
            Column {
                Text(stringResource(section.title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                Text(stringResource(section.subtitle),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        content()
    }
}

/** Let the value wrap below its label rather than truncating a build or a long release name. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VersionLine(label: Int, version: String?, unknown: Int = R.string.version_unchecked) {
    FlowRow(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.padding(end = 8.dp), style = MaterialTheme.typography.bodyLarge)
        if (version == null) {
            Text(stringResource(unknown), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium)
        } else {
            Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceVariant) {
                Text(version, Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    style = MaterialTheme.typography.titleSmall, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

@Composable
internal fun HardwareCard(link: LinkState) {
    EquipmentCard(EquipmentSection.HARDWARE) {
        ComponentGroup(R.string.ota_receiver) {
            ComponentLine(R.string.hardware_usb, R.string.hardware_usb_value)
        }
        ComponentGroup(R.string.ota_transmitter) {
            ComponentLine(R.string.hardware_gps, R.string.hardware_gps_value)
            ComponentLine(R.string.hardware_power, R.string.hardware_power_value)
        }
        HorizontalDivider()
        Text(stringResource(when {
            link.receiverReady -> R.string.hardware_ready
            link.status == "UNSUPPORTED" -> R.string.missing_host
            link.status == "PERMISSION" -> R.string.permission_usb
            link.status == "CONNECTING" || link.status == "HANDSHAKE" -> R.string.checking_usb
            else -> R.string.idle
        }), style = MaterialTheme.typography.titleMedium)
        if (link.receiverReady) ReceptionDetails(link.radio)
    }
}

@Composable
private fun ComponentGroup(title: Int, details: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
                Text(stringResource(title), Modifier.padding(horizontal = 12.dp, vertical = 6.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium)
            }
            HorizontalDivider(Modifier.weight(1f))
        }
        ComponentLine(R.string.hardware_board, R.string.hardware_board_value)
        ComponentLine(R.string.hardware_radio, R.string.hardware_radio_value)
        ComponentLine(R.string.hardware_antenna, R.string.hardware_antenna_value)
        details()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ComponentLine(label: Int, value: Int) {
    FlowRow(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.padding(end = 12.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(value), style = MaterialTheme.typography.titleSmall)
    }
}
