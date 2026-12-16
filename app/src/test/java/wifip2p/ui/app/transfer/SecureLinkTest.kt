package wifip2p.ui.app.transfer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Encrypted same-network mode: TLS with the host's certificate pinned by the QR code and the guest's learned after the
 * token proved it. Real sockets on 127.0.0.1, with the complete link (both channels, striped lanes) on top.
 */
class SecureLinkTest {

    private val tuning = Tuning(
        chunkSize = 64 * 1024, queueDepth = 4, progressIntervalMs = 5, stallTimeoutMs = 5_000, admissionIdleMs = 600,
        unreachableAfterAttempts = 2, heartbeatIntervalMs = 200, deadAfterMs = 1_500, reconnectMinMs = 100,
        reconnectMaxMs = 500, maxLanes = 4, stripeMinBytes = 1L * 1024 * 1024, laneConnectTimeoutMs = 2_000,
        laneWaitMs = 3_000, stripeWindowChunks = 8
    )
    private val root: File = java.nio.file.Files.createTempDirectory("wfp2p-secure").toFile()
    private val cleanup = ArrayList<() -> Unit>()
    private val token = "abcdefghjkmnpqrs"

    @After
    fun tearDown() {
        cleanup.forEach { it() }
        root.deleteRecursively()
    }

    private val resources: File = listOf(File("."), File("app"), File("../app"))
        .first { File(it, "src/test/resources/test-identity.p12").isFile }
        .let { File(it, "src/test/resources") }

    private fun store(file: String): KeyStore =
        KeyStore.getInstance("PKCS12").also { ks -> File(resources, file).inputStream().use { ks.load(it, "changeit".toCharArray()) } }

    private fun pinOfStore(file: String): String =
        LinkSecurity.pinOf(store(file).getCertificate("test") as X509Certificate)

    private fun hostSecurity(file: String = "test-identity.p12") = LinkSecurity.fromKeyStore(store(file), "changeit".toCharArray())

    private fun guestSecurity(hostPin: String, file: String = "test-identity2.p12") =
        LinkSecurity.fromKeyStore(store(file), "changeit".toCharArray(), hostPin)

    private fun lanes(security: LinkSecurity?): LaneSupport {
        val dialer: LaneDialer = if (security != null) SecureLaneDialer(PlainLaneDialer, security) else PlainLaneDialer
        return LaneSupport(LaneServer(tuning, security), dialer, DirectLocalEndpoints, allowLoopback = true)
    }

    private fun phone(name: String, security: LinkSecurity?, support: LaneSupport?): Phone {
        val p = Phone(name, File(root, name).also { it.mkdirs() }, tuning, "", support)
        p.duplex.security = security
        cleanup.add { p.duplex.stop() }
        return p
    }

    private fun connect(host: Phone, guest: Phone, port: Int = freePort(), hostPort: Int = port) {
        host.duplex.accessToken = token
        host.duplex.strictToken = true
        guest.duplex.guestToken = token
        host.duplex.startHost(hostPort)
        host.link.await("host listening") { host.link.listening }
        guest.duplex.startGuest("127.0.0.1", port)
        for (p in listOf(host, guest)) {
            p.link.awaitReady(ChannelDirection.SEND)
            p.link.awaitReady(ChannelDirection.RECEIVE)
        }
    }

    private fun secureTrio(): Pair<Phone, Phone> {
        val hostSec = hostSecurity()
        val guestSec = guestSecurity(pinOfStore("test-identity.p12"))
        val host = phone("Host-Phone", hostSec, lanes(hostSec))
        val guest = phone("Guest-Phone", guestSec, lanes(guestSec))
        connect(host, guest)
        return host to guest
    }

