package wifip2p.ui.app.lan

import android.content.Context
import android.net.ConnectivityManager
import java.net.Inet4Address
import wifip2p.ui.app.usb.NetIface
import wifip2p.ui.app.usb.UsbNet

/**
 * The Android side of the same-network mode.
 *
 * Interfaces are read in two ways and merged, because neither is complete on every Android version: the system's own
 * list of networks (always allowed, knows the real prefix length, but has no entry for the hotspot THIS phone offers)
 * and the plain Java interface list (has the hotspot, but newer Android versions hide parts of it).
 */
object LanNetwork {

    @Volatile
    private var bound = false

    fun scan(context: Context): List<NetIface> {
        val system = try {
            systemInterfaces(context)
        } catch (_: Exception) {
            emptyList()
        }
        // the system list goes first, so its (real) prefix lengths win
        return (system + UsbNet.scan()).groupBy { it.name }.map { (name, list) ->
            NetIface(
                name = name,
                isUp = list.any { it.isUp },
                isLoopback = list.all { it.isLoopback },
                addresses = list.flatMap { it.addresses }.distinctBy { it.first }
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun systemInterfaces(context: Context): List<NetIface> {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        return manager.allNetworks.mapNotNull { network ->
            val props = manager.getLinkProperties(network) ?: return@mapNotNull null
            val name = props.interfaceName ?: return@mapNotNull null
            val addresses = props.linkAddresses.mapNotNull { link ->
                val a = link.address
                if (a is Inet4Address) a.hostAddress?.let { it to link.prefixLength } else null
            }
            NetIface(name, true, false, addresses)
        }
    }

    /**
     * Sends this app's traffic through the network that holds [targetIp]. Needed because Android may prefer mobile data
     * when the hotspot or router has no internet, and a connection to 192.168.x.x would then never leave. Only this
     * app is affected. Returns false when no such network is known (the phone that IS the hotspot has none, and needs
     * nothing).
     */
    @Suppress("DEPRECATION")
    fun bindTo(context: Context, targetIp: String): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        for (network in manager.allNetworks) {
            val props = manager.getLinkProperties(network) ?: continue
            val onIt = props.linkAddresses.any { link ->
                val a = link.address
                a is Inet4Address && a.hostAddress?.let {
                    UsbNet.sameNetwork(it, targetIp, if (link.prefixLength in 8..30) link.prefixLength else 24)
                } == true
            }
            if (onIt) {
                try {
                    if (manager.bindProcessToNetwork(network)) {
                        bound = true
                        return true
                    }
                } catch (_: Exception) {
                    // not allowed on this network: the default route is tried
                }
            }
        }
        return false
    }

    /** Puts this app's traffic back on the default network. Does nothing if this mode never bound it. */
    fun unbind(context: Context) {
        if (!bound) {
            return
        }
        bound = false
        try {
            context.getSystemService(ConnectivityManager::class.java)?.bindProcessToNetwork(null)
        } catch (_: Exception) {
        }
    }
}
