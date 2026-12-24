package pl.lunatracker.app.updates

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

private const val REPO = "msaw97/luna-tracker"
internal const val LATEST_APK = "https://github.com/$REPO/releases/latest/download/luna.apk"
private const val RELEASES = "https://api.github.com/repos/$REPO/releases"
private const val MAX_APK = 256L * 1024 * 1024

internal class NoRelease : IOException()
internal class InvalidRelease : IOException()
internal class LowSpace : IOException()
internal class UpdateHttpError(val status: Int) : IOException()
internal data class Update(val code: Int, val version: String, val digest: String, val asset: Long, val bytes: Long)

private fun checked(valid: Boolean) { if (!valid) throw InvalidRelease() }
private fun JsonObject.number(field: String): Long {
    val value = get(field)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
    return value?.asString?.toLongOrNull() ?: throw InvalidRelease()
}

private fun JsonObject.asset(name: String): JsonObject {
    val item = getAsJsonArray("assets").map { it.asJsonObject }.singleOrNull { it["name"]?.asString == name }
        ?: throw InvalidRelease()
    checked(item["state"].asString == "uploaded" && item.number("id") > 0)
    return item
}

// URLs in release notes, assets and update JSON are never used. Pin both files to the
// same release snapshot by asset ID; Latest may change while the user is deciding.
internal class ReleaseSource(private val open: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection }) {
    private fun <T> request(url: String, binary: Boolean = false, consume: (InputStream) -> T): T {
        val connection = open(URL(url))
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("User-Agent", "Luna-Tracker-Android")
            connection.setRequestProperty("Accept", if (binary) "application/octet-stream" else "application/json")
            connection.setRequestProperty("Accept-Encoding", "identity")
            val status = connection.responseCode
            if (status == 302 && binary && url.startsWith("$RELEASES/assets/")) {
                val location = URI(connection.getHeaderField("Location") ?: throw InvalidRelease())
                checked(location.scheme == "https" && location.userInfo == null && location.port in listOf(-1, 443) &&
                    location.host in setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com",
                        "github-releases.githubusercontent.com"))
                return request(location.toASCIIString(), binary = true, consume = consume)
            }
            if (status != 200) throw UpdateHttpError(status)
            return connection.inputStream.use(consume)
        } finally {
            connection.disconnect()
        }
    }

    private fun json(url: String, limit: Int = 16_384, asset: Boolean = false): JsonObject = request(url, asset) { stream ->
        val buf = ByteArray(limit + 1)
        var n = 0
        while (n <= limit) {
            val read = stream.read(buf, n, buf.size - n)
            if (read < 0) break
            n += read
        }
        checked(n in 1..limit)
        JsonParser.parseString(buf.decodeToString(0, n, throwOnInvalidSequence = true)).asJsonObject
    }

    suspend fun latest(): Update = runInterruptible {
        val release = try {
            json("$RELEASES/latest", limit = 512 * 1024)
        } catch (error: UpdateHttpError) {
            if (error.status == 404) throw NoRelease()
            throw error
        }
        checked(listOf("draft", "prerelease").all { field ->
            val flag = release.getAsJsonPrimitive(field)
            flag.isBoolean && !flag.asBoolean
        } && !release["published_at"].asString.isNullOrBlank())
        val apk = release.asset("luna.apk")
        val manifest = release.asset("luna-update.json")
        val bytes = apk.number("size")
        checked(bytes in 1..MAX_APK && manifest.number("size") in 1..16_384)
        val info = json("$RELEASES/assets/${manifest.number("id")}", asset = true)
        val code = info.number("versionCode")
        val name = info["versionName"].asString
        val digest = info["sha256"].asString
        checked(code in 1..2_100_000_000 && name.matches(Regex("[A-Za-z0-9.+_-]{1,64}")) &&
            digest.matches(Regex("[a-f0-9]{64}")))
        apk["digest"]?.takeUnless { it.isJsonNull }?.let { checked(it.asString == "sha256:$digest") }
        Update(code.toInt(), name, digest, apk.number("id"), bytes)
    }

    suspend fun download(update: Update, target: File, progress: (Int) -> Unit) {
        val context = coroutineContext
        try {
            runInterruptible {
                val folder = requireNotNull(target.parentFile)
                folder.mkdirs()
                if (folder.usableSpace < update.bytes + 16 * 1024 * 1024) throw LowSpace()
                request("$RELEASES/assets/${update.asset}", binary = true) { input ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(128 * 1024)
                    var total = 0L
                    var percent = -1
                    target.outputStream().use { output ->
                        while (true) {
                            context.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            checked(total <= update.bytes)
                            output.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            val next = (total * 100 / update.bytes).toInt()
                            if (percent != next) { percent = next; progress(next) }
                        }
                    }
                    checked(total == update.bytes && digest.digest().joinToString("") { "%02x".format(it) } == update.digest)
                }
            }
        } catch (failure: Exception) {
            target.delete()
            throw failure
        }
    }
}
