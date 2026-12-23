package pl.lunatracker.app.maps

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import android.util.JsonReader
import android.util.JsonToken
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

internal data class MapPack(val file: File, val coverage: Coverage, val size: Long, val installed: Long)

// Native interprets a top-level 'tiles' array in archive metadata as TileJSON URL templates.
// Accept only local geometry and descriptive metadata; never trust a supplied style or URL.
private fun checkShortbread(json: String) {
    val missing = mutableSetOf("streets", "land", "water_polygons", "buildings")
    JsonReader(json.reader()).use { reader ->
        reader.beginObject()
        val keys = mutableSetOf<String>()
        while (reader.hasNext()) {
            val key = reader.nextName()
            require(keys.add(key))
            when (key) {
                "vector_layers" -> {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            if (reader.nextName() == "id") missing.remove(reader.nextString()) else reader.skipValue()
                        }
                        reader.endObject()
                    }
                    reader.endArray()
                }
                "name", "description", "version", "attribution", "type", "format", "tilestats" -> reader.skipValue()
                else -> error("Unsupported archive metadata")
            }
        }
        reader.endObject()
        require(reader.peek() == JsonToken.END_DOCUMENT && missing.isEmpty())
    }
}

/** Only called on IO. Each archive has an immutable path: native caches PMTiles headers by URL. */
internal class LocalMaps(private val context: Context) {
    private val directory get() = File(context.filesDir, "maps")
    private val active get() = File(directory, "active")
    val freeSpace get() = StatFs(context.filesDir.path).availableBytes

    private fun validate(file: File): MapPack {
        val archive = inspectArchive(file)
        checkShortbread(archive.metadata)
        return MapPack(file, archive.coverage, file.length(), file.lastModified())
    }

    fun open(): MapPack? {
        directory.mkdirs()
        val name = if (active.exists()) active.readText() else null
        // A killed import must not replace the current map or consume storage permanently.
        directory.listFiles()?.filter { it.extension == "pmtiles" && it.name != name }?.forEach { it.delete() }
        return name?.let { validate(File(directory, it)) }
    }

    suspend fun stage(uri: Uri): MapPack {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val resolver = context.contentResolver
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        var expectedSize: Long? = null
        var expectedDigest: String? = null
        resolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val size = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (size >= 0 && !cursor.isNull(size)) expectedSize = cursor.getLong(size).takeIf { it >= 0 }
                val name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (name >= 0) {
                    val filename = cursor.getString(name).orEmpty()
                    expectedDigest = Regex("-([0-9a-fA-F]{64})\\.pmtiles$").find(filename)?.groupValues?.get(1)
                }
            }
        }
        val limit = freeSpace - 16 * 1024 * 1024
        expectedSize?.let { require(it in 127..limit) }
        val file = File.createTempFile("region-", ".pmtiles", directory)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            requireNotNull(resolver.openInputStream(uri)).use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    var total = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= limit)
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    require(expectedSize == null || total == expectedSize)
                    output.fd.sync()
                }
            }
            expectedDigest?.let { expected ->
                require(digest.digest().joinToString("") { "%02x".format(it) }.equals(expected, ignoreCase = true))
            }
            return validate(file)
        } catch (failure: Exception) {
            file.delete()
            throw failure
        }
    }

    // Called only after MapLibre renders the candidate, never on a document-picker result alone.
    fun activate(pack: MapPack, previous: MapPack?) {
        val pointer = File(directory, "active.new")
        pointer.outputStream().use {
            it.write(pack.file.name.toByteArray())
            it.fd.sync()
        }
        Files.move(pointer.toPath(), active.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        previous?.file?.delete()
    }
}
