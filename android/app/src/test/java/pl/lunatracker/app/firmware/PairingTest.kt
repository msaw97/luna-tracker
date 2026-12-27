package pl.lunatracker.app.firmware

import java.io.IOException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.lunatracker.app.firmware.Pairing.Step

class PairingTest {
    private val t = Board('T')
    private val r = Board('R')

    private fun fails(session: Pairing, call: () -> Unit) {
        val failure = assertThrows(Pairing.Failure::class.java) { call() }
        assertNull(failure.cause)
        assertEquals(Pairing.Failure().message, failure.message)
        assertEquals(Step.CLOSED, session.step)
    }

    @Test fun oneWritePerCallWithFreshInfoBeforeAndAfter() {
        val p = Pairing()
        assertEquals(Step.STAGE_T, p.step)
        assertFalse(p.mayHaveWritten)
        t.fragment = 1
        t.reply = { line -> if (t.calls.size == 1) ascii("LL1 BOOT\n") + line else line }
        p.stage(t, 'T')
        assertEquals(Step.STAGE_R, p.step)
        assertTrue(p.mayHaveWritten)
        assertEquals(listOf("INFO", "STAGE", "INFO"), t.calls)
        assertTrue(r.calls.isEmpty())
        p.stage(r, 'R')
        assertEquals(Step.ARM_R, p.step)
        assertTrue(t.key.contentEquals(r.key))
        assertEquals("STAGED", r.state)
        p.arm(r, 'R')
        assertEquals(Step.ARM_T, p.step)
        assertEquals("STAGED", t.state)
        assertEquals("ARMED", r.state)
        p.arm(t, 'T')
        assertEquals(Step.DONE, p.step)
        val sequence = listOf("INFO", "STAGE", "INFO", "INFO", "ARM", "INFO")
        assertEquals(sequence, t.calls)
        assertEquals(sequence, r.calls)
        val challenges = t.nonces + r.nonces
        assertTrue(challenges.indices.all { i -> (0 until i).none { j -> challenges[i].contentEquals(challenges[j]) } })
        t.checkCleared()
        r.checkCleared()
        fails(p) { p.arm(t, 'T') }
        assertEquals(sequence, t.calls)
        val other = Board('T')
        Pairing().use { it.stage(other, 'T') }
        assertFalse(other.key.contentEquals(t.key))
    }

    @Test fun lifetimeNeverRestartsAfterStage() {
        var now = 100L
        val session = Pairing { now }
        now += 590_000
        session.stage(t, 'T')
        assertTrue(session.remainingMs in 1L..10_000L)
        now += 10_000
        assertEquals(0L, session.remainingMs)
        assertEquals(Step.CLOSED, session.step)
        assertTrue(session.mayHaveWritten)
        fails(session) { session.stage(r, 'R') }
        assertTrue(r.calls.isEmpty())
    }

    @Test fun noRekeyResumeSkippingOrMixingActions() {
        for (role in listOf('R', 'N', 't')) Pairing().also { p -> fails(p) { p.stage(t, role) } }
        Pairing().also { p -> fails(p) { p.arm(r, 'R') } }
        assertTrue(t.calls.isEmpty() && r.calls.isEmpty())
        val p = Pairing()
        p.stage(t, 'T')
        fails(p) { p.stage(t, 'R') } // same physical board again
        fails(p) { p.stage(r, 'R') }
        assertTrue(r.calls.isEmpty())
        Pairing().also { q -> fails(q) { q.stage(t, 'T') } }
        assertEquals(1, t.calls.count { it == "STAGE" })
        t.state = "NEW"
        val q = Pairing()
        q.stage(t, 'T')
        q.stage(r, 'R')
        fails(q) { q.arm(t, 'T') }
        assertFalse("ARM" in t.calls)
        val verify = Pairing()
        verify.verify(t, 'T')
        fails(verify) { verify.arm(r, 'R') }
        assertFalse("ARM" in r.calls)
    }

