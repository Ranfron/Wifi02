package wifip2p.ui.app.usb

import android.content.Context
import android.net.ConnectivityManager
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import wifip2p.ui.app.transfer.LaneDialer
import wifip2p.ui.app.transfer.LaneEndpoint
import wifip2p.ui.app.transfer.LaneKind

/**
 * Opens lanes on Android. A lane to the cable must leave over the cable: after a QR join the whole app is bound to the
 * Wi-Fi network ([wifip2p.ui.app.p2p.WifiJoiner]), and a plain socket would try to reach 192.168.42.x through it.
 * Lanes on the Wi-Fi link itself need nothing special.
 */
class AndroidLaneDialer(private val context: Context) : LaneDialer {

    @Throws(IOException::class)
    override fun connect(endpoint: LaneEndpoint, timeoutMs: Int): Socket {
        val socket = Socket()
        try {
            if (endpoint.kind == LaneKind.USB) {
                bindToCable(socket, endpoint.host)
            }
            socket.connect(InetSocketAddress(endpoint.host, endpoint.port), timeoutMs)
            return socket
        } catch (t: Throwable) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
            throw if (t is IOException) t else IOException(t.message, t)
        }
    }

    @Suppress("DEPRECATION")
    private fun bindToCable(socket: Socket, host: String) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        if (manager != null) {
            // Android 15 and newer track a USB Ethernet link as a network of its own: bind the socket to it.
            for (network in manager.allNetworks) {
                val props = manager.getLinkProperties(network) ?: continue
                val name = props.interfaceName ?: continue
                if (!UsbNet.isUsbName(name)) continue
                val onIt = props.linkAddresses.any { link ->
                    val a = link.address
                    a is Inet4Address && a.hostAddress?.let { UsbNet.sameNetwork(it, host, link.prefixLength) } == true
                }
                if (onIt) {
                    try {
                        network.bindSocket(socket)
                        return
                    } catch (_: IOException) {
                        // try the next one, then the fallback
                    }
                }
            }
        }
        // The phone that provides the tethering has no Network object for the cable: the route is local, so it is
        // enough to leave from the cable's own address.
        val local = UsbNet.usbInterfaces(UsbNet.scan())
            .flatMap { it.addresses }
            .firstOrNull { (ip, prefix) -> UsbNet.sameNetwork(ip, host, prefix) }
            ?.first
        if (local != null) {
            try {
                socket.bind(InetSocketAddress(local, 0))
            } catch (_: IOException) {
            }
        }
    }
}
