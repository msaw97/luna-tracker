package pl.lunatracker.app.history

import pl.lunatracker.app.maps.validPoint

/** A detail screen's incremental, worker-confined projection. Never used for distance or storage. */
internal class RouteTrace(val id: Long) {
    private data class Vertex(val seq: Int, val point: Pair<Double, Double>)
    private val vertices = ArrayList<Vertex>()
    var count = 0
        private set

    fun append(seq: Int, point: Pair<Double, Double>) {
        require(seq == count + 1 && point.validPoint())
        vertices.add(Vertex(seq, point))
        count = seq
        if (vertices.size > MAX_VERTICES) compact()
    }

    fun snapshot() = vertices.map { it.point }

    // Keep every fix on normal walks. For long recordings preserve both ends and the
    // four extrema in each time-ordered bucket, including on subsequent compactions.
    private fun compact() {
        val bucketSize = Integer.highestOneBit(count / MAX_VERTICES) * 16
        val retained = ArrayList<Vertex>()
        var start = 0
        while (start < vertices.size) {
            val bucket = (vertices[start].seq - 1) / bucketSize
            var end = start + 1
            while (end < vertices.size && (vertices[end].seq - 1) / bucketSize == bucket) end++
            val group = vertices.subList(start, end)
            val south = group.minBy { it.point.first }
            val north = group.maxBy { it.point.first }
            val west = group.minBy { it.point.second }
            val east = group.maxBy { it.point.second }
            group.filterTo(retained) { it.seq == 1 || it.seq == count ||
                it === south || it === north || it === west || it === east }
            start = end
        }
        vertices.clear()
        vertices.addAll(retained)
    }

    companion object {
        const val MAX_VERTICES = 16_384
    }
}