    @Test fun stageNeedsCorrectFreshKeyOnReadbackNotJustAnAck() {
        val p = Pairing()
        t.reply = { line ->
            if (t.calls.last() == "STAGE") t.key[0] = t.key[0].inc()
            line
        }
        fails(p) { p.stage(t, 'T') }
        assertTrue(p.mayHaveWritten)
        fails(p) { p.stage(r, 'R') }
        assertTrue(r.calls.isEmpty())
        t.checkCleared()
    }

    @Test fun armRejectsSubstitutionAndStaleProofEvenWithCurrentNonce() {
        for (fault in listOf("key", "role", "state", "proof", "nonce")) {
            val p = Pairing()
            val rx = Board('R')
            p.stage(Board('T'), 'T')
            p.stage(rx, 'R')
            val previous = rx.nonces.last()
            when (fault) {
                "key" -> rx.key[31] = rx.key[31].inc()
                "role" -> rx.role = 'T'
                "state" -> rx.state = "ARMED"
                "proof" -> rx.reply = { line -> rx.proof(previous).copyInto(line, line.size - 65); line }
                "nonce" -> rx.reply = { line -> previous.copyInto(line, 9); line }
            }
            fails(p) { p.arm(rx, 'R') }
            assertFalse("ARM" in rx.calls)
        }
    }

    @Test fun failedReceiverAckOrReadbackNeverUnlocksTracker() {
        for (fault in listOf("error", "reset", "reboot", "ack", "wrong state", "proof")) {
            val p = Pairing()
            val tx = Board('T')
            val rx = Board('R')
            p.stage(tx, 'T')
            p.stage(rx, 'R')
            rx.reply = { line ->
                when {
                    rx.calls.last() == "ARM" -> when (fault) {
                        "error" -> ascii("LL1 ERROR\n")
                        "reset" -> ascii("LL1 BOOT\n") + line
                        "ack" -> line + line
                        "wrong state" -> { rx.state = "STAGED"; line }
                        "proof" -> { rx.key[0] = rx.key[0].inc(); line }
                        else -> line
                    }
                    fault == "reboot" && rx.state == "ARMED" -> ascii("LL1 BOOT\n") + line
                    else -> line
                }
            }
            fails(p) { p.arm(rx, 'R') }
            assertEquals(1, rx.calls.count { it == "ARM" })
            fails(p) { p.arm(tx, 'T') }
            assertFalse("ARM" in tx.calls)
        }
    }

    @Test fun independentVerificationUsesOnlyOneSharedFreshChallenge() {
        for (state in listOf("STAGED", "ARMED")) {
            t.state = state
            r.state = state
            val p = Pairing()
            assertEquals(state, p.verify(t, 'T'))
            assertEquals(Step.VERIFY_R, p.step)
            assertEquals(state, p.verify(r, 'R'))
            assertEquals(Step.DONE, p.step)
            assertFalse(p.mayHaveWritten)
            assertTrue(t.nonces.last().contentEquals(r.nonces.last()))
        }
        assertFalse(t.nonces.first().contentEquals(t.nonces.last()))
        assertEquals(listOf("INFO", "INFO"), t.calls)
        assertEquals(t.calls, r.calls)
    }

    @Test fun verifyRejectsNewDifferentKeyRoleStateOrPreviousReply() {
        Pairing().also { p -> fails(p) { p.verify(t, 'T') } }
        t.state = "ARMED"
        for (fault in listOf("role", "key", "state", "replay", "proof format")) {
            val rx = Board('R', "ARMED")
            val p = Pairing()
            p.verify(t, 'T')
            when (fault) {
                "role" -> rx.role = 'T'
                "key" -> rx.key[0] = rx.key[0].inc()
                "state" -> rx.state = "STAGED"
                "replay" -> rx.reply = { line -> t.nonces.first().copyInto(line, 9); line }
                "proof format" -> rx.reply = { line -> line[line.size - 2] = 'A'.code.toByte(); line }
            }
            fails(p) { p.verify(rx, 'R') }
            assertFalse(p.mayHaveWritten)
        }
    }

