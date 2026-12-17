package wifip2p.ui.app.lan

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList

/** Remembered phones: the proof that replaces the QR code's token, the book on disk, and the "I am here" packets. */
class TrustedPhonesTest {
    private val root: File = java.nio.file.Files.createTempDirectory("wfp2p-phones").toFile()

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private val alice = "11111111-aaaa-bbbb-cccc-000000000001"
    private val bob = "22222222-aaaa-bbbb-cccc-000000000002"
    private val now = 1_800_000_000_000L

    private fun bookWith(vararg phones: Pair<String, ByteArray>): PhoneBook {
        val book = PhoneBook(File(root, "phones.log")) { now }
        for ((id, secret) in phones) book.remember(id, "Phone $id".take(14), secret)
        return book
    }

    @Test
    fun bothPhonesMakeTheSameSecretFromTheCodeAndTheirIds() {
        val a = TrustedAuth.pairSecret("abcdefghjkmnpqrs", alice, bob)
        val b = TrustedAuth.pairSecret("abcdefghjkmnpqrs", bob, alice)
        assertEquals(TrustedAuth.toHex(a), TrustedAuth.toHex(b))
        assertFalse(TrustedAuth.toHex(a) == TrustedAuth.toHex(TrustedAuth.pairSecret("another-code-0000", alice, bob)))
    }

    @Test
    fun aRememberedPhoneIsRecognisedByItsProof() {
        val secret = TrustedAuth.pairSecret("abcdefghjkmnpqrs", alice, bob)
        val hostBook = bookWith(alice to secret) // the host remembers the guest, "alice"
        val token = TrustedAuth.token(secret, alice, now)
        assertEquals(31, token.length)
        assertEquals(alice, TrustedAuth.verify(token, hostBook, now)?.deviceId)
        // the clocks of two phones differ a little
        assertNotNull(TrustedAuth.verify(token, hostBook, now + 45_000))
        assertNotNull(TrustedAuth.verify(token, hostBook, now - 45_000))
        assertNull(TrustedAuth.verify(token, hostBook, now - 130_000))
    }

    @Test
    fun aStrangerAWrongSecretAnOldProofAndJunkAreRefused() {
        val secret = TrustedAuth.pairSecret("abcdefghjkmnpqrs", alice, bob)
        val hostBook = bookWith(alice to secret)
        val wrong = TrustedAuth.token(TrustedAuth.pairSecret("otherotherother00", alice, bob), alice, now)
        assertNull(TrustedAuth.verify(wrong, hostBook, now))
        val stranger = TrustedAuth.token(secret, "99999999-not-known", now)
        assertNull(TrustedAuth.verify(stranger, hostBook, now))
        val old = TrustedAuth.token(secret, alice, now)
        assertNull("a proof does not live for ever", TrustedAuth.verify(old, hostBook, now + 5 * 60_000))
        assertNull(TrustedAuth.verify("", hostBook, now))
        assertNull(TrustedAuth.verify("t12345678", hostBook, now))
        assertNull(TrustedAuth.verify("abcdefghjkmnpqrs", hostBook, now)) // a QR token is not a proof
        assertNull(TrustedAuth.verify("t" + "0".repeat(22), hostBook, now))
    }

    @Test
    fun theBookSurvivesARestartAndForgets() {
        val file = File(root, "phones.log")
        val book = PhoneBook(file) { now }
        book.remember(alice, "Alice\tphone\nX", TrustedAuth.pairSecret("abcdefghjkmnpqrs", alice, bob), pin = "0123456789abcdef0123456789abcdef")
        book.remember(bob, "Bob", ByteArray(32) { 7 })
        val again = PhoneBook(file) { now + 5 }
        assertEquals(2, again.all().size)
        assertEquals("Alice phone X", again.get(alice)?.name)
        assertEquals("0123456789abcdef0123456789abcdef", again.get(alice)?.pin)
        assertNull(again.get(bob)?.pin)
        again.touch(bob, "Bobby")
        assertEquals("Bobby", PhoneBook(file).get(bob)?.name)
        again.forget(alice)
        assertNull(PhoneBook(file).get(alice))
        again.forgetAll()
        assertEquals(0, PhoneBook(file).all().size)
    }

