package pl.lunatracker.app.updates

import java.io.ByteArrayInputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReleaseSourceTest {
    @get:Rule val folder = TemporaryFolder()
    private val api = "https://api.github.com/repos/msaw97/luna-tracker/releases"
    private val manifestUrl = "$api/assets/17"
    // SHA-256 of the three bytes "abc".
    private val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val update = Update(42, "1.2.3+test", digest, 5_000_000_001L, 3L)
    private val apkUrl = "$api/assets/${update.asset}"

    private fun manifest(code: String = "42", name: String = "1.2.3+test", hash: String = digest) =
        """{"versionCode":$code,"versionName":"$name","sha256":"$hash","url":"https://ignored.invalid/apk"}"""

    private fun apkAsset(size: Long = 3, hash: String? = digest, state: String = "uploaded"): String {
        val checksum = hash?.let { ",\"digest\":\"sha256:$it\"" }.orEmpty()
        return """{"name":"luna.apk","state":"$state","id":5000000001,"size":$size$checksum,
            "browser_download_url":"https://ignored.invalid/luna.apk"}"""
    }

    private fun manifestAsset(size: Int = manifest().length) =
        """{"name":"luna-update.json","state":"uploaded","id":17,"size":$size,"url":"https://ignored.invalid/json"}"""

    private fun release(
        assets: String = "${apkAsset()},${manifestAsset()}",
        draft: Boolean = false, prerelease: Boolean = false, published: String = "2026-01-02T00:00:00Z",
    ) = """{"draft":$draft,"prerelease":$prerelease,"published_at":"$published","assets":[$assets]}"""

    private class Response(
        val address: String, body: String = "", private val status: Int = 200, private val location: String? = null,
        private val binary: Boolean = true, chunk: Int = Int.MAX_VALUE,
    ) : HttpsURLConnection(URL(address)) {
        val input = object : ByteArrayInputStream(body.toByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, chunk))
        }
        var disconnected = false
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() { disconnected = true }
        override fun getCipherSuite() = error("No TLS in fixtures")
        override fun getLocalCertificates() = null
        override fun getServerCertificates() = error("No TLS in fixtures")
        override fun getInputStream() = input
        override fun getHeaderField(name: String?) = if (name == "Location") location else null
        override fun getResponseCode(): Int {
            assertFalse(instanceFollowRedirects)
            assertFalse(useCaches)
            assertTrue(connectTimeout > 0 && readTimeout > 0)
            assertEquals("GET", requestMethod)
            assertEquals("identity", getRequestProperty("Accept-Encoding"))
            assertEquals(if (binary) "application/octet-stream" else "application/json", getRequestProperty("Accept"))
            assertNull(getRequestProperty("Authorization"))
            return status
        }
    }

    private fun latestReply(body: String = release(), status: Int = 200) =
        Response("$api/latest", body, status, binary = false)

    // Match strings, not URL.equals (which can trigger DNS). No fallback to a real connection.
    private fun <T> exchange(vararg replies: Response, block: suspend ReleaseSource.() -> T): T {
        val pending = replies.iterator()
        val source = ReleaseSource { url ->
            assertTrue("Unexpected request: $url", pending.hasNext())
            pending.next().also { assertEquals(it.address, url.toString()) }
        }
        try {
            return runBlocking { source.block() }
        } finally {
            for (reply in replies) assertTrue("Unused or still connected: ${reply.address}", reply.disconnected)
        }
    }

    @Test fun latestPinsBothAssetsByIdAndDownloadsVerifiedBytes() {
        val target = folder.root.resolve("updates/luna.apk")
        val progress = mutableListOf<Int>()
        exchange(latestReply(), Response(manifestUrl, manifest()), Response(apkUrl, "abc", chunk = 1)) {
            val result = latest()
            assertEquals(update, result)
            download(result, target) { progress.add(it) }
        }
        assertEquals("abc", target.readText())
        assertEquals(listOf(33, 66, 100), progress)
    }

    @Test fun anonymousLatestAcceptsMissingOptionalGithubDigest() {
        val body = release("${manifestAsset()},${apkAsset(hash = null)}")
        assertEquals(update, exchange(latestReply(body), Response(manifestUrl, manifest())) { latest() })
    }

    @Test fun rejectsBadManifestMetadataAndConflictingGithubDigest() {
        val body = release("${apkAsset(hash = null)},${manifestAsset()}")
        for (info in listOf(
            manifest(code = "0"), manifest(code = "2100000001"), manifest(code = "\"42\""),
            manifest(name = ""), manifest(name = "../apk"), manifest(name = "x".repeat(65)),
            manifest(hash = digest.dropLast(1)), manifest(hash = digest.uppercase()), manifest(hash = "z".repeat(64)),
        )) {
            assertThrows(InvalidRelease::class.java) {
                exchange(latestReply(body), Response(manifestUrl, info)) { latest() }
            }
        }
        assertThrows(InvalidRelease::class.java) {
            exchange(latestReply(), Response(manifestUrl, manifest(hash = "0".repeat(64)))) { latest() }
        }
    }

    @Test fun rejectsUnpublishedOrAmbiguousReleasesBeforeFetchingMetadata() {
        val apk = apkAsset()
        val info = manifestAsset()
        for (body in listOf(
            release(draft = true), release(prerelease = true), release(published = " "),
            release("$apk,$apk,$info"), release("$apk,$info,$info"), release(apk), release(info),
            release("${apkAsset(state = "new")},$info"),
        )) {
            assertThrows(InvalidRelease::class.java) { exchange(latestReply(body)) { latest() } }
        }
    }

    @Test fun boundsDeclaredSizesAndActualJsonBodies() {
        for (body in listOf(
            release("${apkAsset(0)},${manifestAsset()}"),
            release("${apkAsset(256L * 1024 * 1024 + 1)},${manifestAsset()}"),
            release("${apkAsset()},${manifestAsset(0)}"), release("${apkAsset()},${manifestAsset(16_385)}"),
            release().padEnd(512 * 1024 + 1),
        )) {
            assertThrows(InvalidRelease::class.java) { exchange(latestReply(body)) { latest() } }
        }
        assertThrows(InvalidRelease::class.java) {
            exchange(latestReply(), Response(manifestUrl, manifest().padEnd(16_385))) { latest() }
        }
    }

    @Test fun acceptsGithubStorageRedirectsAnonymously() {
        for (host in listOf(
            "release-assets.githubusercontent.com", "objects.githubusercontent.com:443",
            "github-releases.githubusercontent.com",
        )) {
            val storage = "https://$host/files/17?part=1"
            val result = exchange(
                latestReply(), Response(manifestUrl, status = 302, location = storage), Response(storage, manifest()),
            ) { latest() }
            assertEquals(update, result)
        }
    }

    @Test fun rejectsUntrustedAssetRedirectsWithoutFollowingThem() {
        val host = "release-assets.githubusercontent.com"
        for (location in listOf(
            null, "/relative", "http://$host/file", "https://$host:444/file", "https://user@$host/file",
            "https://$host.invalid/file", "https://other.githubusercontent.com/file",
        )) {
            assertThrows(InvalidRelease::class.java) {
                exchange(latestReply(), Response(manifestUrl, status = 302, location = location)) { latest() }
            }
        }
    }

    @Test fun noRedirectsForLatestOrSecondStorageHop() {
        val storage = "https://objects.githubusercontent.com/asset"
        val latestError = assertThrows(UpdateHttpError::class.java) {
            exchange(Response("$api/latest", status = 302, location = storage, binary = false)) { latest() }
        }
        assertEquals(302, latestError.status)
        val target = folder.root.resolve("luna.apk")
        val storageError = assertThrows(UpdateHttpError::class.java) {
            exchange(
                Response(apkUrl, status = 302, location = storage),
                Response(storage, status = 302, location = "$storage/again"),
            ) { download(update, target) {} }
        }
        assertEquals(302, storageError.status)
        assertFalse(target.exists())
    }

    @Test fun distinguishesNoPublicReleaseFromApiAndAssetErrors() {
        assertThrows(NoRelease::class.java) { exchange(latestReply(status = 404)) { latest() } }
        for (status in listOf(401, 403, 429, 503)) {
            val error = assertThrows(UpdateHttpError::class.java) {
                exchange(latestReply(status = status)) { latest() }
            }
            assertEquals(status, error.status)
        }
        val missingAsset = assertThrows(UpdateHttpError::class.java) {
            exchange(latestReply(), Response(manifestUrl, status = 404)) { latest() }
        }
        assertEquals(404, missingAsset.status)
    }

    @Test fun deletesShortOversizedAndWrongHashDownloads() {
        val target = folder.root.resolve("luna.apk")
        for (expected in listOf(update.copy(bytes = 4), update.copy(bytes = 2), update.copy(digest = "0".repeat(64)))) {
            assertThrows(InvalidRelease::class.java) {
                exchange(Response(apkUrl, "abc", chunk = 1)) { download(expected, target) {} }
            }
            assertFalse(target.exists())
        }
    }

    @Test fun cancellationStopsReadingAndDeletesPartialDownload() {
        val target = folder.root.resolve("luna.apk")
        val reply = Response(apkUrl, "abc", chunk = 1)
        assertThrows(CancellationException::class.java) {
            exchange(reply) {
                val context = coroutineContext
                download(update, target) {
                    assertEquals(33, it)
                    assertTrue(target.exists())
                    context.cancel()
                }
            }
        }
        assertEquals(2, reply.input.available())
        assertFalse(target.exists())
    }
}