    @Test fun malformedExtraOrStaleLinesNeverAuthorizeStage() {
        val faults: List<(ByteArray) -> ByteArray> = listOf(
            { line -> ascii("LL1 BOOT") + line }, { line -> line + line }, { line -> line + 32.toByte() },
            { line -> line.copyOf(line.size - 1) + ascii("\r\n") }, { line -> ByteArray(127) { 32 } + line },
            { line -> line[9] = 'X'.code.toByte(); line }, { line -> line[line.size - 2] = 32; line },
            { _ -> ascii("LL1 ERROR\n") }, { line -> byteArrayOf(0) + line },
        )
        for (fault in faults) {
            val p = Pairing()
            val board = Board('T')
            board.reply = fault
            fails(p) { p.stage(board, 'T') }
            assertFalse(p.mayHaveWritten)
            assertEquals(listOf("INFO"), board.calls)
            board.checkCleared()
        }
    }

    @Test fun disconnectAndLostAckAreTerminalAndSanitized() {
        var now = 0L
        val p = Pairing { now }
        t.reply = { line -> if (t.calls.last() == "STAGE") throw IOException("private driver text") else line }
        fails(p) { p.stage(t, 'T') }
        assertTrue(p.mayHaveWritten)
        t.checkCleared()
        val q = Pairing { now }
        val tx = Board('T')
        tx.beforeRead = { if (tx.state == "STAGED") now += 5_000 }
        fails(q) { q.stage(tx, 'T') }
        assertTrue(q.mayHaveWritten)
        assertEquals(listOf("INFO", "STAGE"), tx.calls)
        tx.checkCleared()
    }

    @Test fun closeExpiryAndOverlapCannotAdvanceOrStartAnotherWrite() {
        var now = 0L
        val p = Pairing { now }
        p.stage(t, 'T')
        now += 600_000
        assertEquals(Step.CLOSED, p.step)
        fails(p) { p.stage(r, 'R') }
        assertTrue(p.mayHaveWritten && r.calls.isEmpty())
        p.close()
        p.close()
        for (fault in listOf("close", "expiry", "overlap", "detach")) {
            val q = Pairing { now }
            val tx = Board('T')
            tx.beforeRead = {
                when (fault) {
                    "close" -> q.close()
                    "expiry" -> now += 600_000
                    "overlap" -> fails(q) { q.stage(tx, 'T') }
                    "detach" -> throw IOException("private disconnect")
                }
            }
            fails(q) { q.stage(tx, 'T') }
            assertFalse(q.mayHaveWritten)
            assertEquals(listOf("INFO"), tx.calls)
        }
    }

    @Test fun wifiIsSeparateArmedOnlyAndConsumesPassword() {
        for (length in listOf(16, 63)) {
            val board = Board('R', "ARMED")
            val pw = password(length)
            val p = Pairing()
            p.wifi(board, 'R', pw)
            assertTrue(pw.all { it.code == 0 })
            assertTrue(p.mayHaveWritten)
            assertEquals(Step.DONE, p.step)
            assertEquals(listOf("INFO", "WIFI"), board.calls)
            board.checkCleared()
        }
        for (board in listOf(t, Board('T', "STAGED"), Board('R', "ARMED"))) {
            val pw = password(16)
            val p = Pairing()
            fails(p) { p.wifi(board, 'T', pw) }
            assertTrue(pw.all { it.code == 0 })
            assertFalse(p.mayHaveWritten)
            assertFalse("WIFI" in board.calls)
        }
        val bad = listOf(password(15), password(64), CharArray(16) { '0' }) +
            listOf(' ', '\n', '_', 'ą').map { c -> password(16).apply { this[0] = c } }
        for (pw in bad) {
            val p = Pairing()
            fails(p) { p.wifi(r, 'R', pw) }
            assertTrue(pw.all { it.code == 0 })
        }
        assertTrue(r.calls.isEmpty())
    }

    @Test fun wifiRequiresExactSavedAndDoesNotRetry() {
        val board = Board('T', "ARMED")
        board.reply = { line -> if (board.calls.last() == "WIFI") ascii("LL1 SAVED 0000000000000000\n") else line }
        val p = Pairing()
        val pw = password(16)
        fails(p) { p.wifi(board, 'T', pw) }
        assertTrue(pw.all { it.code == 0 })
        fails(p) { p.wifi(board, 'T', password(16)) }
        assertTrue(p.mayHaveWritten)
        assertEquals(listOf("INFO", "WIFI"), board.calls)
        board.checkCleared()
    }

