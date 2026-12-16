package wifip2p.ui.app.transfer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import wifip2p.ui.app.lan.PhoneBook
import wifip2p.ui.app.lan.TrustedAuth
import java.io.File

/** A remembered phone joins a strict (same-network) host WITHOUT the QR code's token; a stranger still cannot. */
class TrustedLinkTest {
    private val tuning = Tuning(
        chunkSize = 64 * 1024, queueDepth = 4, progressIntervalMs = 5, stallTimeoutMs = 5_000, admissionIdleMs = 600,
        unreachableAfterAttempts = 2, heartbeatIntervalMs = 200, deadAfterMs = 1_500, reconnectMinMs = 100,
        reconnectMaxMs = 500
    )
    private val root: File = java.nio.file.Files.createTempDirectory("wfp2p-trusted").toFile()
    private val cleanup = ArrayList<() -> Unit>()

    @After
    fun tearDown() {
        cleanup.forEach { it() }
        root.deleteRecursively()
    }

    private val hostId = "host-device-0000000000000000000001"
    private val guestId = "guest-device-000000000000000000002"
    private val qrNonce = "abcdefghjkmnpqrs"

    private fun phone(name: String): Phone {
        val p = Phone(name, File(root, name).also { it.mkdirs() }, tuning, "", null)
        cleanup.add { p.duplex.stop() }
        return p
    }

    private fun host(book: PhoneBook): Phone {
        val h = phone("Host-Phone")
        h.duplex.accessToken = qrNonce
        h.duplex.strictToken = true
        h.duplex.trustedCheck = { token -> TrustedAuth.verify(token, book, System.currentTimeMillis()) != null }
        val port = freePort()
        h.duplex.startHost(port)
        h.link.await("host listening") { h.link.listening }
        hostPort = port
        return h
    }

    private var hostPort = 0

    @Test
    fun aRememberedPhoneConnectsWithoutTheQrCode() {
        val secret = TrustedAuth.pairSecret(qrNonce, hostId, guestId)
        val hostBook = PhoneBook(File(root, "host-phones.log"))
        hostBook.remember(guestId, "Guest", secret)
        val host = host(hostBook)
        val guest = phone("Guest-Phone")
        // a fresh proof for every attempt, as the app does
        guest.duplex.guestTokenSource = { TrustedAuth.token(secret, guestId, System.currentTimeMillis()) }
        guest.duplex.startGuest("127.0.0.1", hostPort)
        for (p in listOf(host, guest)) {
            p.link.awaitReady(ChannelDirection.SEND)
            p.link.awaitReady(ChannelDirection.RECEIVE)
        }
        val file = RandomSource("hello.bin", 300_000)
        guest.duplex.send(listOf(file))
        guest.sent.awaitFinished(1)
        host.received.awaitFinished(1)
        assertEquals(file.sha256(), sha256(File(host.received.finished.first().location!!)))
    }

    @Test
    fun aStrangerWithoutAnythingIsRefused() {
        val host = host(PhoneBook(File(root, "host-phones.log")))
        val stranger = phone("Stranger")
        stranger.duplex.startGuest("127.0.0.1", hostPort) // no token at all
        Thread.sleep(1_200)
        assertEquals(0, host.link.readyCount(ChannelDirection.SEND))
        assertEquals(0, stranger.link.readyCount(ChannelDirection.SEND))
    }

    @Test
    fun aPhoneWithAnotherSecretIsRefused() {
        val hostBook = PhoneBook(File(root, "host-phones.log"))
        hostBook.remember(guestId, "Guest", TrustedAuth.pairSecret(qrNonce, hostId, guestId))
        val host = host(hostBook)
        val impostor = phone("Impostor")
        val wrong = TrustedAuth.pairSecret("some-other-code-00", hostId, guestId)
        impostor.duplex.guestTokenSource = { TrustedAuth.token(wrong, guestId, System.currentTimeMillis()) }
        impostor.duplex.startGuest("127.0.0.1", hostPort)
        Thread.sleep(1_200)
        assertEquals(0, host.link.readyCount(ChannelDirection.SEND))
    }

    @Test
    fun theQrTokenStillWorksNextToTrustedPhones() {
        val host = host(PhoneBook(File(root, "host-phones.log")))
        val guest = phone("Guest-Phone")
        guest.duplex.guestToken = qrNonce
        guest.duplex.startGuest("127.0.0.1", hostPort)
        guest.link.awaitReady(ChannelDirection.SEND)
        host.link.awaitReady(ChannelDirection.SEND)
        guest.link.awaitReady(ChannelDirection.RECEIVE)
        host.link.awaitReady(ChannelDirection.RECEIVE)
        assertTrue(host.link.readyCount(ChannelDirection.SEND) >= 1)
    }
}
