package moe.kiwi.thinkos.localsend

import java.net.Inet4Address
import java.net.NetworkInterface

internal object LocalSendNetwork {
    /** The Wi-Fi or Ethernet address a phone on the same network can reach. Wi-Fi Direct and mobile data are not it. */
    fun find(): Pair<NetworkInterface, Inet4Address>? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && it.supportsMulticast() && (it.name.startsWith("wlan") || it.name.startsWith("eth")) }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            .firstNotNullOfOrNull { nif ->
                nif.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress }?.let { nif to it }
            }
    } catch (_: Exception) { null }
}
