package com.dirhttp.app.util

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

object NetworkUtils {

    /**
     * Finds a LAN IPv4 address that another device can use. Wi-Fi/Ethernet interfaces are
     * preferred over mobile data interfaces; loopback is only used when nothing else exists.
     */
    fun primaryIpv4Address(): String {
        val candidates = mutableListOf<Pair<Int, String>>()
        try {
            for (networkInterface in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                val interfaceName = networkInterface.name.lowercase()
                if (interfaceName.startsWith("rmnet") ||
                    interfaceName.startsWith("dummy") ||
                    interfaceName.startsWith("tun")
                ) {
                    continue
                }
                val nameScore = when {
                    interfaceName.startsWith("wlan") -> 0
                    interfaceName.startsWith("eth") -> 1
                    else -> 3
                }
                for (address in Collections.list(networkInterface.inetAddresses)) {
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        val score = nameScore + if (address.isSiteLocalAddress) 0 else 2
                        candidates.add(score to address.hostAddress.orEmpty())
                    }
                }
            }
        } catch (_: Exception) {
            // Fall through to loopback.
        }
        return candidates.filter { it.second.isNotBlank() }
            .minByOrNull { it.first }
            ?.second
            ?: "127.0.0.1"
    }

    fun baseUrl(port: Int): String = "http://${primaryIpv4Address()}:$port"

    fun localBaseUrl(port: Int): String = "http://127.0.0.1:$port"
}
