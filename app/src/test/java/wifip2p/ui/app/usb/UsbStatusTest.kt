package wifip2p.ui.app.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbStatusTest {

    private fun iface(name: String, ip: String, up: Boolean = true) = NetIface(name, up, false, listOf(ip to 24))

    @Test
    fun nothingPluggedInMeansNone() {
        assertEquals(UsbState.NONE, UsbStatus.decide(UsbSignals()))
    }

    @Test
    fun aCableWithoutTetheringIsJustACable() {
        assertEquals(UsbState.CABLE, UsbStatus.decide(UsbSignals(usbConnected = true)))
        assertEquals(UsbState.CABLE, UsbStatus.decide(UsbSignals(pluggedUsb = true)))
    }

    @Test
    fun anotherPhoneAttachedAsUsbDeviceIsRecognisedEvenWithoutAnyBroadcast() {
        assertEquals(UsbState.HOST_PEER, UsbStatus.decide(UsbSignals(hostDevices = 1)))
    }

    @Test
    fun tetheringOnWithoutAnAddressIsWaiting() {
        assertEquals(UsbState.TETHER_ON, UsbStatus.decide(UsbSignals(usbConnected = true, tetherFunction = true)))
    }

    @Test
    fun anAddressOnTheCableMakesItANetwork() {
        val s = UsbSignals(usbConnected = true, tetherFunction = true, interfaces = listOf(iface("rndis0", "192.168.42.129")))
        assertEquals(UsbState.NETWORK, UsbStatus.decide(s))
    }

    @Test
    fun theNetworkWinsOverEverythingElse() {
        val s = UsbSignals(hostDevices = 2, pluggedUsb = true, interfaces = listOf(iface("eth0", "192.168.42.50")))
        assertEquals(UsbState.NETWORK, UsbStatus.decide(s))
    }

    @Test
    fun anInterfaceThatIsDownOrWithoutAddressIsNotANetwork() {
        assertEquals(UsbState.CABLE, UsbStatus.decide(UsbSignals(usbConnected = true, interfaces = listOf(iface("rndis0", "192.168.42.129", up = false)))))
        assertEquals(UsbState.CABLE, UsbStatus.decide(UsbSignals(usbConnected = true, interfaces = listOf(NetIface("usb0", true, false, emptyList())))))
    }

    @Test
    fun wifiAndMobileDataAreNeverTakenForACable() {
        val s = UsbSignals(interfaces = listOf(iface("wlan0", "192.168.1.5"), iface("rmnet_data0", "10.1.1.1"), iface("ap0", "192.168.43.1"), iface("p2p-wlan0-0", "192.168.49.1")))
        assertEquals(UsbState.NONE, UsbStatus.decide(s))
    }

    @Test
    fun unusualCableInterfaceNamesAreStillFound() {
        // makers name the USB network differently: anything that is not Wi-Fi, mobile data or a tunnel counts
        for (name in listOf("rndis0", "usb0", "ncm0", "eth0", "eth1", "enx0a1b2c3d4e5f", "ethernet0", "usb_rndis0", "rndis_ncm0")) {
            assertTrue(name, UsbNet.isUsbName(name))
            assertEquals(name, UsbState.NETWORK, UsbStatus.decide(UsbSignals(interfaces = listOf(iface(name, "192.168.42.129")))))
        }
    }

    @Test
    fun anOddlyNamedInterfaceCountsOnlyWhenSomethingIsPluggedIn() {
        // some phones call their mobile data interface something Ethernet-like and give it a private address
        val odd = listOf(iface("sipa_eth0", "10.20.30.40"))
        assertEquals("sipa_ is excluded outright", UsbState.NONE, UsbStatus.decide(UsbSignals(interfaces = odd)))
        val unknown = listOf(iface("netdev7", "192.168.42.129"))
        assertEquals("no cable signal: not trusted", UsbState.NONE, UsbStatus.decide(UsbSignals(interfaces = unknown)))
        assertEquals("with a cable signal: a network", UsbState.NETWORK, UsbStatus.decide(UsbSignals(usbConnected = true, interfaces = unknown)))
        assertEquals(UsbState.NETWORK, UsbStatus.decide(UsbSignals(hostDevices = 1, interfaces = unknown)))
    }

    @Test
    fun strongNamesNeedNoOtherSignal() {
        for (name in listOf("rndis0", "usb0", "ncm0", "eth0", "enx0a1b2c3d4e5f", "ethernet0")) {
            assertTrue(name, UsbNet.isStrongUsbName(name))
            assertEquals(name, UsbState.NETWORK, UsbStatus.decide(UsbSignals(interfaces = listOf(iface(name, "192.168.42.129")))))
        }
        assertFalse(UsbNet.isStrongUsbName("netdev7"))
        assertFalse(UsbNet.isStrongUsbName("wlan0"))
    }

    @Test
    fun mobileDataNamesOfMoreMakersAreExcluded() {
        for (name in listOf("sipa_eth0", "sipa_usb0", "wwan0", "ccinet0", "pdp0", "qmi0", "epdg0", "ims0", "mobile0")) {
            assertFalse(name, UsbNet.isUsbName(name))
        }
    }

    @Test
    fun tunnelsBluetoothAndVirtualInterfacesAreNotCables() {
        for (name in listOf("bt-pan", "bnep0", "ip6tnl0", "sit0", "tun0", "ppp0", "dummy0", "ifb0", "v4-wlan0", "clat4", "docker0", "veth12", "br0", "lo", "wlan1", "swlan0", "ap0", "p2p-wlan0-0", "nan0", "wifi-aware0")) {
            assertFalse(name, UsbNet.isUsbName(name))
        }
        assertFalse(UsbNet.isUsbName(""))
    }
}