    private fun verify(from: Phone, to: Phone, f: RandomSource) {
        from.sent.awaitFinished(1)
        to.received.awaitFinished(1)
        val sent = from.sent.finished.first { it.name == f.name }
        assertEquals("sender: ${sent.message}", FileState.DONE, sent.state)
        val got = to.received.finished.first { it.name == f.name }
        assertEquals("receiver: ${got.message}", FileState.DONE, got.state)
        assertEquals(f.sha256(), sha256(File(got.location!!)))
    }

    // ---- the link -------------------------------------------------------------------------------------

    @Test
    fun filesGoBothWaysEncryptedAndStripedOverLanes() {
        val (host, guest) = secureTrio()
        val up = RandomSource("up.bin", 9_000_001)
        assertTrue(guest.duplex.send(listOf(up)))
        verify(guest, host, up)
        val down = RandomSource("down.bin", 7_000_003)
        assertTrue(host.duplex.send(listOf(down)))
        verify(host, guest, down)
    }

    @Test
    fun bigFileUsesEncryptedLanesInBothDirections() {
        val hostSec = hostSecurity()
        val guestSec = guestSecurity(pinOfStore("test-identity.p12"))
        val hostLanes = lanes(hostSec)
        val guestLanes = lanes(guestSec)
        val host = phone("Host-Phone", hostSec, hostLanes)
        val guest = phone("Guest-Phone", guestSec, guestLanes)
        connect(host, guest)
        val up = RandomSource("up.bin", 12_000_000)
        guest.duplex.send(listOf(up))
        verify(guest, host, up)
        assertEquals("guest->host used 4 connections", 4, guestLanes.lastStripe?.lanes)
        val down = RandomSource("down.bin", 12_000_000)
        host.duplex.send(listOf(down))
        verify(host, guest, down)
        assertEquals("host->guest used 4 connections", 4, hostLanes.lastStripe?.lanes)
    }

    @Test
    fun theWireIsReallyEncrypted() {
        val marker = "TOP-SECRET-MARKER-0123456789"
        val seen = captureWire(secure = true, marker = marker)
        assertFalse("the marker must not be readable on the wire", seen)
        val plain = captureWire(secure = false, marker = marker)
        assertTrue("sanity: without encryption the marker IS on the wire", plain)
    }

    /** Sends a file full of [marker] through a recording proxy; returns whether the marker was visible on the wire. */
    private fun captureWire(secure: Boolean, marker: String): Boolean {
        val hostSec = if (secure) hostSecurity() else null
        val guestSec = if (secure) guestSecurity(pinOfStore("test-identity.p12")) else null
        val host = phone("Host-" + secure, hostSec, null)
        val guest = phone("Guest-" + secure, guestSec, null)
        val hostPort = freePort()
        val proxy = RecordingProxy(hostPort)
        cleanup.add { proxy.close() }
        connect(host, guest, port = proxy.port, hostPort = hostPort)
        val bytes = (marker.repeat(40_000)).toByteArray()
        val file = object : SendSource {
            override val name = "marker.txt"
            override val size = bytes.size.toLong()
            override val mimeType = "text/plain"
            override val lastModified = 0L
            override fun open(): InputStream = bytes.inputStream()
        }
        guest.duplex.send(listOf(file))
        guest.sent.awaitFinished(1)
        host.received.awaitFinished(1)
        assertEquals(bytes.size.toLong(), File(host.received.finished.first().location!!).length())
        return proxy.contains(marker.toByteArray())
    }

    @Test
    fun aGuestRefusesAHostWithAnotherCertificate() {
        // the QR code says "identity 1", but whoever answers shows identity 2: a stranger in the middle
        val hostSec = hostSecurity("test-identity2.p12")
        val guestSec = guestSecurity(pinOfStore("test-identity.p12"), "test-identity2.p12")
        val host = phone("Host-Phone", hostSec, null)
        val guest = phone("Guest-Phone", guestSec, null)
        host.duplex.accessToken = token
        host.duplex.strictToken = true
        guest.duplex.guestToken = token
        val port = freePort()
        host.duplex.startHost(port)
        host.link.await("host listening") { host.link.listening }
        guest.duplex.startGuest("127.0.0.1", port)
        Thread.sleep(1_500)
        assertFalse("the guest must never get ready", (guest.link.readyCount(ChannelDirection.SEND) > 0))
        assertFalse((guest.link.readyCount(ChannelDirection.RECEIVE) > 0))
    }

