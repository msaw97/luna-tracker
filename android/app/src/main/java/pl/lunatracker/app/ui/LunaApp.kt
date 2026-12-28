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
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pl.lunatracker.app.BuildConfig
import pl.lunatracker.app.R
import pl.lunatracker.app.firmware.FirmwareCard
import pl.lunatracker.app.firmware.FirmwareController
import pl.lunatracker.app.firmware.PhoneSetup
import pl.lunatracker.app.firmware.SetupPage
import pl.lunatracker.app.updates.UpdateController
import pl.lunatracker.app.updates.UpdatesCard
import pl.lunatracker.app.maps.Fixes
import pl.lunatracker.app.maps.OfflineMap
import pl.lunatracker.app.maps.validPoint
import pl.lunatracker.app.tracking.*
import pl.lunatracker.app.transport.LinkState
import pl.lunatracker.app.transport.RadioLink

private enum class Page(val label: Int) {
    MAP(R.string.tab_map), FIND(R.string.tab_find), HISTORY(R.string.tab_history), KIT(R.string.tab_kit),
}
private enum class Panel { CONNECTION, SETTINGS }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun LunaApp(activity: ComponentActivity, link: LinkState, now: Long, connect: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(Page.MAP) }
    var panel by rememberSaveable { mutableStateOf<Panel?>(null) }
    var routeId by rememberSaveable { mutableStateOf<Long?>(null) }
    // Keep comparisons when switching to Connection or rotating, never a write confirmation.
    var edits by rememberSaveable { mutableStateOf<SettingsDraft?>(null) }
    var recenter by rememberSaveable { mutableIntStateOf(0) }
    val appSettings = remember(activity) { AppSettings(activity.applicationContext) }
    val setup by PhoneSetup.state.collectAsStateWithLifecycle()
    setup?.let {
        SetupPage(it)
        return
    }
    val phone = phoneSensors(activity, now, page == Page.FIND)
    val reception = link.reception(now)
    val fix = link.radio.fix
    val target = direction(phone.owner, fix, phone.heading)
    val statusCard = @Composable {
        ConnectionCard(link, reception, now, target, connect, disconnect = RadioLink::disconnect)
    }
    BackHandler(enabled = page != Page.MAP && panel == null) {
        if (routeId != null) routeId = null else page = Page.MAP
    }
    Scaffold(
        bottomBar = {
            NavigationBar {
                Page.entries.forEach { entry ->
                    NavigationBarItem(selected = entry == page, onClick = { routeId = null; page = entry },
                        icon = { TabIcon(entry) }, label = { Text(stringResource(entry.label)) })
                }
            }
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            key(page) {
                // History owns a lazy list and restores its scroll position after a preview.
                val scroll = if (page == Page.HISTORY) Modifier else Modifier.verticalScroll(rememberScrollState())
                Column(Modifier.widthIn(max = 680.dp).fillMaxWidth().then(scroll)
                    .padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        itemVerticalAlignment = Alignment.CenterVertically) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Image(painterResource(R.drawable.ic_luna), null, Modifier.size(36.dp).clip(CircleShape))
                            Text("Luna", style = MaterialTheme.typography.titleLarge)
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (page == Page.MAP) {
                                OutlinedButton(onClick = { panel = Panel.SETTINGS }, contentPadding = PaddingValues(horizontal = 12.dp)) {
                                    Text(stringResource(R.string.settings))
                                }
                            }
                            TextButton(onClick = { panel = Panel.CONNECTION }) { Text(stringResource(R.string.link)) }
                        }
                    }
                    when (page) {
                        Page.MAP -> {
                            Surface(shape = MaterialTheme.shapes.extraLarge) {
                                OfflineMap(
                                    fixes = Fixes(link.radio.recentFixes, appSettings.trail,
                                        phone.owner?.let { it.lat to it.lon }?.takeIf { it.validPoint() },
                                        stale = reception != Reception.CURRENT),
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
                        Page.HISTORY -> HistoryPage(routeId, link.receiverReady, reception == Reception.CURRENT) { routeId = it }
                        Page.KIT -> {
                            val firmware = remember(activity) { ViewModelProvider(activity)[FirmwareController::class.java] }
                            val ota by firmware.state.collectAsStateWithLifecycle()
                            CardBlock(R.string.hardware_live) {
                                Text(stringResource(when {
                                    link.receiverReady -> R.string.hardware_ready
                                    link.status == "UNSUPPORTED" -> R.string.missing_host
                                    link.status == "PERMISSION" -> R.string.permission_hint
                                    link.status == "CONNECTING" || link.status == "HANDSHAKE" -> R.string.checking_usb
                                    else -> R.string.hardware_unknown
                                }))
                                Text(stringResource(R.string.hardware_hint), style = MaterialTheme.typography.bodyMedium)
                            }
                            if (link.receiverReady) ReceptionDetails(link.radio)
                            CardBlock(R.string.hardware_versions) {
                                Text(stringResource(R.string.build, BuildConfig.VERSION_NAME))
                                ota.bundle?.let { Text(stringResource(R.string.firmware_included, it.update.build)) }
                                Text(stringResource(R.string.hardware_update_hint), style = MaterialTheme.typography.bodyMedium)
                            }
                            CardBlock(R.string.setup_title) {
                                Text(stringResource(R.string.setup_intro), style = MaterialTheme.typography.bodyMedium)
                                Button(onClick = firmware::openUsb,
                                    enabled = !ota.busy, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.setup_open))
                                }
                            }
                            FirmwareCard(firmware)
                            val updates = remember(activity) { ViewModelProvider(activity)[UpdateController::class.java] }
                            UpdatesCard(updates)
                        }
                    }
                }
            }
        }
    }
    panel?.let { selected ->
        ModalBottomSheet(
            onDismissRequest = { panel = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.background,
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (selected) {
                    Panel.CONNECTION -> {
                        statusCard()
                        if (link.receiverReady) ReceptionDetails(link.radio)
                        PhoneCard(phone)
                    }
                    Panel.SETTINGS -> SettingsPanel(appSettings, link, edits) { edits = it }
                }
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
            Page.HISTORY -> {
                drawArc(ink, 180f, 315f, false, Offset(2*d, 2*d), androidx.compose.ui.geometry.Size(20*d, 20*d), style = pen)
                drawPath(Path().apply { moveTo(d, 6*d); lineTo(2*d, 12*d); lineTo(8*d, 11*d) }, ink, style = pen)
                drawPath(Path().apply { moveTo(12*d, 6*d); lineTo(12*d, 12*d); lineTo(16*d, 15*d) }, ink, style = pen)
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
