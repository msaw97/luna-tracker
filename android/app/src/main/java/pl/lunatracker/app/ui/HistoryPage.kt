package pl.lunatracker.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.math.asinh
import kotlin.math.tan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.lunatracker.app.R
import pl.lunatracker.app.history.RouteHistory
import pl.lunatracker.app.history.RouteSummary
import pl.lunatracker.app.history.RouteTrace
import pl.lunatracker.app.maps.OfflineMap
import pl.lunatracker.app.maps.RouteOverlay
import pl.lunatracker.app.maps.START_COLOR
import pl.lunatracker.app.maps.TRACKER_COLOR

internal class RouteDates(locale: Locale, private val zone: ZoneId) {
    private val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(locale)
    private val clock = DateTimeFormatter.ofPattern("HH:mm", locale)
    private val precise = DateTimeFormatter.ofPattern("HH:mm:ss", locale)
    private fun local(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone)
    fun day(ms: Long) = date.format(local(ms))
    private fun time(ms: Long, route: RouteSummary) =
        (if (route.endMs - route.startMs < 60_000) precise else clock).format(local(ms))
    fun start(route: RouteSummary) = time(route.startMs, route)
    fun end(route: RouteSummary): String {
        val end = time(route.endMs, route)
        return if (local(route.startMs).toLocalDate() == local(route.endMs).toLocalDate()) end
            else "${day(route.endMs)} · $end"
    }
}

