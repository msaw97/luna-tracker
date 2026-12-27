package pl.lunatracker.app.firmware

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal enum class RadioRole { T, R }

internal sealed interface OtaResult {
    data class Current(val build: Int) : OtaResult
    data object WrongRole : OtaResult
    data object Changed : OtaResult
    data class NotNewer(val current: Int) : OtaResult
    data class Trial(val build: Int) : OtaResult
}

private val greeting = Regex("LL1 OTA ([TR]) ([1-9][0-9]{0,9})")

// A line must end in LF, not CRLF or EOF. Never accumulate an unbounded line from a peer.
private fun InputStream.line(limit: Int): String {
    val line = StringBuilder()
    while (true) {
        val byte = read()
        if (byte == '\n'.code) return line.toString()
        if (byte !in 0x20..0x7e || line.length == limit) throw IOException()
        line.append(byte.toChar())
    }
}

/** One connection, one greeting. A null package is a read-only check, with no request. */
internal fun exchange(
    input: InputStream, output: OutputStream, role: RadioRole, firmware: FirmwarePackage?, expectedBuild: Int?,
): OtaResult {
    val match = greeting.matchEntire(input.line(20)) ?: throw IOException()
    val current = match.groupValues[2].toIntOrNull() ?: throw IOException()
    if (match.groupValues[1] != role.name) return OtaResult.WrongRole
    if (firmware == null) return OtaResult.Current(current)
    if (firmware.build <= current) return OtaResult.NotNewer(current)
    if (expectedBuild != current) return OtaResult.Changed

    output.write("LL1 PUT ${role.name}\n".toByteArray(Charsets.US_ASCII))
    firmware.writeTo(output)
    output.flush()
    if (input.line(10) != "LL1 REBOOT") throw IOException()
    return OtaResult.Trial(firmware.build)
}
