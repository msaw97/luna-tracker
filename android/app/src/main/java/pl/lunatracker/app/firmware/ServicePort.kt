package pl.lunatracker.app.firmware

/** Blocking, exclusive CDC link. Callers own (and clear) request and reply buffers. */
internal interface ServicePort {
    fun write(data: ByteArray)
    fun read(timeoutMs: Int): ByteArray?
}
