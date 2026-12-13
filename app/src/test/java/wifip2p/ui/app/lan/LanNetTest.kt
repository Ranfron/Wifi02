package wifip2p.ui.app.lan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wifip2p.ui.app.usb.NetIface

class LanNetTest {

    private fun iface(name: String, ip: String, prefix: Int = 24, up: Boolean = true) =
        NetIface(name, up, false, listOf(ip to prefix))

    @Test
    fun interfaceKinds() {
        assertEquals(LanKind.HOTSPOT, LanNet.kindOf("ap0"))
        assertEquals(LanKind.HOTSPOT, LanNet.kindOf("swlan0"))
        assertEquals(LanKind.WIFI, LanNet.kindOf("wlan0"))
        assertEquals(LanKind.WIFI, LanNet.kindOf("wlan1"))
        assertEquals(LanKind.CABLE, LanNet.kindOf("rndis0"))
        assertEquals(LanKind.CABLE, LanNet.kindOf("eth0"))
        for (none in listOf("p2p-wlan0-0", "rmnet_data0", "ccmni1", "tun0", "lo", "dummy0", "v4-rmnet0")) {
            assertNull(none, LanNet.kindOf(none))
        }
    }

    @Test
    fun lanAddresses() {
        assertTrue(LanNet.isLanAddress("192.168.43.1"))
        assertTrue(LanNet.isLanAddress("10.0.0.7"))
        assertTrue(LanNet.isLanAddress("172.20.1.1"))
        assertFalse("link-local means nobody gave an address", LanNet.isLanAddress("169.254.3.4"))
        assertFalse(LanNet.isLanAddress("8.8.8.8"))
        assertFalse(LanNet.isLanAddress("127.0.0.1"))
        assertFalse(LanNet.isLanAddress("nonsense"))
    }

    @Test
    fun aHotspotPhoneAdvertisesItsOwnHotspotAddress() {
        val all = listOf(iface("ap0", "192.168.43.1"), iface("rmnet_data0", "10.45.1.2"), iface("lo", "127.0.0.1"))
        val hosted = LanNet.hostAddresses(all)
        assertEquals(listOf("192.168.43.1"), hosted.map { it.ip })
        assertEquals(LanKind.HOTSPOT, hosted[0].kind)
    }

    @Test
    fun mobileDataAndWifiDirectAreNeverAdvertised() {
        val all = listOf(iface("rmnet_data0", "10.45.1.2"), iface("p2p-wlan0-0", "192.168.49.1"), iface("tun0", "10.8.0.2"))
        assertTrue(LanNet.hostAddresses(all).isEmpty())
    }

    @Test
    fun orderIsHotspotThenWifiThenCable() {
        val all = listOf(iface("rndis0", "192.168.42.129"), iface("wlan0", "192.168.1.20"), iface("ap0", "192.168.43.1"))
        assertEquals(listOf(LanKind.HOTSPOT, LanKind.WIFI, LanKind.CABLE), LanNet.hostAddresses(all).map { it.kind })
    }

    @Test
    fun interfacesThatAreDownAreIgnored() {
        assertTrue(LanNet.hostAddresses(listOf(iface("wlan0", "192.168.1.20", up = false))).isEmpty())
    }

    @Test
    fun atMostThreeAddresses() {
        val all = listOf(iface("ap0", "192.168.43.1"), iface("wlan0", "192.168.1.2"), iface("rndis0", "192.168.42.129"), iface("eth1", "10.9.9.9"))
        assertEquals(LanCode.MAX_ADDRESSES, LanNet.hostAddresses(all).size)
    }

    @Test
    fun theGuestOnTheHotspotPicksTheHotspotAddress() {
        // host phone is the hotspot (192.168.43.1); the guest is a client of it (192.168.43.77)
        val own = listOf(iface("wlan0", "192.168.43.77"), iface("rmnet_data0", "10.1.1.1"))
        assertEquals("192.168.43.1", LanNet.chooseTarget(listOf("192.168.43.1"), own))
    }

    @Test
    fun theGuestSkipsAddressesOfNetworksItIsNotOn() {
        // the host has a hotspot AND a cable; the guest is only on the cable
        val own = listOf(iface("rndis0", "192.168.42.50"))
        assertEquals("192.168.42.129", LanNet.chooseTarget(listOf("192.168.43.1", "192.168.1.5", "192.168.42.129"), own))
    }

    @Test
    fun noCommonNetworkMeansNoTarget() {
        val own = listOf(iface("wlan0", "192.168.1.50"))
        assertNull(LanNet.chooseTarget(listOf("192.168.43.1"), own))
        assertNull("not on any network", LanNet.chooseTarget(listOf("192.168.43.1"), emptyList()))
    }

    @Test
    fun aPhoneNeverTargetsItself() {
        val own = listOf(iface("wlan0", "192.168.43.1"))
        assertNull(LanNet.chooseTarget(listOf("192.168.43.1"), own))
    }

    @Test
    fun theSubnetMaskIsRespected() {
        val own = listOf(iface("wlan0", "10.0.5.20", prefix = 16))
        assertEquals("10.0.200.1", LanNet.chooseTarget(listOf("10.0.200.1"), own))
        val narrow = listOf(iface("wlan0", "10.0.5.20", prefix = 24))
        assertNull(LanNet.chooseTarget(listOf("10.0.200.1"), narrow))
    }

    @Test
    fun anUnknownPrefixIsTakenAsTwentyFour() {
        assertEquals("192.168.0.9", LanNet.chooseTarget(listOf("192.168.0.9"), listOf(iface("wlan0", "192.168.0.4", prefix = 0))))
    }

    @Test
    fun hostAddressesAreWhatTheGuestCanChooseFrom() {
        val host = listOf(iface("ap0", "192.168.43.1"), iface("rndis0", "192.168.42.129"))
        val guest = listOf(iface("wlan0", "192.168.43.12"))
        val code = LanCode(LanNet.hostAddresses(host).map { it.ip }, 8765, "Host", LanCode.newNonce())
        assertEquals("192.168.43.1", LanNet.chooseTarget(LanCode.parse(code.encode())!!.addresses, guest))
    }
}
