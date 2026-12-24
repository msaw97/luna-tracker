package pl.lunatracker.app.maps

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import android.util.JsonReader
import android.util.JsonToken
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

internal data class MapPack(
    val file: File, val coverage: Coverage, val size: Long, val installed: Long, val bundled: Boolean = false,
)

internal data class MapCatalog(
    val bundledSize: Long?, val saved: Map<Region?, File>, val freeSpace: Long,
)

private const val POMORSKIE = "assets/maps/pomorskie.pmtiles"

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
    private val library = MapLibrary(directory)
    private val freeSpace get() = StatFs(context.filesDir.path).availableBytes

    fun catalog() = MapCatalog(
        ZipFile(context.applicationInfo.sourceDir).use { it.getEntry(POMORSKIE)?.size },
        library.saved().associateBy { it.region }, freeSpace,
    )

    fun remove(file: File) = library.remove(file)
    fun activate(pack: MapPack) = library.activate(pack.file.takeUnless { pack.bundled })

    suspend fun saved(file: File?): MapPack = if (file == null) requireNotNull(bundled()) else validate(file)

    private fun validate(file: File): MapPack {
        val archive = inspectArchive(file)
        checkShortbread(archive.metadata)
        return MapPack(file, archive.coverage, file.length(), file.lastModified())
    }

    suspend fun open(): MapPack? {
        directory.mkdirs()
        // A user-selected region takes precedence, including after an APK update.
        val pack = library.active()?.let { validate(it) } ?: bundled()
        val cached = ZipFile(context.applicationInfo.sourceDir).use { apk ->
            apk.getEntry(POMORSKIE)?.let { File(directory, "pomorskie-${it.crc}-${it.size}.pmtiles") }
        }
        library.clean(cached)
        return pack
    }

    // MapLibre requires a seekable file, not an offset inside the APK. Extract once on IO.
    // The APK signature covers the asset. CRC and size are only a cache version, not trust checks.
    private suspend fun bundled(): MapPack? = ZipFile(context.applicationInfo.sourceDir).use { apk ->
        val entry = apk.getEntry(POMORSKIE) ?: return null
        val target = File(directory, "pomorskie-${entry.crc}-${entry.size}.pmtiles")
        if (target.isFile && target.length() == entry.size) return validate(target).copy(bundled = true)
        val staged = copyArchive(entry.size, null) { apk.getInputStream(entry) }
        try {
            Files.move(staged.file.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
            staged.copy(file = target, bundled = true)
        } finally {
            staged.file.delete()
        }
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
        return copyArchive(expectedSize, expectedDigest) { requireNotNull(resolver.openInputStream(uri)) }
    }

    suspend fun download(region: Region, progress: (Long, Long?) -> Unit): MapPack {
        var staged: MapPack? = null
        try {
            return downloadRegion(region, context.cacheDir, freeSpace, progress) { size, input ->
                copyArchive(size, null, region) { input }.also { staged = it }
            }
        } catch (failure: Exception) {
            staged?.file?.delete()
            throw failure
        }
    }

    private suspend fun copyArchive(
        expectedSize: Long?, expectedDigest: String?, region: Region? = null, open: () -> InputStream,
    ): MapPack {
        val limit = freeSpace - 16 * 1024 * 1024
        expectedSize?.let { require(it in 127..limit) }
        val file = library.stage(region)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            open().use { input ->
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
}
