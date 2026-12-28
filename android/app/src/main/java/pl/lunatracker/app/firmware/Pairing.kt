package pl.lunatracker.app.firmware

import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** One supervised flow, not one USB attachment. Never save or restore this object.
 * Calls block; close() can also be called from the UI while the worker is in USB I/O. */
internal class Pairing(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) : AutoCloseable {
    enum class Step { STAGE_T, STAGE_R, ARM_R, ARM_T, VERIFY_R, DONE, CLOSED }
    class Failure : IOException("Luna RadioLink operation not confirmed. Stop and check the boards.")

    private val started = nowMs()
    private val wallStart = System.currentTimeMillis()
    private var current = Step.STAGE_T
    private var busy = false
    private val key = ByteArray(32)
    private val challenges = mutableSetOf<Long>()
    private var trackerState: String? = null
    private var trackerProof: ByteArray? = null
    private val expiry = timer.schedule({ close() }, LIFETIME_MS, TimeUnit.MILLISECONDS)

    val remainingMs: Long get() = synchronized(this) {
        // Android's nanoTime can stop in deep sleep. A clock rollback also ends the session.
        val elapsed = nowMs() - started
        val wall = System.currentTimeMillis() - wallStart
        if (current == Step.DONE || current == Step.CLOSED) return 0L
        if (elapsed !in 0 until LIFETIME_MS || wall !in 0 until LIFETIME_MS) {
            close()
            return 0L
        }
        LIFETIME_MS - maxOf(elapsed, wall)
    }

    val step: Step get() = synchronized(this) {
        if (current != Step.DONE && remainingMs == 0L) Step.CLOSED else current
    }

    /** Sticky even on a failed or partial write, detach, cancellation or expiry. */
    @Volatile var mayHaveWritten = false
        private set

    /** Call only after confirming the physical role. LL1 cannot distinguish two NEW boards. */
    fun stage(port: ServicePort, role: Char) {
        val first = role == 'T'
        action(port, role, if (first) Step.STAGE_T else Step.STAGE_R, if (first) Step.STAGE_R else Step.ARM_R) {
            challenge { nonce ->
                info(nonce, 'N')
                val request = synchronized(this@Pairing) {
                    guard()
                    if (first) {
                        do { random.nextBytes(key) } while (key.all { it == key[0] })
                    }
                    stageRequest(nonce, role, key)
                }
                change(request, nonce, "STAGED")
            }
            challenge { checkBoard(it, role, "STAGED", allowBoot = false) }
        }
    }

    /** Receiver first. Never authorize an ARM from a previous attachment's INFO. */
    fun arm(port: ServicePort, role: Char) {
        val receiver = role == 'R'
        action(port, role, if (receiver) Step.ARM_R else Step.ARM_T, if (receiver) Step.ARM_T else Step.DONE) {
            challenge { nonce ->
                checkBoard(nonce, role, "STAGED", allowBoot = true)
                change(armRequest(nonce), nonce, "ARMED")
            }
            challenge { checkBoard(it, role, "ARMED", allowBoot = false) }
        }
    }

    private fun PairWire.checkBoard(nonce: ByteArray, role: Char, expected: String, allowBoot: Boolean) {
        info(nonce, role, allowBoot) { state, proof ->
            check(state == expected)
            val expectedProof = synchronized(this@Pairing) {
                guard()
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(key, "HmacSHA256"))
                mac.doFinal(nonce)
            }
            try {
                check(MessageDigest.isEqual(expectedProof, proof))
            } finally {
                expectedProof.fill(0)
            }
        }
    }

    /** Standalone INFO-only check. Only the second successful call confirms a match. */
    fun verify(port: ServicePort, role: Char): String {
        val first = role == 'T'
        return action(port, role, if (first) Step.STAGE_T else Step.VERIFY_R, if (first) Step.VERIFY_R else Step.DONE) {
            challenge(reuse = !first) { nonce ->
                info(nonce, role) { state, proof ->
                    synchronized(this@Pairing) {
                        guard()
                        if (first) {
                            trackerState = state
                            trackerProof = proof.copyOf()
                        } else {
                            check(state == trackerState && MessageDigest.isEqual(trackerProof, proof))
                        }
                    }
                }
            }
        }
    }

    /** Separate, one-board flow. The UI confirms the password twice and transfers ownership here. */
    fun wifi(port: ServicePort, role: Char, password: CharArray) {
        try {
            action(port, role, Step.STAGE_T, Step.DONE) {
                check(validPassword(password))
                challenge { nonce ->
                    val request = wifiRequest(nonce, password)
                    password.fill('\u0000')
                    try {
                        check(info(nonce, role) == "ARMED")
                        change(request, nonce, "SAVED")
                    } finally {
                        request.fill(0)
                    }
                }
            }
        } finally {
            password.fill('\u0000')
        }
    }

    private fun <T> challenge(reuse: Boolean = false, block: (ByteArray) -> T): T {
        val n = synchronized(this) {
            guard()
            if (reuse) challenges.single() else {
                var value: Long
                do { value = random.nextLong() } while (value == 0L || !challenges.add(value))
                value
            }
        }
        val ascii = PairWire.nonce(n)
        return try { block(ascii) } finally { ascii.fill(0) }
    }

    @Synchronized private fun guard(changing: Boolean = false) {
        check(step != Step.CLOSED && current != Step.DONE && !Thread.currentThread().isInterrupted)
        if (changing) mayHaveWritten = true
    }

    private fun <T> action(
        port: ServicePort, role: Char, expected: Step, next: Step, block: PairWire.() -> T,
    ): T {
        var advanced = false
        try {
            synchronized(this) {
                guard()
                check(!busy && current == expected && (role == 'T' || role == 'R'))
                busy = true
            }
            val result = PairWire(port, nowMs, ::guard).block()
            synchronized(this) {
                guard()
                if (next == Step.DONE) clear()
                current = next
                busy = false
                advanced = true
            }
            return result
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            // Even the message/cause of a driver exception may contain a command or echo.
            throw Failure()
        } finally {
            if (!advanced) close()
        }
    }

    @Synchronized override fun close() {
        current = Step.CLOSED
        clear()
    }

    private fun clear() {
        key.fill(0)
        trackerProof?.fill(0)
        trackerProof = null
        trackerState = null
        challenges.clear()
        expiry.cancel(false)
    }

    companion object {
        private const val LIFETIME_MS = 600_000L
        private val random = SecureRandom()
        private val timer = ScheduledThreadPoolExecutor(1) { Thread(it, "Pairing expiry").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }

        fun validPassword(password: CharArray): Boolean = password.size in 16..63 &&
            password.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } && password.any { it != password[0] }
    }
}
