package pl.lunatracker.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import pl.lunatracker.app.R
import pl.lunatracker.app.protocol.Snapshot
import pl.lunatracker.app.tracking.*
import pl.lunatracker.app.transport.LinkState

internal val LinkState.receiverReady: Boolean get() = status == "READY" && radio.ready
internal val LinkState.receiverActive: Boolean get() = when (status) {
    "READY", "PERMISSION", "CONNECTING", "HANDSHAKE" -> true
    else -> false
}

private fun LinkState.message(reception: Reception): Pair<Int, Int?> = when (reception) {
    Reception.CURRENT -> R.string.current_fix to null
    Reception.STALE -> R.string.old_fix to R.string.fix_hint
    Reception.SILENT -> R.string.lost_radio to R.string.lost_hint
    Reception.WAITING -> R.string.monitoring to null
    Reception.NO_FIX -> R.string.no_fix to R.string.fix_hint
    Reception.OFFLINE -> when (status) {
        "IDLE", "STOPPED" -> R.string.idle to R.string.idle_hint
        "UNSUPPORTED" -> R.string.missing_host to R.string.missing_host_hint
        "MISSING" -> R.string.disconnected to R.string.idle_hint
        "MULTIPLE" -> R.string.ambiguous to R.string.ambiguous_hint
        "PERMISSION" -> R.string.permission_usb to R.string.permission_hint
        "DENIED" -> R.string.denied_usb to R.string.permission_hint
        "HANDSHAKE", "CONNECTING" -> R.string.checking_usb to null
        "DETACHED" -> R.string.removed_usb to R.string.usb_retry
        "TIMEOUT" -> R.string.timeout_usb to R.string.timeout_hint
        "REBOOTED" -> R.string.reboot_usb to R.string.usb_retry
        else -> R.string.usb_error to R.string.usb_retry
    }
}

@Composable
internal fun age(ms: Long?): String {
    val elapsed = ms?.coerceAtLeast(0) ?: return "—"
    if (elapsed < 10000) return interval(elapsed.toInt())
    val s = elapsed / 1000
    return when {
        s < 60 -> stringResource(R.string.seconds_fmt, s)
        s < 3600 -> stringResource(R.string.minutes_fmt, s / 60, s % 60)
        else -> stringResource(R.string.hours_fmt, s / 3600, s / 60 % 60)
    }
}

@Composable
internal fun timeAgo(ms: Long?): String = if (ms == null) "—" else stringResource(R.string.time_ago, age(ms))

@Composable
internal fun distance(m: Double?): String = when {
    m == null -> "—"
    m < 1000 -> stringResource(R.string.range_m, m.roundToInt())
    else -> stringResource(R.string.range_km, m / 1000)
}

@Composable
internal fun RowScope.Metric(label: Int, value: String) {
    Column(Modifier.weight(1f)) {
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
internal fun ConnectionCard(
    link: LinkState, reception: Reception, now: Long, target: Direction?,
    connect: () -> Unit, disconnect: () -> Unit,
) {
    val (title, hint) = link.message(reception)
    val historical = link.radio.fix != null && reception != Reception.CURRENT
    val background = when {
        historical || reception == Reception.SILENT -> Color(0xFFFFE6B9)
        reception == Reception.CURRENT -> MaterialTheme.colorScheme.secondaryContainer
        else -> Color(0xFFE0ECE5)
    }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
        color = background, contentColor = Color(0xFF0B3735)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
            if (historical && reception != Reception.STALE) Text(stringResource(R.string.historical_fix))
            if (hint != null) Text(stringResource(hint), style = MaterialTheme.typography.bodyMedium)
            if (link.radio.gpsRateUnverified) Text(stringResource(R.string.settings_unverified))
            if (link.radio.contactMs != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Metric(R.string.since_gps, timeAgo(link.radio.fix?.ageMs(now)))
                    Metric(R.string.since_radio, timeAgo(now - link.radio.contactMs))
                    if (target != null) Metric(R.string.distance, distance(target.distanceM))
                }
            }
            if (link.receiverActive) {
                TextButton(onClick = disconnect, modifier = Modifier.align(Alignment.End)) {
                    Text(stringResource(R.string.stop_listening))
                }
            } else Button(onClick = connect, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.connect)) }
        }
    }
}

@Composable
internal fun ReceptionDetails(radio: Snapshot) {
    val settings = radio.settings
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.reception_details), style = MaterialTheme.typography.titleLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Metric(R.string.rf_count, radio.packets.toString())
            Metric(R.string.fix_count, radio.measurements.toString())
        }
        if (radio.contactMs != null) {
            Text(stringResource(R.string.radio_info, radio.rssi?.toString() ?: "—", radio.snr?.toString() ?: "—"))
        }
        radio.fix?.let { fix ->
            HorizontalDivider()
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Metric(R.string.arrival_age, age(fix.ageAtReceiptMs))
                Metric(R.string.arrival_gap, age(radio.fixGapMs))
            }
        }
        if (settings == null) {
            Text(stringResource(R.string.wait_period), style = MaterialTheme.typography.bodyMedium)
        } else {
            Text(stringResource(R.string.settings_observed), style = MaterialTheme.typography.labelLarge)
            Text(settingsSummary(settings), style = MaterialTheme.typography.titleMedium)
            if (radio.gpsRateUnverified) Text(stringResource(R.string.settings_unverified))
            Text(stringResource(R.string.alerts_info, interval(settings.staleAfterMs), interval(settings.silentAfterMs)),
                style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
internal fun PhoneCard(phone: Phone) {
    CardBlock(R.string.phone) {
        when (phone.status) {
            GpsStatus.VIRTUAL -> Text(stringResource(R.string.phone_virtual))
            GpsStatus.AVAILABLE -> Text(stringResource(R.string.phone_ready, phone.owner!!.accuracyM.roundToInt()))
            GpsStatus.WAITING -> Text(stringResource(R.string.phone_waiting))
            GpsStatus.DENIED -> Text(stringResource(R.string.phone_denied))
            GpsStatus.DISABLED -> Text(stringResource(R.string.phone_disabled))
            GpsStatus.OFF -> Unit
        }
        if (phone.status != GpsStatus.VIRTUAL) {
            val off = phone.status == GpsStatus.OFF || phone.status == GpsStatus.DENIED
            OutlinedButton(onClick = phone.toggle, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (off) R.string.gps_on else R.string.gps_off))
            }
        }
    }
}
