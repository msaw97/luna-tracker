package pl.lunatracker.app.maps

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.CRC32
import java.util.zip.ZipFile
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

internal class MapSpaceException : IOException()
private const val RESERVE = 16L * 1024 * 1024
private const val PROGRESS_NANOS = 100_000_000L

internal suspend fun <T> downloadRegion(
    region: Region,
    directory: File,
    freeBytes: Long,
    progress: (Long, Long?) -> Unit,
    extract: suspend (Long, InputStream) -> T,
): T = downloadRegion({ it.openConnection() as HttpsURLConnection }, region, directory, freeBytes, progress, extract)

// Only the connection factory is substituted in JVM tests, never the source URL.
internal suspend fun <T> downloadRegion(
    open: (URL) -> HttpsURLConnection,
    region: Region,
    directory: File,
    freeBytes: Long,
    progress: (Long, Long?) -> Unit,
    extract: suspend (Long, InputStream) -> T,
): T {
    val context = coroutineContext
    context.ensureActive()
    require(freeBytes > RESERVE)
    val budget = freeBytes - RESERVE
    val slug = region.slug
    val url = URL(region.url)
    val file = File.createTempFile("region-", ".zip", directory)
    try {
        runInterruptible {
            val connection = open(url)
            try {
                connection.saveZip(file, region.maxBytes, budget, progress, context)
            } finally {
                connection.disconnect()
            }
        }
        context.ensureActive()
        // Both the ZIP and the staged PMTiles file must fit until verification completes.
        val limit = minOf(budget - file.length(), region.maxBytes)
        return ZipFile(file).use { zip ->
            val name = "$slug-pmtiles-shortbread/$slug.pmtiles"
            val entry = requireNotNull(zip.entries().asSequence().singleOrNull {
                context.ensureActive()
                it.name == name
            })
            require(entry.size in 1..limit && entry.crc >= 0)
            zip.getInputStream(entry).use { source ->
                val input = MemberStream(source, entry.size, context)
                val result = extract(entry.size, input)
                context.ensureActive()
                input.verify(entry.crc)
                result
            }
        }
    } catch (failure: IOException) {
        // An interrupted socket read can surface as an IOException instead of cancellation.
        context.ensureActive()
        throw failure
    } finally {
        file.delete()
    }
}

private fun HttpsURLConnection.saveZip(
    file: File, limit: Long, budget: Long, progress: (Long, Long?) -> Unit, context: CoroutineContext,
) {
    instanceFollowRedirects = false
    useCaches = false
    connectTimeout = 15_000
    readTimeout = 30_000
    setRequestProperty("Accept-Encoding", "identity")
    val status = responseCode
    context.ensureActive()
    require(status == HttpURLConnection.HTTP_OK)
    val length = contentLengthLong.takeIf { it >= 0 }
    require(length == null || length in 1..limit)
    // PMTiles already contains compressed tiles. ZIP and archive coexist until preview.
    if (length != null && length > budget / 2) throw MapSpaceException()
    val max = length ?: minOf(limit, budget)
    var total = 0L
    var reported = 0L
    progress(0, length)
    context.ensureActive()
    var last = System.nanoTime()
    inputStream.use { input ->
        file.outputStream().use { output ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                context.ensureActive()
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), max - total + 1).toInt())
                context.ensureActive()
                if (count < 0) break
                total += count
                require(count > 0 && total <= max)
                output.write(buffer, 0, count)
                val now = System.nanoTime()
                if (now - last >= PROGRESS_NANOS) {
                    progress(total, length)
                    reported = total
                    last = now
                }
            }
        }
    }
    require(total > 0 && (length == null || total == length))
    if (total != reported) progress(total, length)
}

// The callback may close its stream. The enclosing ZipFile scope owns the source so we
// can still check for excess inflated data even if the callback read exactly entry.size.
private class MemberStream(
    private val source: InputStream, private var remaining: Long, private val context: CoroutineContext,
) : InputStream() {
    private val crc = CRC32()
    private val single = ByteArray(1)

    override fun read(): Int = if (read(single) < 0) -1 else single[0].toInt() and 0xff

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        context.ensureActive()
        if (length == 0) return 0
        if (remaining == 0L) return -1
        val count = source.read(buffer, offset, minOf(remaining, length.toLong()).toInt())
        if (count > 0) {
            crc.update(buffer, offset, count)
            remaining -= count
        }
        return count
    }

    fun verify(expectedCrc: Long) {
        require(remaining == 0L && source.read() == -1 && crc.value == expectedCrc)
    }
}
