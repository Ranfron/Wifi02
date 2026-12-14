package wifip2p.ui.app.transfer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** The link speed test: throw-away bytes over one connection, no disk, no checksum. */
class ProbeTest {

    private val tuning = Tuning(
        chunkSize = 64 * 1024, progressIntervalMs = 5, stallTimeoutMs = 5_000, admissionIdleMs = 600,
        unreachableAfterAttempts = 2, heartbeatIntervalMs = 200, deadAfterMs = 1_500,
        reconnectMinMs = 100, reconnectMaxMs = 400
    )
    private val root: File = java.nio.file.Files.createTempDirectory("wfp2p-probe").toFile()
    private val cleanup = ArrayList<() -> Unit>()

    @After
    fun tearDown() {
        cleanup.forEach { it() }
        root.deleteRecursively()
    }

    private fun connected(): Pair<Phone, Phone> {
        val host = Phone("Host-Phone", File(root, "h").also { it.mkdirs() }, tuning, "", null)
        val guest = Phone("Guest-Phone", File(root, "g").also { it.mkdirs() }, tuning, "", null)
        cleanup.add { host.duplex.stop() }
        cleanup.add { guest.duplex.stop() }
        val port = freePort()
        host.duplex.startHost(port)
        host.link.await("host listening") { host.link.listening }
        guest.duplex.startGuest("127.0.0.1", port)
        for (p in listOf(host, guest)) {
            p.link.awaitReady(ChannelDirection.SEND)
            p.link.awaitReady(ChannelDirection.RECEIVE)
        }
        return host to guest
    }

    private fun runProbe(from: Phone, bytes: Long): ProbeResult? {
        val latch = CountDownLatch(1)
        val result = AtomicReference<ProbeResult?>(null)
        assertTrue("the test must start", from.duplex.probe(bytes) { result.set(it); latch.countDown() })
        assertTrue("the test must finish", latch.await(30, TimeUnit.SECONDS))
        return result.get()
    }

    // ---- wire ---------------------------------------------------------------------------------------

    @Test
    fun probeFramesSurviveTheWire() {
        assertEquals(Probe(7, 1_000_000), Probe.parse(Probe(7, 1_000_000).toFrame()))
        assertEquals(ProbeDone(7), ProbeDone.parse(ProbeDone(7).toFrame()))
    }

    @Test
    fun aHostileSizeIsRefused() {
        for (bad in listOf(0L, -1L, Protocol.MAX_PROBE_BYTES + 1, Long.MAX_VALUE)) {
            try {
                Probe.parse(Probe(1, bad).toFrame())
                fail("size $bad must be refused")
            } catch (_: ProtocolException) {
            }
        }
    }

    @Test
    fun theResultIsInMegabytesPerSecond() {
        assertEquals(10.0, ProbeResult(10_000_000, 1_000_000_000).megabytesPerSecond, 0.001)
        assertEquals(0.0, ProbeResult(10_000_000, 0).megabytesPerSecond, 0.0)
    }

    // ---- over a real link -------------------------------------------------------------------------------

    @Test
    fun theTestRunsAndLeavesNoTraceOnTheOtherPhone() {
        val (host, guest) = connected()
        val result = runProbe(guest, 16_000_000)
        assertNotNull(result)
        assertEquals(16_000_000L, result!!.bytes)
        assertTrue("measured ${result.megabytesPerSecond} MB/s", result.megabytesPerSecond > 1.0)
        assertTrue("nothing is stored", host.dir.walkTopDown().none { it.isFile && it.length() > 0 })
        assertTrue("no file appears in the list of received files", host.received.finished.isEmpty())
        assertTrue(guest.sent.finished.isEmpty())
    }

    @Test
    fun bothPhonesCanTestTheirOwnDirection() {
        val (host, guest) = connected()
        assertNotNull(runProbe(guest, 4_000_000))
        assertNotNull(runProbe(host, 4_000_000))
    }

    @Test
    fun theLinkWorksNormallyBeforeAndAfterATest() {
        val (host, guest) = connected()
        val before = RandomSource("before.bin", 1_000_000)
        val after = RandomSource("after.bin", 3_000_000)
        guest.duplex.send(listOf(before))
        guest.sent.awaitFinished(1)
        assertNotNull(runProbe(guest, 8_000_000))
        guest.duplex.send(listOf(after))
        guest.sent.awaitFinished(2)
        host.received.awaitFinished(2)
        assertEquals(before.sha256(), sha256(File(host.dir, "before.bin")))
        assertEquals(after.sha256(), sha256(File(host.dir, "after.bin")))
    }

    @Test
    fun aTestAskedWhileAFileIsSendingWaitsForIt() {
        val (host, guest) = connected()
        val big = RandomSource("big.bin", 6_000_000, throttleBytesPerSecond = 6_000_000)
        guest.duplex.send(listOf(big))
        val result = runProbe(guest, 2_000_000)
        assertNotNull(result)
        host.received.awaitFinished(1)
        assertEquals(big.sha256(), sha256(File(host.dir, "big.bin")))
    }

    @Test
    fun aPhoneThatDidNotSayItUnderstandsTheTestIsNeverSentOne() {
        val (host, guest) = connected()
        // pretend the other phone is a build from before the test existed (its HELLO had no such bit)
        val field = DuplexLink::class.java.getDeclaredField("sendPeerCaps")
        field.isAccessible = true
        field.setInt(guest.duplex, 0)
        assertFalse(guest.duplex.probe(1_000_000) { })
        // and the link is untouched
        val file = RandomSource("still-works.bin", 500_000)
        guest.duplex.send(listOf(file))
        guest.sent.awaitFinished(1)
        host.received.awaitFinished(1)
        assertEquals(file.sha256(), sha256(File(host.dir, "still-works.bin")))
    }

    @Test
    fun withoutAConnectionTheTestDoesNotStart() {
        val lonely = Phone("Lonely", File(root, "l").also { it.mkdirs() }, tuning, "", null)
        cleanup.add { lonely.duplex.stop() }
        assertFalse(lonely.duplex.probe(1_000_000) { })
    }

    @Test
    fun theTestFailsCleanlyWhenTheOtherPhoneGoes() {
        val (host, guest) = connected()
        val latch = CountDownLatch(1)
        val result = AtomicReference<ProbeResult?>(ProbeResult(1, 1))
        assertTrue(guest.duplex.probe(200_000_000) { result.set(it); latch.countDown() })
        Thread.sleep(50)
        host.duplex.stop()
        assertTrue(latch.await(30, TimeUnit.SECONDS))
        assertNull("a test that did not finish reports null", result.get())
    }
}
