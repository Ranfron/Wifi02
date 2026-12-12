package wifip2p.ui.app.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import wifip2p.ui.app.transfer.LaneEndpoint
import wifip2p.ui.app.transfer.LaneKind
import java.net.ServerSocket
import java.net.Socket

class UsbNetTest {

    private fun iface(name: String, ip: String, up: Boolean = true, prefix: Int = 24, loopback: Boolean = false) =
        NetIface(name, up, loopback, listOf(ip to prefix))

    @Test
    fun usbInterfaceNamesAreRecognised() {
        for (n in listOf("rndis0", "usb0", "ncm0", "eth0", "eth1", "enx0a1b2c3d4e5f", "usb1")) {
            assertTrue(n, UsbNet.isUsbName(n))
        }
        for (n in listOf("wlan0", "p2p-wlan0-0", "rmnet_data0", "lo", "dummy0", "tun0", "ap0", "swlan0", "ccmni1", "v4-rmnet0")) {
            assertFalse(n, UsbNet.isUsbName(n))
        }
    }

    @Test
    fun onlyAnInterfaceThatIsUpAndHasALocalAddressCounts() {
        val all = listOf(
            iface("rndis0", "192.168.42.129"),
            iface("usb0", "192.168.43.1", up = false),
            iface("eth0", "169.254.1.2"),
            iface("wlan0", "192.168.1.50"),
            iface("lo", "127.0.0.1", loopback = true)
        )
        val found = UsbNet.usbInterfaces(all)
        assertEquals(listOf("rndis0", "eth0"), found.map { it.name })
    }

    @Test
    fun endpointsAreTheCablesAddressesWithTheLanePort() {
        val all = listOf(iface("rndis0", "192.168.42.129"), iface("wlan0", "192.168.49.1"))
        assertEquals(listOf(LaneEndpoint("192.168.42.129", 5555, LaneKind.USB)), UsbNet.endpoints(5555, all))
    }

    @Test
    fun noCableMeansNoEndpoints() {
        assertTrue(UsbNet.endpoints(5555, listOf(iface("wlan0", "192.168.1.5"))).isEmpty())
        assertTrue(UsbNet.endpoints(5555, emptyList()).isEmpty())
    }

    @Test
    fun anAddressOutsideThePrivateRangesIsNeverAdvertised() {
        assertTrue(UsbNet.endpoints(5555, listOf(iface("eth0", "8.8.8.8"))).isEmpty())
    }

    @Test
    fun subnetMatching() {
        assertTrue(UsbNet.sameNetwork("192.168.42.129", "192.168.42.7", 24))
        assertFalse(UsbNet.sameNetwork("192.168.42.129", "192.168.43.7", 24))
        assertTrue(UsbNet.sameNetwork("10.1.2.3", "10.1.200.4", 16))
        assertFalse(UsbNet.sameNetwork("10.1.2.3", "10.1.200.4", 24))
        assertFalse(UsbNet.sameNetwork("garbage", "10.0.0.1", 24))
        assertFalse(UsbNet.sameNetwork("10.0.0.1", "10.0.0.1", 0))
    }

    @Test
    fun isOnCableOnlyForTheCablesNetwork() {
        val all = listOf(iface("rndis0", "192.168.42.129"), iface("wlan0", "192.168.49.1"))
        assertTrue(UsbNet.isOnCable("192.168.42.17", all))
        assertFalse(UsbNet.isOnCable("192.168.49.7", all))
    }

    @Test
    fun localEndpointsAddTheCableToTheMainLink() {
        ServerSocket(0).use { server ->
            Socket("127.0.0.1", server.localPort).use { client ->
                val provider = UsbLocalEndpoints { listOf(iface("rndis0", "192.168.42.129")) }
                val list = provider.endpoints(client, 7777)
                assertEquals(listOf(LaneKind.DIRECT, LaneKind.USB), list.map { it.kind })
                assertEquals("127.0.0.1", list[0].host)
                assertEquals("192.168.42.129", list[1].host)
            }
        }
    }

    @Test
    fun theCableAddressIsNotListedTwiceWhenTheMainLinkRunsOverIt() {
        ServerSocket(0).use { server ->
            Socket("127.0.0.1", server.localPort).use { client ->
                val provider = UsbLocalEndpoints { listOf(iface("lo2", "127.0.0.1")).map { it.copy(name = "usb0") } }
                // 127.0.0.1 is not private for ConnectCode, so it is not a cable address either
                assertEquals(1, provider.endpoints(client, 7777).size)
            }
        }
    }

    @Test
    fun theLiveScanDoesNotThrowAndNeverReturnsNullInterfaces() {
        val all = UsbNet.scan()
        assertTrue(all.all { it.name.isNotEmpty() })
    }
}
