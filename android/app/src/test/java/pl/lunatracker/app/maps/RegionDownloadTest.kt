package pl.lunatracker.app.maps

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RegionDownloadTest {
    @get:Rule val folder = TemporaryFolder()
    private val member = "Lodz-pmtiles-shortbread/Lodz.pmtiles"
    private val payload = ByteArray(4096) { it.toByte() }
    private val archive = zip(member)

    private fun zip(vararg names: String) = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { output ->
            for (name in names) {
                output.putNextEntry(ZipEntry(name))
                output.write(if (name.endsWith(".txt")) "README".toByteArray() else payload)
                output.closeEntry()
            }
        }
    }.toByteArray()

    // Change the central directory without changing the deflated data.
    private fun changed(vararg fields: Pair<Int, Int>) = archive.copyOf().apply {
        val buffer = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
        val central = buffer.getInt(size - ZipFile.ENDHDR + ZipFile.ENDOFF)
        for ((offset, value) in fields) buffer.putInt(central + offset, value)
    }

    private class Response(
        url: URL, private val body: InputStream, private val length: Long, private val status: Int,
    ) : HttpsURLConnection(url) {
        var disconnected = false
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() { disconnected = true }
        override fun getCipherSuite() = error("No TLS in fixtures")
        override fun getLocalCertificates() = null
        override fun getServerCertificates() = error("No TLS in fixtures")
        override fun getContentLengthLong() = length
        override fun getInputStream() = body
        override fun getResponseCode(): Int {
            assertFalse(instanceFollowRedirects)
            assertFalse(useCaches)
            assertTrue(connectTimeout > 0 && readTimeout > 0)
            assertEquals("identity", getRequestProperty("Accept-Encoding"))
            return status
        }
    }

    private fun fetch(
        data: ByteArray = archive,
        region: Region = Region.LODZ,
        freeBytes: Long = Long.MAX_VALUE,
        length: Long = data.size.toLong(),
        status: Int = 200,
        body: InputStream = data.inputStream(),
        progress: (Long, Long?) -> Unit = { _, _ -> },
        extract: suspend (Long, InputStream) -> ByteArray = { _, input -> input.use { it.readBytes() } },
    ): ByteArray {
        val directory = folder.newFolder()
        var response: Response? = null
        val open = { url: URL ->
            val slug = region.slug
            val base = when (region.area) {
                Area.CITY -> "https://download.bbbike.org/osm/bbbike"
                Area.PROVINCE -> "https://data.bbbike.org/osm/pmtiles/region/europe/poland"
                Area.COUNTRY -> "https://data.bbbike.org/osm/pmtiles/region/europe"
            }
            assertEquals("$base/$slug/$slug.osm.pmtiles-shortbread.zip", url.toString())
            Response(url, body, length, status).also { response = it }
        }
        try {
            return runBlocking { downloadRegion(open, region, directory, freeBytes, progress, extract) }
        } finally {
            response?.let { assertTrue(it.disconnected) }
            assertTrue(directory.listFiles()!!.isEmpty())
        }
    }

    @Test fun downloadGroupsKeepPolandAndUkraineSeparateFromOtherCountries() {
        val groups = DownloadGroup.entries.associateWith { group -> Region.entries.filter(group::includes) }
        assertEquals(Region.entries.filter { it.iso == "PL" }, groups[DownloadGroup.POLAND])
        assertEquals(Region.entries.filter { it.iso == "UA" }, groups[DownloadGroup.UKRAINE])
        val countries = Region.entries.filter { it.area == Area.COUNTRY }
        assertEquals(countries - Region.POLAND - Region.UKRAINE, groups[DownloadGroup.OTHER])
    }

    @Test fun catalogAndExactMemberNames() {
        assertEquals(Region.entries.size, Region.entries.map { it.slug }.distinct().size)
        assertEquals(16, Region.entries.count { it.area == Area.PROVINCE && it.iso == "PL" })
        assertTrue(Region.entries.count { it.area == Area.COUNTRY } >= 40)
        assertEquals("ukraine", Region.UKRAINE.slug)
        assertEquals("Kiew", Region.KYIV.slug)
        assertEquals("UA", Region.KYIV.iso)
        assertEquals("Ukraina", Region.UKRAINE.title(java.util.Locale.forLanguageTag("pl")))
        assertTrue(Region.entries.all { it.approxMB * 1_000_000L < it.maxBytes })
        assertTrue(Region.FRANCE.maxBytes > Int.MAX_VALUE)
        for (region in Region.entries) {
            val root = "${region.slug}-pmtiles-shortbread"
            val data = zip("$root/README.txt", "$root/${region.slug}.pmtiles", "$root/CHECKSUM.txt")
            assertArrayEquals(payload, fetch(data, region))
        }
    }

    @Test fun reportsZipBytesAndPassesInflatedSizeToCallbackThatClosesItsStream() {
        val events = mutableListOf<Pair<Long, Long?>>()
        val result = fetch(progress = { done, total -> events.add(done to total) }) { size, input ->
            assertEquals(payload.size.toLong(), size)
            input.use {
                for (byte in payload) assertEquals(byte.toInt() and 0xff, it.read())
            }
            byteArrayOf(42)
        }
        assertArrayEquals(byteArrayOf(42), result)
        val length = archive.size.toLong()
        assertEquals(0L to length, events.first())
        assertEquals(length to length, events.last())
        assertTrue(events.zipWithNext().all { (a, b) -> a.first < b.first })
    }

    @Test fun unknownLengthProgressIsThrottledEvenForTinyReads() {
        val body = object : ByteArrayInputStream(archive) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 1))
        }
        val events = mutableListOf<Long>()
        val result = fetch(length = -1, body = body, progress = { done, total ->
            assertEquals(null, total)
            events.add(done)
        })
        assertArrayEquals(payload, result)
        assertTrue(events.size < archive.size)
        assertEquals(0L, events.first())
        assertEquals(archive.size.toLong(), events.last())
    }

    @Test fun rejectsRedirectsErrorsAndIncorrectOrExcessiveLengths() {
        for (status in listOf(206, 302, 404)) {
            assertThrows(IllegalArgumentException::class.java) { fetch(status = status) }
        }
        for (length in listOf(0L, archive.size - 1L, archive.size + 1L)) {
            assertThrows(IllegalArgumentException::class.java) { fetch(length = length) }
        }
    }

    @Test fun countryDownloadChecksFreeSpaceBeforeReadingTheBody() {
        val input = archive.inputStream()
        assertThrows(MapSpaceException::class.java) {
            fetch(region = Region.UKRAINE, length = 915_780_253L, freeBytes = 1_500_000_000L, body = input)
        }
        assertEquals(archive.size, input.available())
    }

    @Test fun refusesOversizedHeadersAndStopsUnknownLengthAtTheBudget() {
        val body = archive.inputStream()
        assertThrows(IllegalArgumentException::class.java) {
            fetch(length = 64L * 1024 * 1024 + 1, body = body)
        }
        assertEquals(archive.size, body.available())
        assertThrows(IllegalArgumentException::class.java) {
            fetch(length = -1, freeBytes = 16L * 1024 * 1024 + 32, body = body)
        }
        assertEquals(archive.size - 33, body.available()) // one byte to detect overflow
    }

    @Test fun reservesSpaceForBothFilesEvenWithoutContentLength() {
        val reserve = 16L * 1024 * 1024
        val required = reserve + archive.size + payload.size
        assertArrayEquals(payload, fetch(freeBytes = required))
        for (free in listOf(Long.MIN_VALUE, reserve, reserve + archive.size - 1, required - 1)) {
            assertThrows(IllegalArgumentException::class.java) {
                fetch(freeBytes = free, length = -1) { _, _ -> error("Insufficient space") }
            }
        }
    }

    @Test fun rejectsMissingLookalikeAndDuplicateMembers() {
        val alias = member.replaceFirst("Lodz", "Fake")
        val duplicate = zip(member, alias).toString(Charsets.ISO_8859_1)
            .replace(alias, member).toByteArray(Charsets.ISO_8859_1)
        for (data in listOf(zip("Lodz.pmtiles"), zip("../$member"), zip(alias), duplicate)) {
            assertThrows(IllegalArgumentException::class.java) {
                fetch(data) { _, _ -> error("Unexpected member") }
            }
        }
    }

    @Test fun boundsInflatedDataAndRejectsShortOrPartialReads() {
        for (size in listOf(0, 64 * 1024 * 1024 + 1)) {
            assertThrows(IllegalArgumentException::class.java) {
                fetch(changed(ZipFile.CENLEN to size)) { _, _ -> error("Invalid size") }
            }
        }
        val prefix = payload.size - 1
        val crc = CRC32().apply { update(payload, 0, prefix) }.value.toInt()
        assertThrows(IllegalArgumentException::class.java) {
            fetch(changed(ZipFile.CENLEN to prefix, ZipFile.CENCRC to crc)) { _, input ->
                input.readBytes().also { assertEquals(prefix, it.size) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) { fetch(changed(ZipFile.CENLEN to payload.size + 1)) }
        assertThrows(IllegalArgumentException::class.java) { fetch { _, input -> byteArrayOf(input.read().toByte()) } }
    }

    @Test fun rejectsBadCrcEvenAfterCallbackReturns() {
        var staged = false
        assertThrows(IllegalArgumentException::class.java) {
            fetch(changed(ZipFile.CENCRC to 0)) { _, input ->
                input.use { it.readBytes() }.also { staged = true }
            }
        }
        assertTrue(staged)
    }

    @Test fun propagatesCancellationAndCleansUpOnTransferOrCallbackFailure() {
        assertThrows(CancellationException::class.java) {
            fetch(progress = { _, _ -> throw CancellationException() })
        }
        assertThrows(CancellationException::class.java) {
            fetch { _, input ->
                coroutineContext.cancel()
                input.readBytes()
                error("Read after cancellation")
            }
        }
        assertThrows(IOException::class.java) { fetch { _, _ -> throw IOException() } }
    }
}
