package com.clipdown.app.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 本地局域网网络工具。
 * 优先从系统 ConnectivityManager 的 Wi-Fi / 以太网链路读取 IPv4 地址；
 * 回落遍历网络接口时显式排除 VPN（tun/tap/wg/ppp）、蜂窝（rmnet/ccmni）及 Wi-Fi Direct（p2p），
 * 供电脑端 Edge / Chrome 插件直连配对。
 */
object NetworkUtil {

    private val EXCLUDED_PREFIXES = listOf(
        "tun", "tap", "wg", "ppp", "rmnet", "ccmni", "p2p", "dummy", "lo",
        "v4-", "sit", "ip6tnl", "clat", "r_rmnet"
    )

    private val PREFERRED_LAN_PREFIXES = listOf("wlan", "swlan", "ap", "eth")

    fun getLocalIpAddress(context: Context? = null): String? {
        if (context != null) {
            getActiveWifiOrEthernetIpv4(context)?.let { return it }
        }
        return getIpv4FromNetworkInterfaces()
    }

    private fun getActiveWifiOrEthernetIpv4(context: Context): String? {
        return runCatching {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val active = cm.activeNetwork ?: return null
            val caps = cm.getNetworkCapabilities(active) ?: return null
            val isLanTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (!isLanTransport || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
            val linkProps = cm.getLinkProperties(active) ?: return null
            for (linkAddr in linkProps.linkAddresses) {
                val addr = linkAddr.address
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val ip = addr.hostAddress ?: continue
                    if (isPrivateIpv4(ip)) return ip
                }
            }
            null
        }.getOrNull()
    }

    private fun getIpv4FromNetworkInterfaces(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var candidate: String? = null
            for (intf in interfaces) {
                if (intf.isLoopback || !intf.isUp || intf.isPointToPoint || intf.isVirtual) continue
                val name = intf.name.lowercase()
                if (isExcludedInterface(name)) continue
                val isWifiOrHotspot = isPreferredLanInterface(name)
                val addrs = intf.inetAddresses
                for (addr in addrs) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (isPrivateIpv4(ip)) {
                            if (isWifiOrHotspot) return ip
                            if (candidate == null) candidate = ip
                        }
                    }
                }
            }
            candidate
        }.getOrNull()
    }

    internal fun isExcludedInterface(name: String): Boolean {
        val lower = name.lowercase()
        return EXCLUDED_PREFIXES.any { lower.startsWith(it) } ||
            lower.contains("p2p") ||
            lower.contains("tun") ||
            lower.contains("tap")
    }

    internal fun isPreferredLanInterface(name: String): Boolean {
        val lower = name.lowercase()
        return !isExcludedInterface(lower) && PREFERRED_LAN_PREFIXES.any { lower.startsWith(it) }
    }

    internal fun isPrivateIpv4(ip: String): Boolean {
        return ip.startsWith("192.168.") || ip.startsWith("10.") || isPrivate172(ip)
    }

    private fun isPrivate172(ip: String): Boolean {
        if (!ip.startsWith("172.")) return false
        val parts = ip.split('.')
        if (parts.size < 2) return false
        val second = parts[1].toIntOrNull() ?: return false
        return second in 16..31
    }
}