@Composable
internal fun HistoryPage(routeId: Long?, connected: Boolean, current: Boolean, select: (Long?) -> Unit) {
    val context = LocalContext.current
    val history = remember(context) { RouteHistory.get(context) }
    val status by history.state.collectAsStateWithLifecycle()
    val locale = LocalConfiguration.current.locales[0]
    val zone = ZoneId.systemDefault()
    val dates = remember(locale, zone) { RouteDates(locale, zone) }
    val list = rememberLazyListState()
    var routes by remember { mutableStateOf<List<RouteSummary>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(status.revision, retry) {
        try {
            routes = history.routes()
            failed = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            failed = true
        }
    }
    val saved = routes
    val active = status.active
    if (routeId != null && !failed) {
        if (saved == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            return
        }
        val route = if (active?.id == routeId) active else saved.find { it.id == routeId }
        if (route == null) LaunchedEffect(routeId) { select(null) }
        else key(routeId) {
            RouteDetail(history, route, dates, active?.id == routeId, status.writeFailed) { select(null) }
        }
        return
    }
    if (failed && routeId != null) LaunchedEffect(routeId) { select(null) }
    val groups = remember(saved, dates) { saved.orEmpty().groupBy { dates.day(it.startMs) } }
    // Do not clamp a restored scroll position to the temporary loading/error list.
    val shownList = if (saved == null || failed) rememberLazyListState() else list
    LazyColumn(state = shownList, modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.history_title), Modifier.weight(1f, fill = false).semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall)
                if (!failed && !saved.isNullOrEmpty()) Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                    Text(saved.size.toString(), Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        item { SavingSwitch(status.enabled, history::setEnabled) }
        if (status.preferenceFailed) item {
            Text(stringResource(R.string.history_preference_error), color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = { history.setEnabled(false) }) { Text(stringResource(R.string.history_retry)) }
        }
        if (status.writeFailed) item { WriteError() }
        if (failed) {
            item { LoadError { retry++ } }
            return@LazyColumn
        }
        if (saved == null) {
            item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            return@LazyColumn
        }
        if (saved.isEmpty()) item {
            CardBlock(R.string.history_empty) {
                Text(stringResource(when {
                    !status.enabled -> R.string.history_empty_off
                    !connected -> R.string.history_empty_offline
                    else -> R.string.history_empty_on
                }))
            }
        }
        groups.forEach { (day, walks) ->
            item(key = day) {
                Text(day, Modifier.padding(start = 4.dp, top = 8.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            }
            items(walks, key = { it.id }) { route ->
                val live = active?.takeIf { it.id == route.id }
                RouteCard(history, live ?: route, dates, when {
                    live == null -> null
                    current -> R.string.history_active
                    else -> R.string.history_waiting
                }) { select(route.id) }
            }
        }
        if (status.enabled) item {
            Text(stringResource(R.string.history_new), Modifier.padding(6.dp), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SavingSwitch(enabled: Boolean, change: (Boolean) -> Unit) {
    Surface(shape = MaterialTheme.shapes.extraLarge) {
        Row(Modifier.fillMaxWidth().toggleable(enabled, role = Role.Switch, onValueChange = change)
            .padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.history_save), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(if (enabled) R.string.history_local_on else R.string.history_local),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = enabled, onCheckedChange = null)
        }
    }
}

@Composable
private fun RouteCard(history: RouteHistory, route: RouteSummary, dates: RouteDates, statusLabel: Int?, open: () -> Unit) {
    Surface(onClick = open, shape = MaterialTheme.shapes.extraLarge) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            RouteSketch(history, route)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (statusLabel != null) Text(stringResource(statusLabel), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary)
                val start = dates.start(route)
                Text(if (route.count == 1) start else "$start – ${dates.end(route)}", style = MaterialTheme.typography.titleMedium)
                Text(if (route.count == 1) stringResource(R.string.history_single)
                    else "${distance(route.meters)} · ${age(route.endMs - route.startMs)}",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Chevron()
        }
    }
}

@Composable
private fun Chevron(back: Boolean = false) {
    val ink = LocalContentColor.current
    Canvas(Modifier.size(20.dp)) {
        val d = size.width / 4
        val tip = if (back) -d else d
        drawPath(Path().apply {
            moveTo(center.x - tip / 2, d); lineTo(center.x + tip / 2, center.y); lineTo(center.x - tip / 2, 3 * d)
        }, ink, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun RouteSketch(history: RouteHistory, route: RouteSummary) {
    val vertices by produceState(initialValue = emptyList<Pair<Double, Double>>(), route) {
        try {
            value = history.sketch(route).map { (lat, lon) ->
                Math.toRadians(lon) to -asinh(tan(Math.toRadians(lat)))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            value = emptyList() // A failed sketch must not prevent opening the full route.
        }
    }
    Canvas(Modifier.size(76.dp).background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.large)) {
        val path = vertices
        if (path.isEmpty()) return@Canvas
        val left = path.minOf { it.first }
        val top = path.minOf { it.second }
        val width = path.maxOf { it.first } - left
        val height = path.maxOf { it.second } - top
        val scale = (size.minDimension - 24.dp.toPx()) / maxOf(width, height, 1e-12)
        val points = path.map { (x, y) -> center + Offset(((x - left - width / 2) * scale).toFloat(),
            ((y - top - height / 2) * scale).toFloat()) }
        drawPath(Path().apply {
            moveTo(points.first().x, points.first().y)
            for (p in points.drop(1)) lineTo(p.x, p.y)
        }, Color(TRACKER_COLOR), style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        if (points.size > 1) {
            drawCircle(Color.White, 6.dp.toPx(), points.first())
            drawCircle(Color(START_COLOR), 5.dp.toPx(), points.first())
        }
        drawCircle(Color.White, 4.dp.toPx(), points.last())
        drawCircle(Color(TRACKER_COLOR), 3.dp.toPx(), points.last())
    }
}

@Composable
private fun LoadError(retry: () -> Unit) {
    Text(stringResource(R.string.history_load_error), color = MaterialTheme.colorScheme.error)
    OutlinedButton(onClick = retry) { Text(stringResource(R.string.history_retry)) }
}

@Composable
private fun WriteError() {
    Text(stringResource(R.string.history_write_error), color = MaterialTheme.colorScheme.error)
}

@Composable
private fun RouteDetail(history: RouteHistory, route: RouteSummary, dates: RouteDates, recording: Boolean,
                        writeFailed: Boolean, back: () -> Unit) {
    val trace = remember(route.id) { RouteTrace(route.id) }
    var overlay by remember { mutableStateOf<RouteOverlay?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var recenter by remember { mutableIntStateOf(0) }
    LaunchedEffect(route, retry) {
        try {
            val path = history.points(route, trace)
            overlay = withContext(Dispatchers.Default) { RouteOverlay(path) }
            failed = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            failed = true
        }
    }
    val track = overlay
    val single = route.count == 1
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // A gesture on the map pans it. Always leave room to scroll to the actions.
        val split = maxHeight < 360.dp && maxWidth >= 500.dp
        val compact = split || maxWidth < 328.dp
        val mapHeight = (maxHeight * 0.65f).coerceIn(150.dp, 324.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (split && !failed && track != null) Surface(Modifier.weight(1f), shape = MaterialTheme.shapes.extraLarge) {
                OfflineMap(track, recenter, Modifier.fillMaxSize())
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = back, contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Chevron(back = true)
                        Text(stringResource(R.string.history_back))
                    }
                    Text(dates.day(route.startMs), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                }
                if (writeFailed) WriteError()
                if (failed) LoadError { retry++ }
                else if (track == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else {
                    Surface(shape = MaterialTheme.shapes.extraLarge) {
                        Column {
                            if (!split) OfflineMap(track, recenter, Modifier.fillMaxWidth().height(mapHeight))
                            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                if (single) Endpoint(TRACKER_COLOR, R.string.history_position, dates.start(route))
                                else {
                                    Endpoint(START_COLOR, R.string.history_start, dates.start(route))
                                    Endpoint(TRACKER_COLOR, if (recording) R.string.history_latest else R.string.history_end,
                                        dates.end(route))
                                }
                            }
                        }
                    }
                    OutlinedButton(onClick = { recenter++ }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(if (single) R.string.history_fit_point else R.string.history_fit))
                    }
                }
                if (single) Text(stringResource(R.string.history_single), Modifier.padding(horizontal = 8.dp))
                else RouteMetrics(route, compact)
                DeleteRoute(history, route, dates, recording, back)
            }
        }
    }
}

@Composable
private fun RouteMetrics(route: RouteSummary, compact: Boolean) {
    val metrics = listOf(
        R.string.history_distance to distance(route.meters),
        R.string.history_duration to age(route.endMs - route.startMs),
        R.string.history_points to route.count.toString(),
    )
    Surface(shape = MaterialTheme.shapes.extraLarge) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (compact || LocalConfiguration.current.fontScale > 1.15f) {
                metrics.forEach { (label, value) ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    }
                }
            } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                metrics.forEach { (label, value) -> Metric(label, value) }
            }
            if (route.count > RouteTrace.MAX_VERTICES) Text(stringResource(R.string.history_simplified),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun RowScope.Endpoint(color: Int, label: Int, time: String) {
    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(11.dp).background(Color(color), CircleShape))
        Metric(label, time)
    }
}

@Composable
private fun DeleteRoute(history: RouteHistory, route: RouteSummary, dates: RouteDates, recording: Boolean, back: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    if (error) Text(stringResource(R.string.history_delete_error), color = MaterialTheme.colorScheme.error)
    TextButton(onClick = { confirm = true }, enabled = !deleting, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.history_delete), color = MaterialTheme.colorScheme.error)
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.history_delete_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.history_delete_body, dates.day(route.startMs), dates.start(route)))
                if (recording) Text(stringResource(R.string.history_delete_active))
            }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.history_cancel)) } },
        confirmButton = {
            TextButton(onClick = {
                confirm = false
                deleting = true
                error = false
                scope.launch {
                    try {
                        history.delete(route.id)
                        back()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: RuntimeException) {
                        deleting = false
                        error = true
                    }
                }
            }) { Text(stringResource(R.string.history_delete), color = MaterialTheme.colorScheme.error) }
        },
    )
}