    @Test
    fun aPlainGuestCannotJoinAnEncryptedHost() {
        val hostSec = hostSecurity()
        val host = phone("Host-Phone", hostSec, null)
        val guest = phone("Guest-Phone", null, null)
        host.duplex.accessToken = token
        host.duplex.strictToken = true
        guest.duplex.guestToken = token
        val port = freePort()
        host.duplex.startHost(port)
        host.link.await("host listening") { host.link.listening }
        guest.duplex.startGuest("127.0.0.1", port)
        Thread.sleep(1_500)
        assertFalse((host.link.readyCount(ChannelDirection.SEND) > 0))
        assertFalse((guest.link.readyCount(ChannelDirection.SEND) > 0))
    }

    // ---- LinkSecurity on its own ----------------------------------------------------------------------

    private fun pair(host: LinkSecurity, guest: LinkSecurity, guestFirst: Boolean = false): Pair<Result<Socket>, Result<Socket>> {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            var accepted: Result<Socket> = Result.failure(IllegalStateException("not run"))
            val t = Thread {
                accepted = runCatching { host.wrapAccepted(server.accept(), 3_000) }
            }
            t.start()
            val raw = Socket("127.0.0.1", server.localPort)
            val connected = runCatching { guest.wrapConnected(raw, "127.0.0.1", server.localPort, 3_000) }
            t.join(5_000)
            return accepted to connected
        }
    }

    @Test
    fun rightPinHandshakeWorksAndBytesFlow() {
        val (a, c) = pair(hostSecurity(), guestSecurity(pinOfStore("test-identity.p12")))
        val server = a.getOrThrow()
        val client = c.getOrThrow()
        client.getOutputStream().write(byteArrayOf(1, 2, 3))
        client.getOutputStream().flush()
        val got = ByteArray(3)
        var n = 0
        while (n < 3) n += server.getInputStream().read(got, n, 3 - n)
        assertEquals(listOf<Byte>(1, 2, 3), got.toList())
        assertNotNull("the address of the other phone stays available", server.inetAddress)
        assertNotNull(client.localAddress)
        server.close(); client.close()
    }

    @Test
    fun wrongPinFails() {
        val (_, c) = pair(hostSecurity(), guestSecurity("0".repeat(32)))
        assertTrue(c.isFailure)
        assertTrue(c.exceptionOrNull() is IOException)
    }

    @Test
    fun theHostLearnsTheGuestOnlyWhenAskedAndThenKeepsIt() {
        val host = hostSecurity()
        val guestPin = pinOfStore("test-identity2.p12")
        assertNull(host.knownPeerPin)
        val (a, c) = pair(host, guestSecurity(pinOfStore("test-identity.p12")))
        val server = a.getOrThrow()
        c.getOrThrow()
        // a connection alone teaches nothing: the token has not been proven yet
        assertNull(host.knownPeerPin)
        assertTrue(host.learnPeer(server))
        assertEquals(guestPin, host.knownPeerPin)
        // a stranger with another certificate is now refused at the handshake
        val (a2, _) = pair(host, guestSecurity(pinOfStore("test-identity.p12"), "test-identity.p12"))
        assertTrue(a2.isFailure)
        // and the real guest is still welcome
        val (a3, c3) = pair(host, guestSecurity(pinOfStore("test-identity.p12")))
        assertTrue(a3.isSuccess && c3.isSuccess)
    }

    @Test
    fun pinHelpers() {
        assertTrue(LinkSecurity.isValidPin("0123456789abcdef0123456789abcdef"))
        assertFalse(LinkSecurity.isValidPin("XYZ"))
        assertFalse(LinkSecurity.isValidPin("0123"))
        assertEquals(LinkSecurity.PIN_LENGTH, pinOfStore("test-identity.p12").length)
    }

    // ---- speed ------------------------------------------------------------------------------------------

    @Test
    fun encryptionCostOnLoopbackIsReported() {
        // not an assertion about speed (a build machine is not a phone): it prints the numbers so a regression is seen
        val plain = loopbackMbPerSecond(null)
        val secure = loopbackMbPerSecond(secureTrio0())
        println("LOOPBACK throughput: plain %.0f MB/s, TLS %.0f MB/s".format(plain, secure))
        assertTrue(plain > 0 && secure > 0)
    }

    private fun secureTrio0(): Pair<LinkSecurity, LinkSecurity> =
        hostSecurity() to guestSecurity(pinOfStore("test-identity.p12"))

    private fun loopbackMbPerSecond(sec: Pair<LinkSecurity, LinkSecurity>?): Double {
        val total = 200L * 1024 * 1024
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val error = CopyOnWriteArrayList<Throwable>()
            val reader = Thread {
                try {
                    var s = server.accept()
                    if (sec != null) s = sec.first.wrapAccepted(s, 5_000)
                    val buf = ByteArray(512 * 1024)
                    var left = total
                    while (left > 0) {
                        val n = s.getInputStream().read(buf)
                        if (n < 0) break
                        left -= n
                    }
                    s.close()
                } catch (t: Throwable) {
                    error.add(t)
                }
            }
            reader.start()
            var c = Socket("127.0.0.1", server.localPort)
            if (sec != null) c = sec.second.wrapConnected(c, "127.0.0.1", server.localPort, 5_000)
            val block = ByteArray(512 * 1024) { it.toByte() }
            val start = System.nanoTime()
            var left = total
            while (left > 0) {
                val n = minOf(block.size.toLong(), left).toInt()
                c.getOutputStream().write(block, 0, n)
                left -= n
            }
            c.getOutputStream().flush()
            reader.join(60_000)
            val seconds = (System.nanoTime() - start) / 1e9
            c.close()
            assertTrue("loopback copy failed: $error", error.isEmpty())
            return total / 1024.0 / 1024.0 / seconds
        }
    }
}

