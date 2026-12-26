package pl.lunatracker.app.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pl.lunatracker.app.firmware.FirmwareUpdater
import pl.lunatracker.app.firmware.FirmwareCard
import pl.lunatracker.app.updates.UpdateState
import pl.lunatracker.app.R
import pl.lunatracker.app.updates.UpdateController
import pl.lunatracker.app.updates.UpdatesCard
import pl.lunatracker.app.maps.OfflineMap
import pl.lunatracker.app.tracking.*
import pl.lunatracker.app.transport.LinkState
import pl.lunatracker.app.transport.RadioLink

private enum class Page(val label: Int) { MAP(R.string.tab_map), FIND(R.string.tab_find), KIT(R.string.tab_kit) }
private enum class Panel { CONNECTION, MODES }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LunaApp(activity: ComponentActivity, link: LinkState, now: Long, connect: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(Page.MAP) }
    var panel by rememberSaveable { mutableStateOf<Panel?>(null) }
    var recenter by rememberSaveable { mutableIntStateOf(0) }
    val firmware by FirmwareUpdater.state.collectAsStateWithLifecycle()
    val servicing = firmware.stage != null
    val view = LocalView.current
    if (servicing) {
        DisposableEffect(view) {
            val previous = view.keepScreenOn
            view.keepScreenOn = true
            onDispose { view.keepScreenOn = previous }
        }
        LaunchedEffect(Unit) { page = Page.KIT; panel = null }
    }
    val phone = phoneSensors(activity, now, page == Page.FIND)
    val reception = link.reception(now)
    val fix = link.radio.fix
    val target = direction(phone.owner, fix, phone.heading)
    val statusCard = @Composable {
        ConnectionCard(link, reception, now, target, connect, disconnect = RadioLink::disconnect)
    }
    BackHandler(enabled = servicing || (page != Page.MAP && panel == null)) { if (!servicing) page = Page.MAP }
    Scaffold(
        bottomBar = {
            NavigationBar {
                Page.entries.forEach { entry ->
                    NavigationBarItem(selected = entry == page, enabled = !servicing, onClick = { page = entry },
                        icon = { TabIcon(entry) }, label = { Text(stringResource(entry.label)) })
                }
            }
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            key(page) {
                Column(Modifier.widthIn(max = 680.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Image(painterResource(R.drawable.ic_luna), null, Modifier.size(36.dp).clip(CircleShape))
                        Text("Luna", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        TextButton(enabled = !servicing, onClick = { panel = Panel.CONNECTION }) { Text(stringResource(R.string.link)) }
                        if (page == Page.MAP) OutlinedButton(onClick = { panel = Panel.MODES }) {
                            Text(stringResource(R.string.modes))
                        }
                    }
                    when (page) {
                        Page.MAP -> {
                            Surface(shape = MaterialTheme.shapes.extraLarge) {
                                OfflineMap(
                                    tracker = fix?.let { it.lat to it.lon },
                                    owner = phone.owner?.let { it.lat to it.lon },
                                    stale = reception != Reception.CURRENT,
                                    recenter = recenter, modifier = Modifier.fillMaxWidth().height(324.dp),
                                )
                            }
                            if (fix != null || phone.owner != null) {
                                OutlinedButton(onClick = { recenter++ }, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.center))
                                }
                            }
                            statusCard()
                        }
                        Page.FIND -> {
                            FindCard(target, fix != null && reception != Reception.CURRENT, fix?.ageMs(now))
                            PhoneCard(phone)
                        }
                        Page.KIT -> {
                            if (!servicing) CardBlock(R.string.hardware_live) {
                                if (link.radio.ready) {
                                    Text(stringResource(R.string.hardware_verified))
                                    Text(stringResource(R.string.hardware_firmware, link.radio.receiverFirmware ?: "—"))
                                } else Text(stringResource(R.string.hardware_unknown))
                            }
                            val updates = remember(activity) { ViewModelProvider(activity)[UpdateController::class.java] }
                            val apk by updates.state.collectAsStateWithLifecycle()
                            FirmwareCard(firmware, apk is UpdateState.Downloading || apk == UpdateState.Verified ||
                                apk == UpdateState.NeedsPermission)
                            if (!servicing) {
                                UpdatesCard(updates)
                                CardBlock(R.string.hardware_design) {
                                    Text(stringResource(R.string.hardware_tx))
                                    HorizontalDivider()
                                    Text(stringResource(R.string.hardware_rx))
                                }
                                CardBlock(R.string.hardware_spec) { Text(stringResource(R.string.hardware_range)) }
                            }
                        }
                    }
                }
            }
        }
    }
    if (panel != null) {
        ModalBottomSheet(onDismissRequest = { panel = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (panel == Panel.CONNECTION) {
                    statusCard()
                    val radio = link.radio
                    if (radio.ready) ReceptionDetails(radio)
                    PhoneCard(phone)
                } else Modes()
                OutlinedButton(onClick = { panel = null }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.close_panel)) }
            }
        }
    }
}

@Composable
internal fun CardBlock(title: Int, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
            content()
        }
    }
}

@Composable
private fun TabIcon(page: Page) {
    val ink = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val d = size.width / 24
        val pen = Stroke(1.8f * d)
        when (page) {
            Page.MAP -> {
                drawPath(Path().apply {
                    moveTo(2*d, 5*d); lineTo(9*d, 2*d); lineTo(15*d, 5*d); lineTo(22*d, 2*d)
                    lineTo(22*d, 19*d); lineTo(15*d, 22*d); lineTo(9*d, 19*d); lineTo(2*d, 22*d); close()
                }, ink, style = pen)
                drawLine(ink, Offset(9*d, 2*d), Offset(9*d, 19*d), pen.width)
                drawLine(ink, Offset(15*d, 5*d), Offset(15*d, 22*d), pen.width)
            }
            Page.FIND -> {
                drawCircle(ink, 10*d, style = pen)
                drawPath(Path().apply {
                    moveTo(18*d, 6*d); lineTo(14*d, 14*d); lineTo(6*d, 18*d); lineTo(10*d, 10*d); close()
                }, ink)
            }
            Page.KIT -> {
                drawCircle(ink, 3*d, Offset(12*d, 7*d), style = pen)
                drawLine(ink, Offset(12*d, 10*d), Offset(12*d, 22*d), pen.width)
                for (start in listOf(-45f, 135f)) drawArc(ink, start, 90f, false,
                    Offset(5*d, 0f), androidx.compose.ui.geometry.Size(14*d, 14*d), style = pen)
            }
        }
    }
}
