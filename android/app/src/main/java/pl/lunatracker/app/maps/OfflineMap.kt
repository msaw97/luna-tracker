package pl.lunatracker.app.maps

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import pl.lunatracker.app.R

private object OpenLocalDocument : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

private class Preview(val pack: MapPack) {
    val rendered = CompletableDeferred<Boolean>()
}

/** Increment recenter to resume following after a gesture. */
@Composable
internal fun OfflineMap(
    fixes: MapOverlay,
    recenter: Int,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val files = remember(context) { LocalMaps(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf<MapPack?>(null) }
    var preview by remember { mutableStateOf<Preview?>(null) }
    var busy by remember { mutableStateOf(true) }
    var showInfo by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var catalog by remember { mutableStateOf<MapCatalog?>(null) }
    var transfer by remember { mutableStateOf<Transfer?>(null) }
    var operation by remember { mutableStateOf<Job?>(null) }
    var overview by remember { mutableIntStateOf(0) }

    LaunchedEffect(files) {
        try {
            current = withContext(Dispatchers.IO) { files.open() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = R.string.maps_error
        } finally {
            busy = false
        }
    }
    LaunchedEffect(files, showInfo, busy) {
        if (showInfo && !busy) {
            try {
                catalog = withContext(Dispatchers.IO) { files.catalog() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                showInfo = false
                error = R.string.maps_error
            }
        } else catalog = null
    }
    fun select(staging: Boolean, region: Region? = null, load: suspend () -> MapPack) {
        if (busy) return
        busy = true
        error = null
        transfer = region?.let { Transfer(it) }
        operation = scope.launch {
            var pending: MapPack? = null
            try {
                val candidate = Preview(withContext(Dispatchers.IO) {
                    load().also { if (staging) pending = it }
                })
                transfer = null
                preview = candidate
                check(withTimeoutOrNull(30_000) { candidate.rendered.await() } == true)
                withContext(Dispatchers.IO) {
                    files.activate(candidate.pack)
                    pending = null
                }
                current = candidate.pack
                showInfo = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: MapSpaceException) {
                error = R.string.maps_no_space
            } catch (_: Exception) {
                error = if (transfer != null) R.string.maps_download_error else R.string.maps_error
            } finally {
                preview = null
                transfer = null
                pending?.let { withContext(NonCancellable + Dispatchers.IO) { it.file.delete() } }
                busy = false
            }
        }
    }
    val picker = rememberLauncherForActivityResult(OpenLocalDocument) { uri ->
        if (uri != null) select(staging = true) { files.stage(uri) }
    }
    val candidate = preview
    val pack = candidate?.pack ?: current
    val outside = pack != null && fixes.points.any { it !in pack.coverage }
    Box(modifier.fillMaxWidth().defaultMinSize(minHeight = 240.dp).background(MaterialTheme.colorScheme.surfaceVariant)) {
        if (pack != null || fixes.points.isNotEmpty()) {
            key(pack, lifecycle, fixes is RouteOverlay) {
                AndroidView(
                    modifier = Modifier.matchParentSize(),
                    factory = { host ->
                        TrackingMapView(host, lifecycle, pack, candidate != null, history = fixes is RouteOverlay,
                            onPreview = { candidate?.rendered?.complete(it) },
                            onError = { error = R.string.maps_error },
                        )
                    },
                    onRelease = { it.release() },
                    update = { it.update(fixes, recenter, overview) },
                )
            }
        } else if (!busy) {
            Column(Modifier.align(Alignment.Center).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.maps_empty), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.maps_empty_hint), textAlign = TextAlign.Center)
                Button(onClick = { showInfo = true }) { Text(stringResource(R.string.maps_menu)) }
            }
        }
        if (pack != null || fixes.points.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.weight(1f)) {
                    if (fixes is Fixes && fixes.points.isNotEmpty()) Legend(fixes)
                }
                Surface(shape = MaterialTheme.shapes.medium) {
                    TextButton(onClick = { showInfo = true }, enabled = !busy) { Text(stringResource(R.string.maps_menu)) }
                }
            }
        }
        Column(Modifier.align(Alignment.BottomCenter), horizontalAlignment = Alignment.CenterHorizontally) {
            val note = when {
                busy -> R.string.maps_loading
                error != null -> error
                outside && fixes is RouteOverlay -> R.string.history_outside
                outside -> R.string.maps_outside
                pack == null && fixes.points.isNotEmpty() -> R.string.maps_empty
                else -> null
            }
            if (note != null) Surface(shape = MaterialTheme.shapes.small) {
                Text(stringResource(note), Modifier.padding(6.dp), style = MaterialTheme.typography.labelMedium)
            }
            if (pack != null) Surface {
                Text(stringResource(if (pack.bundled) R.string.maps_pomorskie_credits else R.string.maps_credits),
                    Modifier.padding(horizontal = 5.dp),
                    style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    if (showInfo && busy) MapProgress(transfer) { operation?.cancel() }
    else if (showInfo) catalog?.let { list ->
        MapPicker(list, current, error,
            select = { file -> select(staging = false) { files.saved(file) } },
            download = { region ->
                select(staging = true, region = region) {
                    files.download(region) { bytes, total -> transfer = Transfer(region, bytes, total) }
                }
            },
            remove = { file ->
                scope.launch {
                    busy = true
                    try {
                        withContext(Dispatchers.IO) { files.remove(file) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        error = R.string.maps_error
                    } finally {
                        busy = false
                    }
                }
            },
            overview = { overview++; showInfo = false },
            local = { showInfo = false; picker.launch(arrayOf("*/*")) },
            close = { showInfo = false; error = null },
        )
    }
}

@Composable
private fun Legend(fixes: Fixes) {
    Surface(shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            if (fixes.tracker != null) LegendItem(fixes.trackerColor, if (fixes.stale) R.string.maps_stale else R.string.maps_tracker)
            if (fixes.owner != null) LegendItem(OWNER_COLOR, R.string.maps_owner)
        }
    }
}

@Composable
private fun LegendItem(color: Int, label: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(10.dp).background(Color(color), CircleShape))
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
    }
}