/** A TCP proxy that keeps every byte that passes in the client->server direction, to see what is on the wire. */
class RecordingProxy(private val targetPort: Int) : java.io.Closeable {
    private val server = ServerSocket(0)
    val port: Int get() = server.localPort
    private val captured = java.io.ByteArrayOutputStream()
    private val closed = AtomicBoolean(false)

    init {
        val t = Thread {
            try {
                while (!closed.get()) {
                    val client = server.accept()
                    val upstream = Socket("127.0.0.1", targetPort)
                    pump(client, upstream, record = true)
                    pump(upstream, client, record = false)
                }
            } catch (_: Exception) {
            }
        }
        t.isDaemon = true
        t.start()
    }

    private fun pump(from: Socket, to: Socket, record: Boolean) {
        val t = Thread {
            try {
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = from.getInputStream().read(buf)
                    if (n < 0) break
                    if (record) synchronized(captured) { captured.write(buf, 0, n) }
                    to.getOutputStream().write(buf, 0, n)
                    to.getOutputStream().flush()
                }
            } catch (_: Exception) {
            } finally {
                try { from.close() } catch (_: Exception) {}
                try { to.close() } catch (_: Exception) {}
            }
        }
        t.isDaemon = true
        t.start()
    }

    fun contains(needle: ByteArray): Boolean {
        val data = synchronized(captured) { captured.toByteArray() }
        outer@ for (i in 0..data.size - needle.size) {
            for (j in needle.indices) if (data[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    override fun close() {
        closed.set(true)
        try { server.close() } catch (_: Exception) {}
    }
}
