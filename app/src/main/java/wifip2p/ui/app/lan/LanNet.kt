package wifip2p.ui.app.lan

import wifip2p.ui.app.usb.NetIface
import wifip2p.ui.app.usb.UsbNet

enum class LanKind { HOTSPOT, WIFI, CABLE }

/** One address of this phone on a network where the other phone may be. */
data class LanAddress(val ip: String, val prefix: Int, val iface: String, val kind: LanKind)

/**
 * Which addresses of this phone are on a network where another phone can be (a hotspot, a router, a cable), and which
 * address of the other phone lies on a network this phone is on too. Pure, so it is tested without a phone.
 */
object LanNet {

    private val HOTSPOT = Regex("^(ap|swlan|softap)\\d*$", RegexOption.IGNORE_CASE)
    private val WIFI = Regex("^wlan\\d+$", RegexOption.IGNORE_CASE)

    /** The kind of network behind an interface name; null for everything that is not one (mobile data, VPN, Wi-Fi Direct group, loopback). */
    fun kindOf(name: String): LanKind? = when {
        HOTSPOT.matches(name) -> LanKind.HOTSPOT
        WIFI.matches(name) -> LanKind.WIFI
        UsbNet.isUsbName(name) -> LanKind.CABLE
        else -> null
    }

    /** Local-network addresses a phone may host on. Link-local (169.254.x.x) means "no address was given": not usable. */
    fun isLanAddress(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val n = parts.map { it.toIntOrNull() ?: return false }
        if (n.any { it !in 0..255 }) return false
        return n[0] == 10 || (n[0] == 172 && n[1] in 16..31) || (n[0] == 192 && n[1] == 168)
    }

    /**
     * The addresses the other phone can reach this one at, best first: this phone's own hotspot, then Wi-Fi, then a
     * cable; at most [LanCode.MAX_ADDRESSES].
     */
    fun hostAddresses(all: List<NetIface>): List<LanAddress> =
        all.filter { it.isUp && !it.isLoopback }
            .flatMap { iface ->
                val kind = kindOf(iface.name) ?: return@flatMap emptyList()
                iface.addresses.filter { isLanAddress(it.first) }
                    .map { (ip, prefix) -> LanAddress(ip, normalise(prefix), iface.name, kind) }
            }
            .distinctBy { it.ip }
            .sortedBy { it.kind.ordinal }
            .take(LanCode.MAX_ADDRESSES)

    /**
     * Which of the host's [candidates] this phone can reach: the first one that lies in the same network as an
     * address of this phone. Null when there is none (the phones are not on the same network).
     */
    fun chooseTarget(candidates: List<String>, own: List<NetIface>): String? {
        val mine = own.filter { it.isUp && !it.isLoopback && kindOf(it.name) != null }
            .flatMap { iface -> iface.addresses.filter { isLanAddress(it.first) } }
        for (candidate in candidates) {
            if (!isLanAddress(candidate)) continue
            if (mine.any { (ip, prefix) -> ip != candidate && UsbNet.sameNetwork(ip, candidate, normalise(prefix)) }) {
                return candidate
            }
        }
        return null
    }

    /** An unknown prefix (0) is taken as the usual /24; /31 and /32 cannot hold two phones. */
    private fun normalise(prefix: Int): Int = if (prefix in 8..30) prefix else 24
}
