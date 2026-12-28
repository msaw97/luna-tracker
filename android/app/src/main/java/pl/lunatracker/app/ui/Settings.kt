package pl.lunatracker.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import java.io.Serializable
import pl.lunatracker.app.R
import pl.lunatracker.app.protocol.ChangeState
import pl.lunatracker.app.protocol.LinkSettings
import pl.lunatracker.app.protocol.ProbeState
import pl.lunatracker.app.protocol.SettingsReview
import pl.lunatracker.app.protocol.Snapshot
import pl.lunatracker.app.transport.LinkState
import pl.lunatracker.app.transport.RadioLink

// A comparison can contain sub-second intervals that are not valid device settings.
internal data class SettingsDraft(val gpsMs: Int, val radioMs: Int, val sf: Int) : Serializable {
    constructor(settings: LinkSettings) : this(settings.gpsMs, settings.radioMs, settings.sf)
}

// Keep a literal decimal point on both sets of slider ticks, including Polish.
internal fun fractionalSeconds(ms: Int): String =
    "${ms / 1000}.${(ms % 1000).toString().padStart(3, '0').trimEnd('0')}"

@Composable
internal fun interval(ms: Int): String = when {
    ms == 200 -> stringResource(R.string.settings_fast_interval)
    ms % 1000 != 0 -> stringResource(R.string.settings_fractional, fractionalSeconds(ms))
    ms > 0 && ms % 60_000 == 0 -> stringResource(R.string.settings_minutes, ms / 60_000)
    else -> stringResource(R.string.seconds_fmt, ms / 1000)
}

@Composable
internal fun settingsSummary(settings: LinkSettings): String = stringResource(
    R.string.settings_summary, interval(settings.gpsMs), interval(settings.radioMs), settings.sf,
)

@Composable
internal fun SettingsPanel(app: AppSettings, link: LinkState, edits: SettingsDraft?, onEdit: (SettingsDraft?) -> Unit) {
    var showApp by rememberSaveable { mutableStateOf(false) }
    PrimaryTabRow(selectedTabIndex = if (showApp) 1 else 0, containerColor = MaterialTheme.colorScheme.background) {
        Tab(selected = !showApp, onClick = { showApp = false }, text = { Text(stringResource(R.string.settings_tracker)) })
        Tab(selected = showApp, onClick = { showApp = true }, text = { Text(stringResource(R.string.settings_app)) })
    }
    if (showApp) AppSettingsPanel(app) else TrackerSettingsPanel(link, edits, onEdit)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrackerSettingsPanel(link: LinkState, edits: SettingsDraft?, onEdit: (SettingsDraft?) -> Unit) {
    val observed = link.radio.settings.takeIf { link.receiverReady }
    // Follow reports until the first edit. Subsequent packets only update the comparison below.
    val draft = edits ?: SettingsDraft(observed ?: LinkSettings())
    val review = remember(draft) { LinkSettings.review(draft.gpsMs, draft.radioMs, draft.sf) }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.settings_tracker_title), Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineSmall)
        TextButton(onClick = { onEdit(SettingsDraft(LinkSettings())) }) {
            val ink = LocalContentColor.current
            Canvas(Modifier.size(20.dp)) {
                val d = size.width / 20
                drawArc(ink, 210f, 290f, false, Offset(3*d, 3*d),
                    androidx.compose.ui.geometry.Size(14*d, 14*d), style = Stroke(1.7f*d))
                drawLine(ink, Offset(3*d, 2*d), Offset(3*d, 8*d), 1.7f*d)
                drawLine(ink, Offset(3*d, 8*d), Offset(9*d, 8*d), 1.7f*d)
            }
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.settings_defaults))
        }
    }
    SettingsSliders(draft, onEdit)
    Review(draft, review) { onEdit(SettingsDraft(review.suggestion)) }
    SettingsStatus(link, observed, review.applicable, onUseObserved = { onEdit(null) })
    ApplySettings(link, review.applicable)
    SettingsHelp()
}

@Composable
private fun Review(draft: SettingsDraft, review: SettingsReview, adjust: () -> Unit) {
    val warning = Color(0xFF854414)
    if (review.applicable != null) {
        if (review.applicable.cfg2) Text(stringResource(R.string.settings_fast_caution), color = warning)
        return
    }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        color = Color(0xFFFFF0D4), contentColor = warning) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val explanation = when {
                    review.airtimePercent > 100 -> stringResource(R.string.settings_packet_too_long, draft.sf)
                    draft.radioMs == 200 && review.airtimePercent > 8 ->
                        stringResource(R.string.settings_radio_preview, draft.sf, review.airtimePercent)
                    draft.radioMs < review.minRadioMs ->
                        stringResource(R.string.settings_too_fast, draft.sf, interval(review.minRadioMs))
                    !review.aligned -> stringResource(R.string.settings_alignment)
                    else -> stringResource(R.string.settings_invalid)
                }
                Text(explanation, style = MaterialTheme.typography.bodyMedium)
            }
            TextButton(onClick = adjust, modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColors(contentColor = warning)) {
                Text(stringResource(R.string.settings_adjust, settingsSummary(review.suggestion)))
            }
        }
    }
}

