package wifip2p.ui.app.usb

import wifip2p.ui.app.transfer.ConnectCode
import wifip2p.ui.app.transfer.DirectLocalEndpoints
import wifip2p.ui.app.transfer.LaneEndpoint
import wifip2p.ui.app.transfer.LaneKind
import wifip2p.ui.app.transfer.LocalEndpoints
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket

/** A network interface of this phone, reduced to what the USB check needs (so the logic can be tested without a phone). */
data class NetIface(
    val name: String,
    val isUp: Boolean,
    val isLoopback: Boolean,
    /** IPv4 addresses with their prefix length, e.g. "192.168.42.129" to 24. */
    val addresses: List<Pair<String, Int>>
)

/**
 * USB TETHERING turns the cable between two phones into a normal network (RNDIS or NCM): one phone ("gadget") owns
 * the cable's network (usually 192.168.42.129), the other ("host") gets an address from it. To the transfer engine
 * that is just one more address at which the other phone can be reached, and it is much faster than Wi-Fi.
 *
 * Android does not tell apps "this is the USB network", so it is recognised by the interface name.
 */
object UsbNet {

    /**
     * Everything that is certainly NOT a cable: loopback, Wi-Fi (client, hotspot, Wi-Fi Direct, Aware), mobile data,
     * VPNs and tunnels, Bluetooth tethering. Interface names of USB networks differ between makers and Android versions
     * (rndis0, usb0, ncm0, eth0, enx..., ethernet0 ...), so a cable is recognised by being none of the above.
     */
    private val NOT_A_CABLE = Regex(
        "^(lo|wlan\\d+|ap\\d*|swlan\\d*|softap\\d*|wifi.*|p2p.*|nan\\d*|aware.*|wigig.*|rmnet.*|r_rmnet.*|ccmni.*|" +
                "seth.*|v4-.*|clat.*|dummy.*|tun.*|tap.*|ppp.*|ipsec.*|ip6tnl.*|ip_vti.*|ip6_vti.*|sit\\d*|ifb.*|bt-pan.*|bnep.*|" +
                "rev_rmnet.*|docker.*|veth.*|br\\d*|sipa.*|wwan.*|ccinet.*|pdp.*|qmi.*|epdg.*|ims.*|mobile.*|cellular.*)$",
        RegexOption.IGNORE_CASE
    )

    fun isUsbName(name: String): Boolean = name.isNotBlank() && !NOT_A_CABLE.matches(name)

    /** The names Android and the kernel really use for a USB network. Any other name that is not excluded is only "maybe". */
    private val STRONG = Regex("^(rndis|usb|ncm|eth|enx|ethernet)[0-9a-z_]*$", RegexOption.IGNORE_CASE)

    fun isStrongUsbName(name: String): Boolean = isUsbName(name) && STRONG.matches(name)

    /** The interfaces that look like a USB network that is up and has a local address. */
    fun usbInterfaces(all: List<NetIface>): List<NetIface> = all.filter { iface ->
        iface.isUp && !iface.isLoopback && isUsbName(iface.name) &&
                iface.addresses.any { ConnectCode.isPrivateIpv4(it.first) }
    }

    /** Where the other phone may dial lanes to reach this one over the cable. */
    fun endpoints(port: Int, all: List<NetIface>): List<LaneEndpoint> =
        usbInterfaces(all)
            .flatMap { it.addresses }
            .map { it.first }
            .filter { ConnectCode.isPrivateIpv4(it) }
            .distinct()
            .map { LaneEndpoint(it, port, LaneKind.USB) }

    /** True when [host] lies in the same network as one of the cable's addresses. */
    fun isOnCable(host: String, all: List<NetIface>): Boolean =
        usbInterfaces(all).any { iface -> iface.addresses.any { (ip, prefix) -> sameNetwork(ip, host, prefix) } }

    fun sameNetwork(a: String, b: String, prefix: Int): Boolean {
        val x = toInt(a) ?: return false
        val y = toInt(b) ?: return false
        if (prefix <= 0) return false
        val mask = if (prefix >= 32) -1 else (-1 shl (32 - prefix))
        return (x and mask) == (y and mask)
    }

    private fun toInt(ip: String): Int? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        var v = 0
        for (p in parts) {
            val n = p.toIntOrNull() ?: return null
            if (n !in 0..255) return null
            v = (v shl 8) or n
        }
        return v
    }

    /** Reads the interfaces of this phone now. Cheap enough to call for every big file. */
    fun scan(): List<NetIface> = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().map { ni ->
            NetIface(
                name = ni.name,
                isUp = try { ni.isUp } catch (_: Exception) { false },
                isLoopback = try { ni.isLoopback } catch (_: Exception) { false },
                addresses = ni.interfaceAddresses.mapNotNull { ia ->
                    val a = ia.address
                    if (a is Inet4Address) a.hostAddress?.let { it to ia.networkPrefixLength.toInt() } else null
                }
            )
        }
    } catch (_: Exception) {
        emptyList()
    }
}

/** The addresses of the main link plus the cable's address(es), looked up when a big file starts, so a cable plugged in mid-session counts. */
class UsbLocalEndpoints(private val scan: () -> List<NetIface> = UsbNet::scan) : LocalEndpoints {
    override fun endpoints(main: Socket, port: Int): List<LaneEndpoint> {
        val direct = DirectLocalEndpoints.endpoints(main, port)
        val cable = UsbNet.endpoints(port, scan()).filter { usb -> direct.none { it.host == usb.host } }
        return direct + cable
    }
}
