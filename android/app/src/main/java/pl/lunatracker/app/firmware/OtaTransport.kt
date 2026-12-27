package pl.lunatracker.app.firmware

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

private val board = InetSocketAddress(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 4, 1)), 41261)

internal class NoOtaWifi : IOException()

internal fun isOtaHost(address: InetAddress, prefix: Int): Boolean {
    if (address !is Inet4Address || prefix != 24) return false
    val ip = address.address
    return ip[0] == 192.toByte() && ip[1] == 168.toByte() && ip[2] == 4.toByte() &&
        (ip[3].toInt() and 0xff) in 2..254
}

// RouteInfo.hasGateway() needs API 29. A direct route has no gateway or the unspecified address.
internal fun isDirectRoute(prefix: Int, gateway: InetAddress?) =
    prefix in 24..32 && (gateway == null || gateway.isAnyLocalAddress)

@Suppress("DEPRECATION") // Check the connected state of this specific network, not the Internet default.
private fun ConnectivityManager.localAddress(network: Network): InetAddress? {
    val caps = getNetworkCapabilities(network) ?: return null
    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
        getNetworkInfo(network)?.isConnected != true) return null
    val link = getLinkProperties(network) ?: return null
    val route = link.routes.filter { it.matches(board.address) }.maxByOrNull { it.destination.prefixLength }
        ?: return null
    if (!isDirectRoute(route.destination.prefixLength, route.gateway)) return null
    return link.linkAddresses.singleOrNull { isOtaHost(it.address, it.prefixLength) }?.address
}

/** A blocked socket write has no SO_TIMEOUT. Close from a separate IO coroutine on
 * deadline, cancellation (including ViewModel teardown), or normal completion. */
internal suspend fun <T : Closeable, R> T.useWithDeadline(millis: Long, block: (T) -> R): R = withTimeout(millis) {
    val closer = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            close()
        }
    }
    try {
        ensureActive()
        val result = block(this@useWithDeadline)
        ensureActive() // A close can also unblock a stream without throwing.
        result
    } finally {
        closer.cancel()
    }
}

@Suppress("DEPRECATION") // One snapshot of existing networks per tap; a local-only AP need not be the default.
internal suspend fun transfer(
    manager: ConnectivityManager, role: RadioRole, firmware: FirmwarePackage?, expectedBuild: Int?,
): OtaResult {
    val (network, local) = manager.allNetworks.mapNotNull { network ->
        manager.localAddress(network)?.let { network to it }
    }.singleOrNull() ?: throw NoOtaWifi()

    return Socket(Proxy.NO_PROXY).useWithDeadline(if (firmware == null) 15_000L else 180_000L) { socket ->
        network.bindSocket(socket)
        socket.bind(InetSocketAddress(local, 0))
        socket.connect(board, 5_000)
        if (socket.localAddress != local || manager.localAddress(network) != local) throw NoOtaWifi()
        socket.soTimeout = 30_000
        exchange(socket.getInputStream(), socket.getOutputStream(), role, firmware, expectedBuild)
    }
}
