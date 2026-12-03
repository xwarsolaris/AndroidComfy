package com.androidcomfy.server

import java.net.Inet4Address
import java.net.NetworkInterface

data class NetworkEndpoint(
    val label: String,
    val ip: String,
    val url: String,
    val isTailscale: Boolean,
)

fun classifyIpv4(ip: String, interfaceName: String, port: Int): NetworkEndpoint? {
    val parts = ip.trim().split('.')
    if (parts.size != 4) return null
    val octets = parts.map { it.toIntOrNull() ?: return null }
    if (octets.any { it !in 0..255 }) return null

    val o0 = octets[0]
    val o1 = octets[1]
    if (o0 == 127) return null // loopback
    if (o0 == 169 && o1 == 254) return null // link-local

    val isTailscale = o0 == 100 && o1 in 64..127
    val isPrivateLan = o0 == 10 || (o0 == 172 && o1 in 16..31) || (o0 == 192 && o1 == 168)

    val label = when {
        isTailscale -> "Tailscale"
        isPrivateLan -> "LAN ($interfaceName)"
        else -> "IP ($interfaceName)"
    }
    return NetworkEndpoint(
        label = label,
        ip = ip.trim(),
        url = "http://${ip.trim()}:$port",
        isTailscale = isTailscale,
    )
}

fun discoverServerEndpoints(port: Int): List<NetworkEndpoint> {
    val results = mutableListOf<NetworkEndpoint>()
    runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val host = addr.hostAddress ?: continue
                    classifyIpv4(host, iface.name, port)?.let { results += it }
                }
            }
        }
    }
    return results
        .distinctBy { it.ip }
        .sortedWith(compareBy<NetworkEndpoint>({ it.isTailscale }, { it.label }, { it.ip }))
}
