package pl.lunatracker.app.maps

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.lunatracker.app.protocol.Fix

class PmTilesTest {
    @get:Rule val folder = TemporaryFolder()

    private fun archive(metadata: String = "{}", modify: ByteBuffer.() -> Unit = {}) = folder.newFile().apply {
        val data = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write(metadata.toByteArray()) }
        }.toByteArray()
        val header = ByteBuffer.allocate(129).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("PMTiles\u0003".toByteArray())
            putLong(8, 127L).putLong(16, 1L)
            putLong(24, 129L).putLong(32, data.size.toLong())
            putLong(56, 128L).putLong(64, 1L).putLong(72, 1L)
            put(97, 2).put(98, 2).put(99, 1).put(101, 14)
            putInt(102, 100000000).putInt(106, 500000000)
            putInt(110, 110000000).putInt(114, 510000000)
            modify()
        }
        writeBytes(header.array() + data)
    }

    @Test fun readsTrailingGzipMetadataAndPreservesLatLonOrder() {
        val result = inspectArchive(archive("{\"name\":\"Łódź\"}"))
        assertEquals("{\"name\":\"Łódź\"}", result.metadata)
        assertTrue((50.5 to 10.5) in result.coverage)
        assertTrue((51.0 to 11.0) in result.coverage)
        assertFalse((10.5 to 50.5) in result.coverage)
    }

    @Test fun rejectsUnsupportedSourcesAndDamagedSections() {
        fun invalid(change: ByteBuffer.() -> Unit) {
            assertThrows(IllegalArgumentException::class.java) { inspectArchive(archive(modify = change)) }
        }
        invalid { put(0, 0) }
        invalid { put(7, 2) }
        invalid { put(97, 4) }
        invalid { put(98, 3) }
        invalid { put(99, 2) }
        invalid { putLong(24, Long.MAX_VALUE) }
        invalid { putLong(64, Long.MAX_VALUE) }
        invalid { putLong(56, 127L) }
        invalid { putInt(114, 1000000000) }
        assertThrows(EOFException::class.java) { inspectArchive(folder.newFile()) }
        assertThrows(IllegalArgumentException::class.java) { inspectArchive(archive("x".repeat(1024 * 1024 + 1))) }
    }

    @Test fun noManufacturedFixesOrOutOfRangeProjection() {
        val empty = Fixes(emptyList(), TrailSettings(), null, false)
        assertTrue(empty.points.isEmpty())
        val old = empty.copy(recent = listOf(Fix(50.1, 10.2, 1, 1)), stale = true)
        assertEquals(listOf(50.1 to 10.2), old.points)
        assertEquals(STALE_COLOR, old.trackerColor)
        assertTrue((0.0 to 0.0).validPoint())
        assertFalse((Double.NaN to 1.0).validPoint())
        assertFalse((90.0 to 1.0).validPoint())
        assertFalse((1.0 to 181.0).validPoint())
    }
}