@Composable
private fun SettingsStatus(
    link: LinkState, observed: LinkSettings?, proposed: LinkSettings?, onUseObserved: () -> Unit,
) {
    val radio = link.radio
    val status = when {
        link.status == "DETACHED" -> R.string.settings_detached
        link.status == "UNSUPPORTED" -> R.string.missing_host
        !link.receiverReady -> R.string.settings_offline
        radio.probe == ProbeState.PENDING -> R.string.settings_probing
        radio.probe == ProbeState.TIMED_OUT -> R.string.settings_probe_timeout
        radio.change == ChangeState.PENDING -> R.string.settings_pending
        radio.change == ChangeState.UNKNOWN -> if (radio.configSupported) R.string.settings_unknown
            else R.string.settings_unknown_reconnect
        !radio.configSupported -> R.string.settings_unsupported
        observed == null -> R.string.wait_period
        radio.gpsRateUnverified -> null
        radio.change == ChangeState.APPLIED && observed == radio.requested -> R.string.settings_confirmed
        proposed == observed -> R.string.settings_unchanged
        else -> null
    }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (observed != null) {
                    Text(stringResource(R.string.settings_observed), style = MaterialTheme.typography.labelLarge)
                    Text(settingsSummary(observed), style = MaterialTheme.typography.titleMedium)
                    if (radio.gpsRateUnverified) Text(stringResource(R.string.settings_unverified))
                }
                if (status != null) Text(stringResource(status), style = MaterialTheme.typography.bodyMedium)
                if (link.receiverReady && (radio.change == ChangeState.PENDING || radio.change == ChangeState.UNKNOWN)) {
                    radio.requested?.let {
                        Text(stringResource(R.string.settings_request, settingsSummary(it)), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            if (observed != null && proposed != observed) {
                TextButton(onClick = onUseObserved) { Text(stringResource(R.string.settings_use_observed)) }
            }
            if (link.receiverReady && radio.configSupported) Compatibility(radio, proposed?.cfg2 == true)
        }
    }
}

@Composable
private fun Compatibility(radio: Snapshot, fast: Boolean) {
    val readyAt = radio.readyAtMs ?: return
    val message = when {
        radio.pending -> return
        !radio.receiverCfg2 -> if (fast) R.string.settings_legacy else return
        radio.probe == ProbeState.COMPATIBLE -> R.string.settings_compatible
        radio.probe == ProbeState.FAILED -> R.string.settings_probe_failed
        else -> R.string.settings_probe_hint
    }
    Text(stringResource(message), style = MaterialTheme.typography.bodyMedium)
    if (radio.canProbe) {
        OutlinedButton(onClick = { RadioLink.checkCompatibility(readyAt) }) {
            Text(stringResource(R.string.settings_probe))
        }
    }
}

// A confirmation belongs to one session, one observed baseline and one explicit proposal.
// Contact timestamps and packet counters may change while the dialog is open.
internal data class Confirmation(
    val readyAtMs: Long, val observed: LinkSettings, val proposal: LinkSettings,
    val change: ChangeState, val requested: LinkSettings?, val unverified: Boolean,
)

internal fun LinkState.confirmation(proposal: LinkSettings?): Confirmation? {
    val baseline = radio.settings ?: return null
    if (!receiverReady || proposal == null || !radio.canRequest(proposal)) return null
    return Confirmation(radio.readyAtMs ?: return null, baseline, proposal, radio.change, radio.requested,
        radio.gpsRateUnverified)
}

@Composable
private fun ApplySettings(link: LinkState, proposal: LinkSettings?) {
    val confirmation = link.confirmation(proposal)
    var showing by remember(confirmation) { mutableStateOf(false) }
    Button(onClick = { showing = true }, enabled = confirmation != null, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.settings_apply))
    }
    if (!showing || confirmation == null) return
    AlertDialog(
        onDismissRequest = { showing = false },
        title = { Text(stringResource(R.string.settings_confirm_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.settings_observed), style = MaterialTheme.typography.labelLarge)
                Text(settingsSummary(confirmation.observed))
                if (confirmation.unverified) Text(stringResource(R.string.settings_unverified))
                Text(stringResource(R.string.settings_new), style = MaterialTheme.typography.labelLarge)
                Text(settingsSummary(confirmation.proposal), style = MaterialTheme.typography.titleMedium)
                if (confirmation.proposal.cfg2) Text(stringResource(R.string.settings_fast_caution))
                Text(stringResource(R.string.settings_confirm_hint))
            }
        },
        confirmButton = {
            Button(onClick = {
                // The live flow can be newer than the last composition, e.g. after a reconnect.
                if (showing && RadioLink.state.value.confirmation(confirmation.proposal) == confirmation) {
                    RadioLink.applySettings(confirmation.proposal)
                }
                showing = false
            }) { Text(stringResource(R.string.settings_apply)) }
        },
        dismissButton = {
            TextButton(onClick = { showing = false }) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

@Composable
private fun SettingsHelp() {
    var expanded by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(if (expanded) R.string.settings_hide_help else R.string.settings_help))
    }
    if (expanded) {
        for (note in listOf(R.string.settings_help_gps, R.string.settings_help_radio,
            R.string.settings_help_range, R.string.settings_help_airtime)) {
            Text(stringResource(note), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
