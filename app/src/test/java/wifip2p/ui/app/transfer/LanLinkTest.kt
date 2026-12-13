package wifip2p.ui.app.transfer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A host that waits on a network anybody can join (hotspot, router) accepts only a guest with the exact token from its
 * QR code. Everything after the handshake is the same link as always, in both directions.
 */
class LanLinkTest {

    private val tuning = Tuning(
        chunkSize = 64 * 1024, progressIntervalMs = 5, stallTimeoutMs = 5_000, admissionIdleMs = 600,
        unreachableAfterAttempts = 2, heartbeatIntervalMs = 200, deadAfterMs = 1_500,
        reconnectMinMs = 100, reconnectMaxMs = 400, stripeMinBytes = 1L * 1024 * 1024, laneWaitMs = 3_000
    )
    private val root: File = java.nio.file.Files.createTempDirectory("wfp2p-lan").toFile()
    private val cleanup = ArrayList<() -> Unit>()

    @After
    fun tearDown() {
        cleanup.forEach { it() }
        root.deleteRecursively()
    }

    private fun phone(name: String, lanes: LaneSupport? = null): Phone {
        val p = Phone(name, File(root, name).also { it.mkdirs() }, tuning, "", lanes)
        cleanup.add { p.duplex.stop() }
        return p
    }

    private val token = "abcdefghjkmnpqrs"

    private fun host(): Pair<Phone, Int> {
        val host = phone("Host-Phone")
        host.duplex.accessToken = token
        host.duplex.strictToken = true
        val port = freePort()
        host.duplex.startHost(port)
        host.link.await("host listening") { host.link.listening }
        return host to port
    }

    @Test
    fun aGuestWithTheRightTokenConnectsAndFilesGoBothWays() {
        val (host, port) = host()
        val guest = phone("Guest-Phone")
        guest.duplex.guestToken = token
        guest.duplex.startGuest("127.0.0.1", port)
        for (p in listOf(host, guest)) {
            p.link.awaitReady(ChannelDirection.SEND)
            p.link.awaitReady(ChannelDirection.RECEIVE)
        }
        val up = RandomSource("up.bin", 3_000_000)
        val down = RandomSource("down.bin", 2_500_000)
        guest.duplex.send(listOf(up))
        host.duplex.send(listOf(down))
        guest.sent.awaitFinished(1); host.received.awaitFinished(1)
        host.sent.awaitFinished(1); guest.received.awaitFinished(1)
        assertEquals(up.sha256(), sha256(File(host.dir, "up.bin")))
        assertEquals(down.sha256(), sha256(File(guest.dir, "down.bin")))
    }

    @Test
    fun aGuestWithoutATokenIsRefused() {
        val (host, port) = host()
        val stranger = phone("Stranger")
        stranger.duplex.guestToken = "" // e.g. found the open port by scanning the network
        stranger.duplex.startGuest("127.0.0.1", port)
        Thread.sleep(2_000)
        assertEquals(0, host.link.readyCount(ChannelDirection.SEND))
        assertEquals(0, host.link.readyCount(ChannelDirection.RECEIVE))
        assertEquals(0, stranger.link.readyCount(ChannelDirection.SEND))
        assertEquals(0, stranger.link.readyCount(ChannelDirection.RECEIVE))
    }

    @Test
    fun aGuestWithTheWrongTokenIsRefusedAndTheHostScreenStaysQuiet() {
        val (host, port) = host()
        val stranger = phone("Stranger")
        stranger.duplex.guestToken = "zzzzzzzzzzzzzzzz"
        stranger.duplex.startGuest("127.0.0.1", port)
        Thread.sleep(2_000)
        assertEquals(0, host.link.readyCount(ChannelDirection.SEND))
        assertEquals("no 'old QR' warning for a stranger", 0, host.link.stale)
    }

    @Test
    fun theRightGuestStillConnectsAfterAStrangerTried() {
        val (host, port) = host()
        val stranger = phone("Stranger")
        stranger.duplex.guestToken = ""
        stranger.duplex.startGuest("127.0.0.1", port)
        Thread.sleep(800)
        stranger.duplex.stop()
        val guest = phone("Guest-Phone")
        guest.duplex.guestToken = token
        guest.duplex.startGuest("127.0.0.1", port)
        guest.link.awaitReady(ChannelDirection.SEND)
        guest.link.awaitReady(ChannelDirection.RECEIVE)
        assertTrue(host.link.readyCount(ChannelDirection.RECEIVE) >= 1)
    }

    @Test
    fun withoutStrictModeASearchGuestIsStillWelcome() {
        // Wi-Fi Direct behaviour is unchanged: the invitation already vouched for the guest
        val host = phone("Host-Phone")
        host.duplex.accessToken = token
        val port = freePort()
        host.duplex.startHost(port)
        host.link.await("host listening") { host.link.listening }
        val guest = phone("Guest-Phone")
        guest.duplex.guestToken = ""
        guest.duplex.startGuest("127.0.0.1", port)
        guest.link.awaitReady(ChannelDirection.SEND)
        assertFalse(host.duplex.strictToken)
    }

    @Test
    fun lanesWorkOverAHotspotLinkToo() {
        val hostLanes = LaneSupport(LaneServer(tuning), allowLoopback = true)
        val guestLanes = LaneSupport(LaneServer(tuning), allowLoopback = true)
        val host = phone("Host-Phone", hostLanes)
        host.duplex.accessToken = token
        host.duplex.strictToken = true
        val port = freePort()
        host.duplex.startHost(port)
        host.link.await("host listening") { host.link.listening }
        val guest = phone("Guest-Phone", guestLanes)
        guest.duplex.guestToken = token
        guest.duplex.startGuest("127.0.0.1", port)
        for (p in listOf(host, guest)) {
            p.link.awaitReady(ChannelDirection.SEND)
            p.link.awaitReady(ChannelDirection.RECEIVE)
        }
        val file = RandomSource("big.bin", 8_000_000)
        guest.duplex.send(listOf(file))
        guest.sent.awaitFinished(1); host.received.awaitFinished(1)
        assertEquals(file.sha256(), sha256(File(host.dir, "big.bin")))
        assertEquals(4, guestLanes.lastStripe?.lanes)
    }
}