    @Test
    fun aDamagedBookIsIgnoredLineByLine() {
        val file = File(root, "phones.log")
        file.writeText("good\tName\t" + "ab".repeat(16) + "\t5\t\nbroken line\nbad\tN\tzz\t5\t\n")
        val book = PhoneBook(file)
        assertEquals(listOf("good"), book.all().map { it.deviceId })
    }

    @Test
    fun theBookIsCapped() {
        val book = PhoneBook(File(root, "phones.log")) { now }
        for (i in 0 until PhoneBook.MAX_PHONES + 10) book.remember("id-$i-0000000", "P$i", ByteArray(4))
        assertEquals(PhoneBook.MAX_PHONES, book.all().size)
        assertNull(book.get("id-0-0000000"))
    }

    // ---- the beacon ---------------------------------------------------------------------------------------

    @Test
    fun aBeaconSurvivesEncodingAndBadPacketsAreIgnored() {
        val b = LanBeacon.Beacon(TrustedAuth.shortId(alice), "Pixel\t8", 1995, true)
        val back = LanBeacon.decode(LanBeacon.encode(b))
        assertEquals("Pixel 8", back?.name)
        assertEquals(true, back?.secure)
        assertEquals(1995, back?.port)
        assertNull(LanBeacon.decode("hello".toByteArray()))
        assertNull(LanBeacon.decode("WP2P1\tzzzzzzzz\tN\t1995\t0".toByteArray()))
        assertNull(LanBeacon.decode("WP2P1\t${TrustedAuth.shortId(alice)}\tN\t99999\t0".toByteArray()))
        assertNull(LanBeacon.decode(ByteArray(0)))
    }

    @Test
    fun broadcastAddresses() {
        assertEquals("192.168.43.255", LanBeacon.broadcastOf("192.168.43.1", 24))
        assertEquals("192.168.255.255", LanBeacon.broadcastOf("192.168.1.20", 16))
        assertEquals("10.0.0.127", LanBeacon.broadcastOf("10.0.0.5", 25))
        assertNull(LanBeacon.broadcastOf("not-an-ip", 24))
        assertNull(LanBeacon.broadcastOf("fe80::1", 64))
    }

    @Test
    fun aListenerHearsAnAnnouncerOnTheNetwork() {
        val port = DatagramSocket(0).use { it.localPort }
        val heard = CopyOnWriteArrayList<Pair<LanBeacon.Beacon, String>>()
        val listener = LanBeacon.Listener(port) { b, from -> heard.add(b to from) }
        assertTrue(listener.start())
        val beacon = LanBeacon.Beacon(TrustedAuth.shortId(alice), "Alice", 1995, false)
        val announcer = LanBeacon.Announcer(beacon, { listOf("127.0.0.1") }, intervalMs = 50, port = port).start()
        try {
            val end = System.currentTimeMillis() + 5_000
            while (heard.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(20)
            assertTrue("a beacon must arrive", heard.isNotEmpty())
            assertEquals(beacon, heard.first().first)
            assertEquals("127.0.0.1", heard.first().second)
            // junk on the same port is ignored and does not stop the listener
            DatagramSocket().use { s -> s.send(DatagramPacket(ByteArray(20) { 1 }, 20, InetAddress.getByName("127.0.0.1"), port)) }
            val before = heard.size
            val end2 = System.currentTimeMillis() + 3_000
            while (heard.size == before && System.currentTimeMillis() < end2) Thread.sleep(20)
            assertTrue("still listening after junk", heard.size > before)
        } finally {
            announcer.close()
            listener.close()
        }
    }
}
