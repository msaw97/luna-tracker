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
import pl.lunatracker.app.protocol.SettingsReview
import pl.lunatracker.app.transport.LinkState
import pl.lunatracker.app.transport.RadioLink

// A comparison can contain sub-second intervals that are not valid device settings.
internal data class SettingsDraft(val gpsMs: Int, val radioMs: Int, val sf: Int) : Serializable {
    constructor(settings: LinkSettings) : this(settings.gpsMs, settings.radioSeconds * 1000, settings.sf)
}

@Composable
internal fun interval(ms: Int): String = when {
    ms == 200 -> stringResource(R.string.settings_fast_interval)
    ms % 60_000 == 0 -> stringResource(R.string.settings_minutes, ms / 60_000)
    else -> stringResource(R.string.seconds_fmt, ms / 1000)
}

@Composable
internal fun settingsSummary(settings: LinkSettings): String = stringResource(
    R.string.settings_summary, interval(settings.gpsMs), interval(settings.radioSeconds * 1000), settings.sf,
)

@Composable
internal fun SettingsPanel(app: AppSettings, link: LinkState, edits: SettingsDraft?, onEdit: (SettingsDraft?) -> Unit) {
    var showApp by rememberSaveable { mutableStateOf(false) }
    PrimaryTabRow(selectedTabIndex = if (showApp) 1 else 0, containerColor = MaterialTheme.colorScheme.background) {
        Tab(selected = !showApp, onClick = { showApp = false }, text = { Text(stringResource(R.string.settings_tracker)) })
        Tab(selected = showApp, onClick = { showApp = true }, text = { Text(stringResource(R.string.settings_app)) })
    }
    if (showApp) AppSettingsPanel(app.trail, app::saveTrail) else TrackerSettingsPanel(link, edits, onEdit)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrackerSettingsPanel(link: LinkState, edits: SettingsDraft?, onEdit: (SettingsDraft?) -> Unit) {
    val observed = link.radio.settings.takeIf { link.receiverReady }
    // Follow reports until the first edit. Subsequent packets only update the comparison below.
    val draft = edits ?: SettingsDraft(observed ?: LinkSettings())
    val review = LinkSettings.review(draft.gpsMs, draft.radioMs, draft.sf)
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
    Text(stringResource(R.string.settings_preview), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    SettingsSliders(draft, onEdit)
    Review(draft, review) { onEdit(draft.copy(radioMs = review.suggestedRadioMs)) }
    SettingsStatus(link, observed, review.applicable, onUseObserved = { onEdit(null) })
    ApplySettings(link, review.applicable)
    SettingsHelp()
}

@Composable
private fun Review(draft: SettingsDraft, review: SettingsReview, adjust: () -> Unit) {
    if (review.applicable != null) {
        Text(stringResource(R.string.settings_listen, interval(draft.radioMs)),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val warning = Color(0xFF854414)
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        color = Color(0xFFFFF0D4), contentColor = warning) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (draft.gpsMs == 200) {
                    Text(stringResource(R.string.settings_gps_preview), style = MaterialTheme.typography.bodyMedium)
                }
                if (draft.radioMs < review.minRadioMs) {
                    val explanation = when {
                        draft.radioMs != 200 -> stringResource(R.string.settings_too_fast,
                            draft.sf, interval(review.minRadioMs))
                        review.airtimePercent > 100 -> stringResource(R.string.settings_packet_too_long, draft.sf)
                        else -> stringResource(R.string.settings_radio_preview, draft.sf, review.airtimePercent)
                    }
                    Text(explanation, style = MaterialTheme.typography.bodyMedium)
                }
                if (!review.aligned) {
                    Text(stringResource(R.string.settings_alignment), style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (review.suggestedRadioMs != draft.radioMs) {
                TextButton(onClick = adjust, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColors(contentColor = warning)) {
                    Text(stringResource(R.string.settings_adjust, interval(review.suggestedRadioMs)))
                }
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
        radio.change == ChangeState.PENDING -> R.string.settings_pending
        radio.change == ChangeState.UNKNOWN -> if (radio.configSupported) R.string.settings_unknown
            else R.string.settings_unknown_reconnect
        !radio.configSupported -> R.string.settings_unsupported
        observed == null -> R.string.wait_period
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
        }
    }
}

// A confirmation belongs to one session, one observed baseline and one explicit proposal.
// Contact timestamps and packet counters may change while the dialog is open.
private data class Confirmation(
    val readyAtMs: Long, val observed: LinkSettings, val proposal: LinkSettings,
    val change: ChangeState, val requested: LinkSettings?,
)

private fun LinkState.confirmation(proposal: LinkSettings?): Confirmation? {
    val baseline = radio.settings ?: return null
    if (!receiverReady || !radio.configSupported || radio.change == ChangeState.PENDING ||
        proposal == null || proposal == baseline) return null
    return Confirmation(radio.readyAtMs ?: return null, baseline, proposal, radio.change, radio.requested)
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
                Text(stringResource(R.string.settings_new), style = MaterialTheme.typography.labelLarge)
                Text(settingsSummary(confirmation.proposal), style = MaterialTheme.typography.titleMedium)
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
