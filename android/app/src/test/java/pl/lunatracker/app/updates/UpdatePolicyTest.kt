package pl.lunatracker.app.updates

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatePolicyTest {
    private val update = Update(11, "0.4.0+10", "a".repeat(64), 123, 1234)

    private fun accepted(
        pkg: String = "pl.lunatracker.app", version: String = update.version, code: Long = 11L,
        installed: Long = 10L, debug: Boolean = false, signers: Set<String> = setOf("original"),
        installedSigners: Set<String> = setOf("original"),
    ) = matchesInstalledRelease(update, pkg, version, code, installed, debug, signers, installedSigners)

    @Test fun requiresStrictlyNewerCodeMatchingTheSelectedRelease() {
        assertTrue(accepted())
        assertFalse(accepted(installed = 11L))
        assertFalse(accepted(installed = 12L))
        assertFalse(accepted(code = 12L))
        assertFalse(accepted(version = "0.4.0+9"))
    }

    @Test fun neverAcceptsADebugOrDifferentApplication() {
        assertFalse(accepted(debug = true))
        assertFalse(accepted(pkg = "pl.lunatracker.app.debug"))
        assertFalse(accepted(pkg = "org.example.other"))
    }

    @Test fun signerSetsMustMatchExactlyAndBeNonEmpty() {
        assertFalse(accepted(signers = emptySet(), installedSigners = emptySet()))
        assertFalse(accepted(signers = setOf("other")))
        assertFalse(accepted(signers = setOf("original", "other")))
        assertTrue(accepted(signers = setOf("one", "two"), installedSigners = setOf("two", "one")))
    }
}
