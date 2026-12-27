package pl.lunatracker.app.firmware

import org.junit.Assert.*
import org.junit.Test

class SetupPlanTest {
    private val fresh = UsbInfo('N', "NEW", 8, true)
    private val receiver = UsbInfo('R', "ARMED", 8, true)
    private val staged = receiver.copy(state = "STAGED")

    @Test fun noApprovalWithoutTheRightInspection() {
        for (step in SetupStep.entries) {
            assertFalse(SetupState(step).canWrite)
            if (step.readOnly || step == SetupStep.FACTORY) {
                assertFalse(SetupState(step, Inspection("usb", receiver)).canWrite)
            }
        }
        val password = SetupState(SetupStep.PASSWORD, Inspection("usb", receiver))
        assertTrue(password.canWrite)
        assertFalse(password.copy(inspection = null).canWrite)
        assertFalse(password.copy(busy = true).canWrite)
        assertFalse(password.copy(stopped = true).canWrite)
        assertFalse(password.copy(inspection = Inspection("usb", receiver.copy(ota = false))).canWrite)
        assertFalse(password.copy(inspection = Inspection("usb", staged)).canWrite)
    }

    @Test fun provisioningRequiresMatchingBuildAndExplicitRolesInOrder() {
        val preflight = SetupStep.CHECK_R
        assertTrue(preflight.readOnly)
        assertTrue(preflight.accepts(fresh))
        assertFalse(preflight.accepts(receiver))
        assertFalse(preflight.accepts(staged))
        val start = SetupState(preflight.next(), Inspection("usb", fresh), firstBoard = fresh, swapFrom = "other")
        assertTrue(start.canWrite)
        assertFalse(start.copy(swapFrom = "usb").canWrite)
        assertFalse(start.copy(firstBoard = null).canWrite)
        assertFalse(start.copy(firstBoard = staged).canWrite)
        assertFalse(start.copy(firstBoard = fresh.copy(build = 7)).canWrite)
        assertFalse(start.copy(firstBoard = fresh.copy(ota = false)).canWrite)
        val next = start.copy(step = start.step.next(), swapFrom = null)
        assertFalse(next.copy(firstBoard = null).canWrite)
        assertFalse(next.copy(firstBoard = fresh.copy(build = 7)).canWrite)
        assertFalse(next.copy(firstBoard = fresh.copy(ota = false)).canWrite)
        assertTrue(next.copy(firstBoard = fresh).canWrite)
        val arm = SetupState(next.step.next(), Inspection("usb", staged), firstBoard = fresh)
        assertTrue(arm.canWrite)
        assertFalse(arm.copy(inspection = Inspection("usb", receiver)).canWrite)
        assertFalse(arm.copy(step = arm.step.next()).canWrite)
        assertTrue(arm.copy(step = arm.step.next(), inspection = Inspection("usb", staged.copy(role = 'T'))).canWrite)
        assertEquals(SetupStep.INFO, arm.step.next().next())
    }

    @Test fun updateNeedsAnOwnerKeyAndNewerBuildAndGoesToReadback() {
        val step = SetupStep.UPDATE
        assertFalse(step.accepts(receiver))
        assertFalse(step.accepts(receiver, 8))
        assertFalse(step.accepts(receiver.copy(ota = false), 9))
        assertFalse(step.accepts(staged, 9))
        assertTrue(step.accepts(receiver, 9))
        assertEquals(SetupStep.RESTART, step.next())
        assertEquals(SetupStep.RESTART, SetupStep.FACTORY.next())
        assertTrue(SetupStep.RESTART.readOnly)
    }

    @Test fun onlyTargetDetachCanInterruptAnActiveWrite() {
        val idle = SetupState(SetupStep.PASSWORD, Inspection("usb", receiver))
        assertTrue(idle.affectedBy("other", false))
        val writing = idle.copy(busy = true)
        assertFalse(writing.affectedBy("other", false))
        assertFalse(writing.affectedBy("other", true))
        assertFalse(writing.affectedBy("usb", false))
        assertTrue(writing.affectedBy("usb", true))
        assertFalse(possibleRadio(0x1234, 0x5678))
        assertTrue(possibleRadio(0x2886, 0x0059))
    }

    @Test fun strictPinAndDeviceSelection() {
        assertTrue(validPin("abcdef0123456789".repeat(4)))
        assertFalse(validPin("0".repeat(63)))
        assertFalse(validPin("0".repeat(63) + "x"))
        assertTrue(setupCandidate(0x303a, 0x1001, false))
        assertTrue(setupCandidate(0x303a, 9, true))
        assertFalse(setupCandidate(0x303a, 9, false))
        assertFalse(setupCandidate(0x303a, 2, true))
        assertFalse(setupCandidate(0x2886, 0x0059, true))
    }
}
