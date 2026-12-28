package pl.lunatracker.app.firmware

import java.io.InputStream
import java.io.SequenceInputStream

/** The trusted APK carries one ESP application, not two independently selected releases. */
internal class RadioBundle private constructor(val factory: FactoryImage, val update: FirmwarePackage) {
    companion object {
        fun read(input: InputStream, factoryPin: String, otaHeader: String): RadioBundle {
            require(otaHeader.length == 224 && otaHeader.all { it in "0123456789abcdef" })
            val header = ByteArray(112) { otaHeader.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            val factory = FactoryImage.read(input, factoryPin)
            // Exactly the bytes signed by the publisher. Gradle checks the signature against the
            // factory key; the running radio still authenticates every update with its own key.
            val update = SequenceInputStream(header.inputStream(), factory.app.inputStream()).use(FirmwarePackage::read)
            require(update.build == factory.build)
            return RadioBundle(factory, update)
        }
    }
}

internal enum class BuildStatus { AVAILABLE, CURRENT, AHEAD }

internal fun compareBuilds(installed: Int, offered: Int) = when {
    installed < offered -> BuildStatus.AVAILABLE
    installed == offered -> BuildStatus.CURRENT
    else -> BuildStatus.AHEAD
}

// The 0.1.x release line starts at LL1 build 1. Comparisons and signed images use the raw build.
internal fun firmwareVersion(build: Int): String {
    require(build > 0)
    return "0.1.${build - 1}"
}
