package wifip2p.ui.app.lan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wifip2p.ui.app.transfer.ConnectCode

class LanCodeTest {

    private val nonce = "abcdefghjkmnpqrs"

    private fun code(
        addresses: List<String> = listOf("192.168.43.1"),
        port: Int = 8765,
        name: String = "Pixel 7",
        token: String = nonce
    ) = LanCode(addresses, port, name, token)

    @Test
    fun aCodeSurvivesTheRoundTrip() {
        val c = code(listOf("192.168.43.1", "10.0.0.5", "192.168.42.129"))
        assertEquals(c, LanCode.parse(c.encode()))
    }

    @Test
    fun itFitsASmallQrCode() {
        val longest = code(listOf("192.168.100.100", "192.168.101.101", "192.168.102.102"), 65535, "A".repeat(40))
        assertTrue("payload ${longest.encode().length} chars", longest.encode().length <= 130)
    }

    @Test
    fun theNameIsReducedToPlainAscii() {
        val parsed = LanCode.parse(code(name = "Ravi\u2019s \u00e9phone \uD83D\uDE00").encode())
        assertNotNull(parsed)
        assertTrue(parsed!!.deviceName.all { it.code in 0x20..0x7E })
    }

    @Test
    fun tokensAreLongRandomAndValid() {
        val a = LanCode.newNonce()
        val b = LanCode.newNonce()
        assertEquals(16, a.length)
        assertTrue(a != b)
        assertNotNull(LanCode.parse(code(token = a).encode()))
    }

    @Test
    fun aCodeWithoutAStrongTokenIsRefused() {
        val base = code().encode()
        assertNull("no token", LanCode.parse(base.substringBefore("&x=")))
        assertNull("empty token", LanCode.parse(base.substringBefore("&x=") + "&x="))
        assertNull("short token (Wi-Fi Direct style, 10 chars)", LanCode.parse(code(token = "abcdefghjk").encode()))
        assertNull("invalid characters", LanCode.parse(code(token = "ABCDEFGHJKMNPQRS").encode()))
    }

    @Test
    fun onlyLocalNetworkAddressesAreAccepted() {
        for (bad in listOf("8.8.8.8", "127.0.0.1", "0.0.0.0", "169.254.1.1", "example.com", "192.168.1", "192.168.1.256", "172.32.0.1", "::1", "")) {
            assertNull(bad, LanCode.parse(code(listOf(bad)).encode()))
        }
        for (good in listOf("10.1.2.3", "172.16.0.1", "172.31.255.254", "192.168.0.1")) {
            assertNotNull(good, LanCode.parse(code(listOf(good)).encode()))
        }
    }

    @Test
    fun oneBadAddressSpoilsTheWholeCode() {
        assertNull(LanCode.parse(code(listOf("192.168.43.1", "8.8.8.8")).encode()))
    }

    @Test
    fun addressCountIsLimitedAndDuplicatesRefused() {
        assertNull(LanCode.parse(code(listOf("10.0.0.1", "10.0.0.2", "10.0.0.3", "10.0.0.4")).encode()))
        assertNull(LanCode.parse(code(listOf("10.0.0.1", "10.0.0.1")).encode()))
        assertNull(LanCode.parse(LanCode.PREFIX + "v=1&a=&o=1&x=$nonce"))
    }

    @Test
    fun badPortsAreRefused() {
        for (bad in listOf(0, -1, 65536, 100000)) {
            assertNull("$bad", LanCode.parse(code(port = bad).encode()))
        }
        assertNull(LanCode.parse(LanCode.PREFIX + "v=1&a=10.0.0.1&o=abc&x=$nonce"))
    }

    @Test
    fun malformedOrForeignTextIsRefusedWithoutThrowing() {
        val junk = listOf(
            null, "", "hello", "wifip2p://l?", "wifip2p://l?v=1", "wifip2p://l?v=2&a=10.0.0.1&o=1&x=$nonce",
            "wifip2p://l?v=1&v=1&a=10.0.0.1&o=1&x=$nonce", "wifip2p://l?v=1&a=10.0.0.1&o=1&x=$nonce&junk",
            "wifip2p://l?v=1&a=%ZZ&o=1&x=$nonce", "https://example.com/?a=10.0.0.1",
            LanCode.PREFIX + "v=1&a=10.0.0.1&o=1&x=$nonce&n=" + "A".repeat(500)
        )
        for (j in junk) {
            assertNull(j, LanCode.parse(j))
        }
    }

    @Test
    fun aWifiDirectCodeIsNotALanCodeAndTheOtherWayRound() {
        val direct = ConnectCode("DIRECT-ab-Phone", "password123", "192.168.49.1", 8765, "Phone").encode()
        assertNull(LanCode.parse(direct))
        assertNull(ConnectCode.parse(code().encode()))
    }
}

/** The optional certificate pin of an encrypted same-network code. */
class LanCodePinTest {
    private val pin = "0123456789abcdef0123456789abcdef"

    @Test
    fun aPinSurvivesEncodeAndParse() {
        val code = LanCode(listOf("192.168.43.1", "192.168.1.20"), 8765, "Phone", LanCode.newNonce(), pin)
        val back = LanCode.parse(code.encode())
        assertEquals(pin, back?.pin)
        assertEquals(code, back)
        assertTrue(code.encode().length < 260)
    }

    @Test
    fun aCodeWithoutAPinIsAPlainLink() {
        val code = LanCode(listOf("192.168.43.1"), 8765, "Phone", LanCode.newNonce())
        assertFalse(code.encode().contains("&f="))
        assertEquals(null, LanCode.parse(code.encode())?.pin)
    }

    @Test
    fun aBrokenPinMakesTheWholeCodeInvalid() {
        val good = LanCode(listOf("192.168.43.1"), 8765, "Phone", LanCode.newNonce(), pin).encode()
        assertEquals(null, LanCode.parse(good.replace(pin, "zzzz")))
        assertEquals(null, LanCode.parse(good.replace(pin, "abcd")))
    }

    @Test
    fun theLongestEncryptedCodeStillFits() {
        val code = LanCode(listOf("192.168.255.254", "172.31.255.254", "10.255.255.254"), 65535, "x".repeat(24), LanCode.newNonce(), pin)
        assertTrue(code.encode().length <= 260)
        assertEquals(code, LanCode.parse(code.encode()))
    }
}
