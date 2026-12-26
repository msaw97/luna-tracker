package pl.lunatracker.app.firmware

import java.io.File
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

// One reviewed file, not a feed. Updating the allowlist requires a new signed APK.
internal const val ORIGINAL_FW = "2.7.15.567b8ea"
internal const val TARGET_FW = "2.7.26.54e0d8d"
internal const val PARTITION_MD5 = "801ba71678a964614657a6d8fbc6baca" // 0x8000..0x8bff, both releases
internal const val IMAGE_BYTES = 2_141_696
private const val SHA256 = "506cf14241a70be1447adef3bb66eebf7680a5b212acde0cfc4796077af0fb97"
private const val IMAGE_URL = "https://release.meshtastic.org/$TARGET_FW/firmware-seeed-xiao-s3-$TARGET_FW.bin"

internal fun verifyFirmware(image: ByteArray) {
    require(image.size == IMAGE_BYTES && image.size <= 0x330000)
    require(image[0] == 0xe9.toByte() && image[12] == 9.toByte() && image[13] == 0.toByte()) // S3
    val digest = MessageDigest.getInstance("SHA-256").digest(image)
    require(digest.contentEquals(SHA256.chunked(2).map { it.toInt(16).toByte() }.toByteArray()))
}

internal fun readFirmware(input: InputStream, progress: (Int) -> Unit = {}): ByteArray {
    val bytes = ByteArray(IMAGE_BYTES)
    var offset = 0
    while (offset < bytes.size) {
        val n = input.read(bytes, offset, minOf(32_768, bytes.size - offset))
        require(n > 0)
        offset += n
        progress(offset * 100 / bytes.size)
    }
    require(input.read() == -1)
    verifyFirmware(bytes)
    return bytes
}

/** Private offline copy. Never accept arbitrary URLs, ZIPs, factory images or local imports. */
internal class FirmwarePackage(directory: File) {
    private val saved = File(directory, "xiao-$TARGET_FW.bin")

    fun load(): ByteArray = saved.inputStream().use { readFirmware(it) }

    fun download(progress: (Int) -> Unit) {
        val connection = URL(IMAGE_URL).openConnection() as HttpsURLConnection
        val image = try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 12_000
            connection.readTimeout = 25_000
            connection.setRequestProperty("User-Agent", "LunaTracker/1.0 (Android; firmware update)")
            connection.setRequestProperty("Accept-Encoding", "identity")
            require(connection.responseCode == 200)
            require(connection.contentLengthLong in setOf(-1L, IMAGE_BYTES.toLong()))
            connection.inputStream.use { readFirmware(it, progress) }
        } finally {
            connection.disconnect()
        }
        val partial = File(saved.parentFile, "${saved.name}.part")
        try {
            partial.writeBytes(image)
            check(partial.renameTo(saved))
        } finally {
            partial.delete()
        }
    }
}
