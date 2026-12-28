package pl.lunatracker.app.firmware

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class ReadVia { USB, WIFI }

internal data class RadioReading(val build: Int, val via: ReadVia, val canUpdate: Boolean) {
    fun comparison(offered: Int?) = if (canUpdate && offered != null) compareBuilds(build, offered) else null
}

/** Display only. A role is not a device identity and a previous read never authorizes a write. */
internal class RadioReadings {
    private val mutable = MutableStateFlow<Map<RadioRole, RadioReading>>(emptyMap())
    val last = mutable.asStateFlow()

    fun wifi(role: RadioRole, checkedBuild: Int?) {
        mutable.value = if (checkedBuild == null) mutable.value - role
        else mutable.value + (role to RadioReading(checkedBuild, ReadVia.WIFI, canUpdate = true))
    }

    fun usb(board: UsbInfo) {
        val role = RadioRole.entries.find { it.name.single() == board.role } ?: return
        mutable.value = mutable.value + (role to RadioReading(board.build, ReadVia.USB, board.canUpdate))
    }

    fun beforeUsbWrite(step: SetupStep, board: UsbInfo?) {
        when {
            step == SetupStep.FACTORY || step.pairing -> mutable.value = emptyMap()
            step == SetupStep.UPDATE -> mutable.value = mutable.value.filterKeys { it.name.single() != board?.role }
        }
    }
}
