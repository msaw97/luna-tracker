package pl.lunatracker.app.maps

import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import java.text.Collator
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.Date
import pl.lunatracker.app.R

internal data class Transfer(val region: Region, val bytes: Long = 0, val total: Long? = null)

@Composable
internal fun MapProgress(transfer: Transfer?, cancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = { if (transfer != null) cancel() },
        title = { Text(if (transfer == null) stringResource(R.string.maps_loading)
            else stringResource(R.string.maps_downloading, transfer.region.title(LocalConfiguration.current.locales[0]))) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val context = LocalContext.current
                val total = transfer?.total
                if (transfer != null && total != null && total > 0) {
                    LinearProgressIndicator(progress = { (transfer.bytes.toFloat() / total).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth())
                    Text("${Formatter.formatFileSize(context, transfer.bytes)} / ${Formatter.formatFileSize(context, total)}")
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (transfer != null) Text(Formatter.formatFileSize(context, transfer.bytes))
                }
            }
        },
        confirmButton = {
            if (transfer != null) TextButton(onClick = cancel) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

@Composable
private fun MapRow(title: String, description: String, action: Int?, onClick: () -> Unit, remove: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(description, style = MaterialTheme.typography.bodySmall)
        }
        if (remove != null) TextButton(onClick = remove) { Text(stringResource(R.string.maps_remove)) }
        if (action == null) Text(stringResource(R.string.maps_selected), color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelLarge)
        else FilledTonalButton(onClick = onClick) { Text(stringResource(action)) }
    }
}

@Composable
internal fun MapPicker(
    catalog: MapCatalog, current: MapPack?, error: Int?,
    select: (File?) -> Unit, download: (Region) -> Unit, remove: (File) -> Unit,
    overview: () -> Unit, local: () -> Unit, close: () -> Unit,
) {
    val context = LocalContext.current
    fun size(bytes: Long) = Formatter.formatFileSize(context, bytes)
    val locale = LocalConfiguration.current.locales[0]
    var group by rememberSaveable { mutableStateOf("PL") }
    val available = remember(catalog, locale, group) {
        val order = Collator.getInstance(locale)
        Region.entries.filter { region ->
            val matches = if (group == "EU") region.area == Area.COUNTRY else region.iso == group
            matches && region !in catalog.saved && !(region == Region.POMORSKIE && catalog.bundledSize != null)
        }.sortedWith { a, b -> order.compare(a.title(locale), b.title(locale)) }.groupBy { it.area }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.maps_menu)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (error != null) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
                if (current != null) {
                    TextButton(onClick = overview) { Text(stringResource(R.string.maps_overview)) }
                }
                catalog.bundledSize?.let {
                    MapRow(stringResource(R.string.maps_pomorskie), stringResource(R.string.maps_included, size(it)),
                        if (current?.bundled == true) null else R.string.maps_use, { select(null) })
                }
                for ((region, file) in catalog.saved) {
                    val selected = current?.file == file
                    MapRow(region?.title(locale) ?: stringResource(R.string.maps_from_file),
                        stringResource(R.string.maps_stored, size(file.length())),
                        if (selected) null else R.string.maps_use, { select(file) },
                        if (region != null && !selected) ({ remove(file) }) else null)
                }
                if (current != null && !current.bundled) {
                    val area = current.coverage
                    Text(stringResource(R.string.maps_details, size(current.size),
                        DateFormat.getDateFormat(context).format(Date(current.installed)),
                        area.south, area.west, area.north, area.east), style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
                Text(stringResource(R.string.maps_catalog), style = MaterialTheme.typography.titleMedium)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((key, title) in listOf("PL" to Region.POLAND.title(locale), "UA" to Region.UKRAINE.title(locale),
                        "EU" to stringResource(R.string.maps_europe))) {
                        FilterChip(selected = group == key, onClick = { group = key }, label = { Text(title) })
                    }
                }
                Text(stringResource(R.string.maps_network), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.maps_space, size(catalog.freeSpace)), style = MaterialTheme.typography.bodySmall)
                for (area in Area.entries) {
                    val rows = available[area] ?: continue
                    val title = when (area) {
                        Area.COUNTRY -> if (group == "EU") R.string.maps_countries else R.string.maps_whole
                        Area.PROVINCE -> R.string.maps_provinces
                        Area.CITY -> R.string.maps_regions
                    }
                    Text(stringResource(title), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    for (region in rows) {
                        MapRow(region.title(locale), "≈ ${size(region.approxMB * 1_000_000L)}", R.string.maps_download,
                            { download(region) })
                    }
                }
                HorizontalDivider()
                Text(stringResource(R.string.maps_format, size(catalog.freeSpace)), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.maps_license), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = local) { Text(stringResource(R.string.maps_from_file)) } },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.close_panel)) } },
    )
}
