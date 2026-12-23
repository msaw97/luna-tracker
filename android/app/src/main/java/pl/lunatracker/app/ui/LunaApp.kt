package pl.lunatracker.app.ui

import android.app.Activity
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
import pl.lunatracker.app.BuildConfig
import pl.lunatracker.app.R
import pl.lunatracker.app.maps.OfflineMap
import pl.lunatracker.app.tracking.*
import pl.lunatracker.app.transport.LinkState
import pl.lunatracker.app.transport.RadioLink

private enum class Page(val label: Int) { MAP(R.string.tab_map), FIND(R.string.tab_find), KIT(R.string.tab_kit) }
private enum class Panel { CONNECTION, MODES }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LunaApp(activity: Activity, link: LinkState, now: Long, connect: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(Page.MAP) }
    var panel by rememberSaveable { mutableStateOf<Panel?>(null) }
    var recenter by rememberSaveable { mutableIntStateOf(0) }
    var selectedPeriod by rememberSaveable { mutableIntStateOf(60) }
    val period = link.periodSeconds ?: selectedPeriod
    val phone = phoneSensors(activity, now, page == Page.FIND)
    val reception = link.reception(now, period)
    val fix = link.radio.fix
    val target = direction(phone.owner, fix, phone.heading)
    val statusCard = @Composable {
        ConnectionCard(link, reception, now, period, target, connect,
            disconnect = { RadioLink.disconnect(activity) }, selectPeriod = { selectedPeriod = it })
    }
    BackHandler(enabled = page != Page.MAP && panel == null) { page = Page.MAP }
    Scaffold(
        bottomBar = {
            NavigationBar {
                Page.entries.forEach { entry ->
                    NavigationBarItem(selected = entry == page, onClick = { page = entry },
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
                        TextButton(onClick = { panel = Panel.CONNECTION }) { Text(stringResource(R.string.link)) }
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
                            CardBlock(R.string.hardware_live) {
                                Text(stringResource(if (link.radio.ready) R.string.hardware_verified else R.string.hardware_unknown))
                            }
                            CardBlock(R.string.hardware_design) {
                                Text(stringResource(R.string.hardware_tx))
                                HorizontalDivider()
                                Text(stringResource(R.string.hardware_rx))
                            }
                            CardBlock(R.string.hardware_spec) { Text(stringResource(R.string.hardware_range)) }
                            Text(stringResource(R.string.build, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
                                style = MaterialTheme.typography.labelMedium)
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
                    if (radio.confirmed) {
                        Text(stringResource(R.string.radio_info, radio.packets, radio.rssi?.toString() ?: "—", radio.snr?.toString() ?: "—"))
                        Text(stringResource(R.string.alerts_info, period, period * 2, period * 3))
                    }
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
