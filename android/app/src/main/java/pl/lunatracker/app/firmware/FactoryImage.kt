package pl.lunatracker.app.firmware

import java.io.EOFException
import java.io.InputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.AlgorithmParameters
import java.security.MessageDigest
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec

/** First installation only. Use read for documents; the internal constructor also permits ROM fixtures. */
internal class FactoryImage(
    val bootloader: ByteArray,
    val partitions: ByteArray,
    val otadata: ByteArray,
    val app: ByteArray,
    val build: Int,
) {
    companion object {
        // IDF 5.5.2 partitions.csv, including the MD5 record and FF padding.
        private const val TABLE_SHA256 = "8b14c4a5e76c81fa433a30cd98549c518261b6b731251618cf391024cd438822"

        /** The full pin must come from an independent trusted source, not the document provider. */
        fun read(input: InputStream, expectedSha256: String): FactoryImage {
            val pin = parseHash(expectedSha256)
            val digest = MessageDigest.getInstance("SHA-256")
            fun part(size: Int): ByteArray {
                val bytes = ByteArray(size)
                var pos = 0
                while (pos < size) {
                    val count = input.read(bytes, pos, size - pos)
                    if (count <= 0) throw EOFException()
                    pos += count
                }
                digest.update(bytes)
                return bytes
            }

            val header = ByteBuffer.wrap(part(24)) // big-endian LUNAFAC1, no supplied flash addresses
            require(header.array().matches(0, "LUNAFAC1"))
            val build = header.getInt(8)
            val bootSize = header.getInt(12)
            val appSize = header.getInt(16)
            val pointOffset = header.getInt(20)
            require(build > 0 && bootSize in 144..0x8000 && appSize in 288..0x300000)
            require(pointOffset in 288..appSize - 65)
            val boot = part(bootSize)
            val table = part(0xc00)
            val otadata = part(0x2000)
            val app = part(appSize)
            require(input.read() == -1 && MessageDigest.isEqual(pin, digest.digest()))

            require(digest.digest(table).contentEquals(parseHash(TABLE_SHA256)))
            require(otadata.all { it == 0xff.toByte() })
            checkEsp(boot, bootloader = true)
            val firstEnd = checkEsp(app, bootloader = false)
            val idf = "v5.5.2".padEnd(32, '\u0000')
            require(boot.matches(40, idf) && app.matches(144, idf))
            require(app.matches(48, "ll1-$build\u0000") && app.matches(80, "luna-link\u0000"))
            require(pointOffset <= firstEnd - 65)
            checkPoint(app, pointOffset)
            return FactoryImage(boot, table, otadata, app, build)
        }

        private fun parseHash(hex: String): ByteArray {
            require(hex.length == 64 && hex.all { it in "0123456789abcdefABCDEF" })
            return ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }

        private fun ByteArray.matches(offset: Int, text: String) =
            String(this, offset, text.length, Charsets.US_ASCII) == text

        /** Validate the ESP image and return the exclusive end of the first data segment. */
        private fun checkEsp(image: ByteArray, bootloader: Boolean): Int {
            val fields = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN)
            val segments = image[1].toInt()
            require(image.size % 16 == 0 && image[0] == 0xe9.toByte() && segments in 1..16)
            require(fields.getShort(2).toInt() == 0x3f02 && fields.getShort(12).toInt() == 9) // DIO, 80 MHz, 8 MiB, S3
            require(image[23].toInt() == 1)
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(image, 0, image.size - 32)
            require(digest.digest().contentEquals(image.copyOfRange(image.size - 32, image.size)))

            val entry = fields.getInt(4)
            require(entry in 0x40370000 until 0x403e0000)
            var entryLoaded = false
            var checksum = 0xef
            val checksumPos = image.size - 33
            var pos = 24
            var firstEnd = 0
            repeat(segments) { index ->
                require(pos <= checksumPos - 8)
                val address = fields.getInt(pos)
                val size = fields.getInt(pos + 4)
                pos += 8
                require(size in 1..checksumPos - pos && size % 4 == 0)
                // IDF 5.5.2 esp32s3/bootloader.ld: only DRAM (descriptor first) and IRAM.
                if (bootloader) {
                    require(address in 0x3fce2700..0x3fce7700 - size || address in 0x403c8700..0x403d2700 - size)
                }
                if (index == 0) {
                    firstEnd = pos + size
                    if (bootloader) {
                        require(address < 0x3fce7700 && size >= 80)
                        require(fields.getInt(32) == 0x50 && fields.getInt(36) == 1)
                    } else {
                        // flash.text can shift the DROM descriptor by whole MMU pages.
                        require(address in 0x3c000020..0x3e000000 - size && address % 0x10000 == 0x20)
                        require(size >= 256 && fields.getInt(32) == 0xabcd5432.toInt())
                    }
                }
                if (address in 0..entry && entry - address < size) entryLoaded = true
                for (i in pos until pos + size) checksum = checksum xor (image[i].toInt() and 0xff)
                pos += size
            }
            require(entryLoaded && (pos or 15) == checksumPos && checksum.toByte() == image[checksumPos])
            for (i in pos until checksumPos) require(image[i].toInt() == 0)
            return firstEnd
        }

        // A well-formed embedded P-256 point is a build check, NOT a source of trust.
        private fun checkPoint(app: ByteArray, offset: Int) {
            require(app[offset].toInt() == 4)
            val x = BigInteger(1, app.copyOfRange(offset + 1, offset + 33))
            val y = BigInteger(1, app.copyOfRange(offset + 33, offset + 65))
            val params = AlgorithmParameters.getInstance("EC")
            params.init(ECGenParameterSpec("secp256r1"))
            val curve = params.getParameterSpec(ECParameterSpec::class.java).curve
            val p = (curve.field as ECFieldFp).p
            require(x < p && y < p && (y * y).mod(p) == (x * x * x + curve.a * x + curve.b).mod(p))
        }
    }
}
