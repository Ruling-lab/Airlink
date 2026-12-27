package com.airlink.cast.util

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {
    data class InterfaceIp(val interfaceName: String, val ipAddress: String, val label: String)

    fun getLocalIpv4Addresses(): List<InterfaceIp> {
        val results = mutableListOf<InterfaceIp>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                val name = ni.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") ||
                    name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("dummy")
                ) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val label = when {
                            name.startsWith("ap") || name.startsWith("swlan") || name.contains("softap") -> "热点 ($name)"
                            name.startsWith("wlan") -> "Wi-Fi ($name)"
                            name.startsWith("eth") || name.startsWith("rndis") || name.startsWith("usb") -> "有线/USB ($name)"
                            else -> name
                        }
                        results.add(InterfaceIp(name, ip, label))
                    }
                }
            }
        } catch (_: Exception) {}
        return results.sortedWith(
            compareBy<InterfaceIp> {
                when {
                    it.interfaceName.startsWith("wlan") -> 0
                    it.interfaceName.startsWith("ap") || it.interfaceName.startsWith("swlan") -> 1
                    else -> 2
                }
            }.thenBy { it.ipAddress }
        )
    }
}