    /** In-memory LL1 peer, independent frame parsing, never stringify a request or proof. */
    private class Board(var role: Char, var state: String = "NEW") : ServicePort {
        val calls = mutableListOf<String>()
        val nonces = mutableListOf<ByteArray>()
        val key = ByteArray(32) { it.toByte() }
        var fragment = 128
        var reply: (ByteArray) -> ByteArray = { it }
        var beforeRead: () -> Unit = {}
        private val buffers = mutableListOf<ByteArray>()
        private var pending = byteArrayOf()
        private var position = 0

        fun checkCleared() = assertTrue(buffers.all { array -> array.all { it.toInt() == 0 } })

        fun proof(nonce: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            val raw = mac.doFinal(nonce)
            return ByteArray(64) { i ->
                val shift = if (i % 2 == 0) 4 else 0
                ((raw[i / 2].toInt() ushr shift) and 15).digitToChar(16).lowercaseChar().code.toByte()
            }
        }

        override fun write(data: ByteArray) {
            buffers.add(data)
            assertEquals(position, pending.size)
            assertTrue(data.size <= 127 && data.last().toInt() == 10)
            val verb = listOf("INFO", "STAGE", "ARM", "WIFI").single { name ->
                val prefix = ascii("LL1 $name ")
                prefix.indices.all { data[it] == prefix[it] }
            }
            calls.add(verb)
            val args = 5 + verb.length + 16
            val nonce = data.copyOfRange(args - 16, args)
            assertTrue(nonce.all { hexDigit(it) } && nonce.any { it.toInt() != 48 })
            if (verb != "INFO") assertTrue(nonce.contentEquals(nonces.last()))
            val response = when (verb) {
                "INFO" -> {
                    assertEquals(args + 1, data.size)
                    nonces.add(nonce)
                    val body = if (state == "NEW") ascii(" N NEW -") else ascii(" $role $state ") + proof(nonce)
                    ascii("LL1 INFO ") + nonce + body
                }
                "STAGE" -> {
                    assertEquals("NEW", state)
                    assertEquals(args + 68, data.size)
                    assertTrue(ascii(" $role ").indices.all { data[args + it] == ascii(" $role ")[it] })
                    fun digit(i: Int): Int {
                        val byte = data[args + 3 + i]
                        assertTrue(hexDigit(byte))
                        return byte.toInt().toChar().digitToInt(16)
                    }
                    for (i in key.indices) key[i] = (16 * digit(2 * i) + digit(2 * i + 1)).toByte()
                    assertTrue(key.any { it != key[0] })
                    state = "STAGED"
                    ascii("LL1 STAGED ") + nonce
                }
                "ARM" -> {
                    assertEquals(args + 1, data.size)
                    assertEquals("STAGED", state)
                    state = "ARMED"
                    ascii("LL1 ARMED ") + nonce
                }
                else -> {
                    assertEquals("ARMED", state)
                    assertTrue(data[args].toInt() == 32)
                    val pw = password(data.size - args - 2)
                    assertTrue(pw.size in 16..63 && pw.indices.all { data[args + 1 + it].toInt() == pw[it].code })
                    ascii("LL1 SAVED ") + nonce
                }
            }
            pending = reply(response + 10.toByte())
            position = 0
        }

        override fun read(timeoutMs: Int): ByteArray? {
            assertTrue(timeoutMs in 1..200)
            beforeRead()
            if (position == pending.size) return null
            val end = minOf(position + fragment, pending.size)
            return pending.copyOfRange(position, end).also { position = end; buffers.add(it) }
        }
    }

    private companion object {
        fun password(size: Int) = CharArray(size) { "Az09"[it % 4] }
        fun ascii(value: String) = value.toByteArray(Charsets.US_ASCII)
        fun hexDigit(b: Byte) = b.toInt().toChar() in "0123456789abcdef"
    }
}
