package pl.lunatracker.app.firmware

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OtaTransportTest {
    @Test fun onlyLocalClientAddressesOnTheBoardSubnet() {
        fun ipv4(a: Int, b: Int, c: Int, d: Int) =
            InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte()))
        assertTrue(isOtaHost(ipv4(192, 168, 4, 2), 24))
        assertTrue(isOtaHost(ipv4(192, 168, 4, 254), 24))
        for (host in listOf(0, 1, 255)) assertFalse(isOtaHost(ipv4(192, 168, 4, host), 24))
        assertFalse(isOtaHost(ipv4(192, 168, 4, 2), 16))
        assertFalse(isOtaHost(ipv4(192, 168, 4, 2), 32))
        assertFalse(isOtaHost(ipv4(192, 168, 5, 2), 24))
        assertFalse(isOtaHost(ipv4(10, 168, 4, 2), 24))
        assertFalse(isOtaHost(InetAddress.getByAddress(ByteArray(16)), 24))
    }

    @Test fun requiresSpecificOnLinkRouteNotDefaultOrGateway() {
        val unspecified = InetAddress.getByAddress(ByteArray(4))
        val gateway = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 4, 2))
        assertTrue(isDirectRoute(24, unspecified))
        assertTrue(isDirectRoute(32, null))
        assertFalse(isDirectRoute(0, unspecified))
        assertFalse(isDirectRoute(24, gateway))
        assertFalse(isDirectRoute(32, gateway))
    }

    private class BlockedWrite : OutputStream() {
        val started = CountDownLatch(1)
        val closed = CountDownLatch(1)
        override fun write(b: Int) {
            started.countDown()
            assertTrue(closed.await(5, TimeUnit.SECONDS))
        }
        override fun close() { closed.countDown() }
    }

    @Test fun deadlineClosesResourceEvenWhenAWriteIsBlocked() {
        val stream = BlockedWrite()
        assertThrows(TimeoutCancellationException::class.java) {
            runBlocking(Dispatchers.IO) { stream.useWithDeadline(200) { it.write(1) } }
        }
        assertTrue(stream.started.count == 0L && stream.closed.count == 0L)
    }

    @Test fun userCancellationAndNormalExitBothCloseTheResource() = runBlocking {
        val stream = BlockedWrite()
        val job = launch(Dispatchers.IO) { stream.useWithDeadline(60_000) { it.write(1) } }
        assertTrue(stream.started.await(5, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(stream.closed.count == 0L)
        val output = object : ByteArrayOutputStream() {
            var closed = false
            override fun close() { closed = true }
        }
        output.useWithDeadline(5_000) { it.write(1) }
        assertTrue(output.closed)
    }
}
