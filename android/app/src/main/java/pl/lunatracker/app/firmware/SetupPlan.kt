package pl.lunatracker.app.firmware

/** One deliberate operation at a time. Connecting a cable never advances this plan. */
internal enum class SetupStep {
    INFO, FACTORY, UPDATE, PASSWORD, CHECK_R, STAGE_T, STAGE_R, ARM_R, ARM_T, VERIFY_T, VERIFY_R, RESTART;

    val readOnly get() = this == INFO || this == CHECK_R || this == VERIFY_T || this == VERIFY_R || this == RESTART
    val partialPair get() = this == STAGE_R || this == ARM_R || this == ARM_T
    val pairing get() = this == STAGE_T || partialPair
    val role get() = when (this) {
        STAGE_T, ARM_T, VERIFY_T -> 'T'
        STAGE_R, ARM_R, VERIFY_R -> 'R'
        else -> null
    }

    fun next(): SetupStep = when (this) {
        CHECK_R -> STAGE_T
        STAGE_T -> STAGE_R
        STAGE_R -> ARM_R
        ARM_R -> ARM_T
        VERIFY_T -> VERIFY_R
        UPDATE, FACTORY -> RESTART
        else -> INFO
    }

    fun accepts(board: UsbInfo, newBuild: Int? = null): Boolean = when (this) {
        CHECK_R, STAGE_T, STAGE_R -> board.state == "NEW" && board.role == 'N'
        ARM_R, ARM_T -> board.state == "STAGED" && board.role == role
        VERIFY_T, VERIFY_R -> board.state in listOf("STAGED", "ARMED") && board.role == role
        PASSWORD, UPDATE -> board.ota && board.state == "ARMED" && board.role in "TR" &&
            (this == PASSWORD || (newBuild != null && newBuild > board.build))
        INFO, RESTART -> true
        FACTORY -> false // Requires the ROM, not a running radio.
    }
}

internal fun setupCandidate(vid: Int, pid: Int, rom: Boolean): Boolean =
    vid == 0x303a && (pid == 0x1001 || (rom && pid == 0x0009))

internal fun possibleRadio(vid: Int, pid: Int) =
    setupCandidate(vid, pid, true) || (vid == 0x2886 && pid == 0x0059)

internal fun validPin(pin: String): Boolean = pin.length == 64 &&
    pin.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
