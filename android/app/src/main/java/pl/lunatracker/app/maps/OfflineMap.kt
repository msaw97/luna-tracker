package pl.lunatracker.app.maps

import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import android.text.format.Formatter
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
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.mutableLongStateOf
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
import java.util.Date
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

/** Both pairs are latitude, longitude. Increment recenter to resume following after a gesture. */
@Composable
fun OfflineMap(
    tracker: Pair<Double, Double>?,
    owner: Pair<Double, Double>?,
    stale: Boolean,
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
    var error by remember { mutableStateOf(false) }
    var free by remember { mutableLongStateOf(0L) }
    var overview by remember { mutableIntStateOf(0) }
    val fixes = Fixes(tracker?.takeIf { it.validPoint() }, owner?.takeIf { it.validPoint() }, stale)

    LaunchedEffect(files) {
        try {
            current = withContext(Dispatchers.IO) { files.open() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = true
        } finally {
            busy = false
        }
    }
    val picker = rememberLauncherForActivityResult(OpenLocalDocument) { uri ->
        if (uri != null) scope.launch {
            busy = true
            error = false
            try {
                val candidate = Preview(withContext(Dispatchers.IO) { files.stage(uri) })
                preview = candidate
                if (withTimeoutOrNull(30_000) { candidate.rendered.await() } != true) {
                    withContext(Dispatchers.IO) { candidate.pack.file.delete() }
                    error = true
                } else {
                    val previous = current
                    withContext(Dispatchers.IO) { files.activate(candidate.pack, previous) }
                    current = candidate.pack
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = true
            } finally {
                preview = null
                busy = false
            }
        }
    }
    val candidate = preview
    val pack = candidate?.pack ?: current
    val outside = pack != null && fixes.points.any { it !in pack.coverage }
    Box(modifier.fillMaxWidth().defaultMinSize(minHeight = 240.dp).background(MaterialTheme.colorScheme.surfaceVariant)) {
        if (pack != null || fixes.points.isNotEmpty()) {
            key(pack, lifecycle) {
                AndroidView(
                    modifier = Modifier.matchParentSize(),
                    factory = { host ->
                        TrackingMapView(host, lifecycle, pack, candidate != null,
                            onPreview = { candidate?.rendered?.complete(it) },
                            onError = { error = true },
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
                Button(onClick = { showInfo = true }) { Text(stringResource(R.string.maps_import)) }
            }
        }
        if (pack != null || fixes.points.isNotEmpty()) {
            Surface(Modifier.align(Alignment.TopEnd).padding(6.dp), shape = MaterialTheme.shapes.medium) {
                TextButton(onClick = { showInfo = true }, enabled = !busy) { Text(stringResource(R.string.maps_menu)) }
            }
            if (fixes.points.isNotEmpty()) Legend(fixes, Modifier.align(Alignment.TopStart).padding(6.dp))
        }
        Column(Modifier.align(Alignment.BottomCenter), horizontalAlignment = Alignment.CenterHorizontally) {
            val note = when {
                busy -> R.string.maps_loading
                error -> R.string.maps_error
                outside -> R.string.maps_outside
                pack == null && fixes.points.isNotEmpty() -> R.string.maps_empty
                else -> null
            }
            if (note != null) Surface(shape = MaterialTheme.shapes.small) {
                Text(stringResource(note), Modifier.padding(6.dp), style = MaterialTheme.typography.labelMedium)
            }
            if (pack != null) Surface {
                Text(stringResource(R.string.maps_credits), Modifier.padding(horizontal = 5.dp),
                    style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    if (showInfo) {
        LaunchedEffect(files) { free = withContext(Dispatchers.IO) { files.freeSpace } }
        AlertDialog(
            onDismissRequest = { showInfo = false },
            title = { Text(stringResource(R.string.maps_menu)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (pack != null) {
                        val area = pack.coverage
                        Text(stringResource(R.string.maps_details, Formatter.formatFileSize(context, pack.size),
                            DateFormat.getDateFormat(context).format(Date(pack.installed)),
                            area.south, area.west, area.north, area.east))
                        TextButton(onClick = { overview++; showInfo = false }) {
                            Text(stringResource(R.string.maps_overview))
                        }
                    }
                    Text(stringResource(R.string.maps_format, Formatter.formatFileSize(context, free)))
                    Text(stringResource(R.string.maps_license), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showInfo = false
                    picker.launch(arrayOf("*/*"))
                }) { Text(stringResource(R.string.maps_import)) }
            },
            dismissButton = {
                TextButton(onClick = { showInfo = false }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun Legend(fixes: Fixes, modifier: Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.medium) {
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
