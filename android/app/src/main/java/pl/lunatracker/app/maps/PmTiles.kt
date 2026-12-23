package pl.lunatracker.app.maps

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream

private const val HEADER_SIZE = 127
private const val MAX_METADATA = 1024 * 1024
private const val MERCATOR_LIMIT = 85.0511288

internal fun Pair<Double, Double>.validPoint() =
    first in -MERCATOR_LIMIT..MERCATOR_LIMIT && second in -180.0..180.0

internal data class Coverage(val west: Double, val south: Double, val east: Double, val north: Double) {
    init {
        require((south to west).validPoint() && (north to east).validPoint())
        require(west < east && south < north)
    }

    operator fun contains(point: Pair<Double, Double>) = point.first in south..north && point.second in west..east
}

internal data class PmTiles(val coverage: Coverage, val metadata: String)

// PMTiles v3 offsets are independent. In particular, tilemaker may put metadata AFTER tile data.
internal fun inspectArchive(file: File): PmTiles = RandomAccessFile(file, "r").use { input ->
    val bytes = ByteArray(HEADER_SIZE)
    input.readFully(bytes)
    require(String(bytes, 0, 8, Charsets.US_ASCII) == "PMTiles\u0003")
    val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val length = input.length()
    fun section(offset: Int, optional: Boolean = false): LongRange {
        val start = header.getLong(offset)
        val size = header.getLong(offset + 8)
        if (optional && size == 0L) return LongRange.EMPTY
        require(start in HEADER_SIZE.toLong() until length && size in 1..(length - start))
        return start until start + size
    }
    val root = section(8)
    val metadata = section(24)
    val leaves = section(40, optional = true)
    val tiles = section(56)
    require(root.last < 16384 && header.getLong(72) > 0)
    val sections = listOf(root, metadata, leaves, tiles).filterNot { it.isEmpty() }.sortedBy { it.first }
    require(sections.zipWithNext().all { (left, right) -> left.last < right.first })
    val compression = header.get(97).toInt()
    require(compression in 1..2 && header.get(98).toInt() in 1..2) // none or gzip
    require(header.get(99).toInt() == 1) // MVT, not raster or MapLibre tile encoding
    require(header.get(100).toInt() in 0..header.get(101).toInt() && header.get(101).toInt() in 1..22)
    fun degrees(offset: Int) = header.getInt(offset) / 1e7
    val coverage = Coverage(degrees(102), degrees(106), degrees(110), degrees(114))

    val size = metadata.last - metadata.first + 1
    require(size <= MAX_METADATA)
    val raw = ByteArray(size.toInt())
    input.seek(metadata.first)
    input.readFully(raw)
    val data = if (compression == 1) raw else GZIPInputStream(raw.inputStream()).use { stream ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            require(output.size() + count <= MAX_METADATA)
            output.write(buffer, 0, count)
        }
        output.toByteArray()
    }
    PmTiles(coverage, data.decodeToString(throwOnInvalidSequence = true))
}
