package wifip2p.ui.app.transfer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.net.InetAddress

/**
 * Small files without a question per file ([Protocol.CAP_FAST_FILES]): the sender announces a file and sends it at once,
 * does not wait for START or ACK before the next one, and the receiver swallows what it does not need. Real sockets on
 * 127.0.0.1, a latency proxy for the round trip of a real Wi-Fi, and the careful path as the reference.
 */
class FastFilesTest {

    private fun tuningWith(fast: Long = 8L * 1024 * 1024, window: Int = 64) = Tuning(
        chunkSize = 64 * 1024, queueDepth = 4, progressIntervalMs = 5, stallTimeoutMs = 5_000, admissionIdleMs = 600,
        unreachableAfterAttempts = 2, heartbeatIntervalMs = 200, deadAfterMs = 1_500, reconnectMinMs = 100,
        reconnectMaxMs = 500, fastFileMaxBytes = fast, fastWindowFiles = window
    )

    private val root: File = java.nio.file.Files.createTempDirectory("wfp2p-fast").toFile()
    private val cleanup = ArrayList<() -> Unit>()
    private val token = "abcdefghjkmnpqrs"

    @After
    fun tearDown() {
        cleanup.forEach { it() }
        root.deleteRecursively()
    }

    private fun phone(name: String, tuning: Tuning): Phone {
        val p = Phone(name, File(root, name).also { it.mkdirs() }, tuning, "", null)
        cleanup.add { p.duplex.stop() }
        return p
    }

    private fun connect(host: Phone, guest: Phone, rttMs: Long = 0, viaProxy: ((Int) -> Int)? = null) {
        host.duplex.accessToken = token
        host.duplex.strictToken = true
        guest.duplex.guestToken = token
        val port = freePort()
        host.duplex.startHost(port)
        host.link.await("host listening") { host.link.listening }
        var guestPort = port
        if (rttMs > 0) {
            val proxy = DelayProxy(port, rttMs / 2)
            cleanup.add { proxy.close() }
            guestPort = proxy.port
        }
        if (viaProxy != null) guestPort = viaProxy(port)
        guest.duplex.startGuest("127.0.0.1", guestPort)
        for (p in listOf(host, guest)) {
            p.link.awaitReady(ChannelDirection.SEND)
            p.link.awaitReady(ChannelDirection.RECEIVE)
        }
    }

    private fun pair(rttMs: Long = 0, hostTuning: Tuning = tuningWith(), guestTuning: Tuning = tuningWith()): Pair<Phone, Phone> {
        val host = phone("Host-Phone", hostTuning)
        val guest = phone("Guest-Phone", guestTuning)
        connect(host, guest, rttMs)
        return host to guest
    }

    private fun checkAll(from: Phone, to: Phone, files: List<RandomSource>) {
        from.sent.awaitFinished(files.size, 60_000)
        to.received.awaitFinished(files.size, 60_000)
        for (f in files) {
            val sent = from.sent.finished.first { it.name == f.name }
            assertEquals("sender ${f.name}: ${sent.message}", FileState.DONE, sent.state)
            val got = to.received.finished.first { it.name == f.name }
            assertEquals("receiver ${f.name}: ${got.message}", FileState.DONE, got.state)
            assertEquals("content of ${f.name}", f.sha256(), sha256(File(got.location!!)))
        }
    }

    // ---- the header ----------------------------------------------------------------------------------

    @Test
    fun theFlagTravelsInTheHeaderAndAnOldHeaderHasNone() {
        val fast = FileHeader(3, "a.jpg", 10, "image/jpeg", 5, "k", optimistic = true)
        assertTrue(FileHeader.parse(fast.toFrame()).optimistic)
        val plain = FileHeader(3, "a.jpg", 10, "image/jpeg", 5, "k")
        assertFalse(FileHeader.parse(plain.toFrame()).optimistic)
        // without the flag the frame is byte for byte what builds before this feature send and expect
        assertEquals(plain.toFrame().payload.size + 1, fast.toFrame().payload.size)
        assertTrue(Protocol.supportsFastFiles(Protocol.CAP_FAST_FILES or Protocol.CAP_PROBE))
        assertFalse(Protocol.supportsFastFiles(Protocol.CAP_PROBE or Protocol.CAP_LANES))
    }

    // ---- content ---------------------------------------------------------------------------------------

    @Test
    fun manyFilesOfEverySizeArriveIntactInBothDirections() {
        val (host, guest) = pair()
        val sizes = listOf(0L, 1L, 1_000L, 65_535L, 65_536L, 65_537L, 200_000L, 3_000_001L)
        val up = (0 until 60).map { RandomSource("up-$it.bin", sizes[it % sizes.size]) }
        val down = (0 until 40).map { RandomSource("down-$it.bin", sizes[(it * 3) % sizes.size]) }
        assertTrue(guest.duplex.send(up))
        assertTrue(host.duplex.send(down))
        checkAll(guest, host, up)
        checkAll(host, guest, down)
    }

    @Test
    fun theWindowOfUnconfirmedFilesIsRespected() {
        val tiny = tuningWith(window = 3)
        val (host, guest) = pair(hostTuning = tiny, guestTuning = tiny)
        val files = (0 until 80).map { RandomSource("w-$it.bin", 10_000L + it) }
        guest.duplex.send(files)
        checkAll(guest, host, files)
    }

    @Test
    fun aBatchWithABigFileInTheMiddleKeepsItsOrderAndIntegrity() {
        // with no lanes a 9 MB file is bigger than fastFileMaxBytes (8 MB): the careful way, between fast ones
        val (host, guest) = pair()
        val files = listOf(
            RandomSource("a-small.bin", 100_000), RandomSource("b-small.bin", 2_000_000),
            RandomSource("c-big.bin", 9_000_017), RandomSource("d-small.bin", 50_000), RandomSource("e-small.bin", 0)
        )
        guest.duplex.send(files)
        checkAll(guest, host, files)
        assertEquals(files.map { it.name }, guest.sent.finished.map { it.name })
    }

    // ---- speed -----------------------------------------------------------------------------------------

    private fun seconds(rtt: Long, fast: Boolean, files: Int): Double {
        val t = tuningWith(fast = if (fast) 8L * 1024 * 1024 else 0)
        val host = phone("H-$fast", t)
        val guest = phone("G-$fast", t)
        connect(host, guest, rttMs = rtt)
        val list = (0 until files).map { RandomSource("s-$it.bin", 20_000L) }
        val start = System.nanoTime()
        guest.duplex.send(list)
        guest.sent.awaitFinished(files, 120_000)
        host.received.awaitFinished(files, 120_000)
        return (System.nanoTime() - start) / 1e9
    }

    @Test
    fun onALinkWithARoundTripTheFastWayIsMuchFaster() {
        val careful = seconds(rtt = 20, fast = false, files = 40)
        val fast = seconds(rtt = 20, fast = true, files = 40)
        println("FASTFILES 40 files @ RTT 20 ms: careful %.2f s, fast %.2f s".format(careful, fast))
        assertTrue("careful $careful s vs fast $fast s", fast < careful * 0.5)
    }

    // ---- compatibility ---------------------------------------------------------------------------------

    @Test
    fun aReceiverWithoutTheFeatureGetsTheCarefulWay() {
        // the host does not advertise the capability (fast disabled): the guest must not send optimistic files
        val (host, guest) = pair(hostTuning = tuningWith(fast = 0), guestTuning = tuningWith())
        val files = (0 until 20).map { RandomSource("c-$it.bin", 30_000L + it) }
        guest.duplex.send(files)
        checkAll(guest, host, files)
    }

    @Test
    fun aSenderWithoutTheFeatureStillWorksWithAFastReceiver() {
        val (host, guest) = pair(hostTuning = tuningWith(), guestTuning = tuningWith(fast = 0))
        val files = (0 until 20).map { RandomSource("o-$it.bin", 30_000L + it) }
        guest.duplex.send(files)
        checkAll(guest, host, files)
    }

    // ---- what the receiver says no / yes to --------------------------------------------------------------

    @Test
    fun aFileThatIsAlreadySavedIsSwallowedAndTheNextOneIsFine() {
        val (host, guest) = pair()
        val first = RandomSource("same.bin", 300_000, key = "same-key")
        guest.duplex.send(listOf(first))
        checkAll(guest, host, listOf(first))
        // the same file again (the receiver has it) followed by new ones, in one batch
        val again = RandomSource("same.bin", 300_000, key = "same-key")
        val next = (0 until 5).map { RandomSource("next-$it.bin", 100_000L + it) }
        guest.duplex.send(listOf(again) + next)
        guest.sent.awaitFinished(1 + 1 + next.size, 30_000)
        host.received.awaitFinished(1 + next.size, 30_000)
        val sentAgain = guest.sent.finished.filter { it.name == "same.bin" }.last()
        assertEquals(FileState.DONE, sentAgain.state)
        for (n in next) {
            val got = host.received.finished.first { it.name == n.name }
            assertEquals(FileState.DONE, got.state)
            assertEquals(n.sha256(), sha256(File(got.location!!)))
        }
    }

    @Test
    fun aRefusedBatchKeepsTheConnectionInSyncForTheNextOne() {
        val (host, guest) = pair()
        host.store.failOpen = "disk is read-only"
        val refused = (0 until 4).map { RandomSource("no-$it.bin", 150_000L) }
        guest.duplex.send(refused)
        guest.sent.awaitFinished(4, 30_000)
        for (r in refused) {
            val s = guest.sent.finished.first { it.name == r.name }
            assertEquals(FileState.FAILED, s.state)
            assertTrue(s.message.orEmpty(), s.message.orEmpty().contains("read-only"))
        }
        host.store.failOpen = null
        val ok = (0 until 3).map { RandomSource("yes-$it.bin", 150_000L) }
        guest.duplex.send(ok)
        guest.sent.awaitFinished(7, 30_000)
        host.received.awaitFinished(7, 30_000)
        for (o in ok) {
            val got = host.received.finished.first { it.name == o.name }
            assertEquals(FileState.DONE, got.state)
            assertEquals(o.sha256(), sha256(File(got.location!!)))
        }
    }

    @Test
    fun aStoredPartOfAFileIsSkippedNotStoredTwice() {
        val (host, guest) = pair()
        val file = RandomSource("resume.bin", 700_000, key = "resume-key")
        // an earlier, cut transfer left the first 200 000 bytes on the receiver
        val firstBytes = ByteArray(200_000).also { file.open().use { s -> FrameIO.readUpTo(s, it, it.size) } }
        val opened = host.store.inner.open("resume-key", "resume.bin", file.size, file.mimeType, file.lastModified)
        val partial = (opened as Opened.Receiving).file
        partial.stream.write(firstBytes)
        partial.suspend()
        assertEquals(1, host.store.partials().size)

        guest.duplex.send(listOf(file))
        checkAll(guest, host, listOf(file))
        assertEquals(0, host.store.partials().size)
    }

    // ---- what goes wrong ---------------------------------------------------------------------------------

    @Test
    fun aDamagedFileFailsAloneAndTheRestOfTheBatchIsFine() {
        val host = phone("Host-Phone", tuningWith())
        val guest = phone("Guest-Phone", tuningWith())
        // flip a bit somewhere in the 4th file of ten (each 100 000 bytes, plus small headers)
        val proxyHolder = arrayOfNulls<CorruptingProxy>(1)
        connect(host, guest) { port ->
            CorruptingProxy(port, flipAtByte = 3 * 100_300L + 50_000, once = true).also {
                proxyHolder[0] = it
                cleanup.add { it.close() }
            }.port
        }
        val files = (0 until 10).map { RandomSource("d-$it.bin", 100_000L) }
        guest.duplex.send(files)
        guest.sent.awaitFinished(10, 30_000)
        host.received.awaitFinished(10, 30_000)
        val failed = files.filter { f -> guest.sent.finished.first { it.name == f.name }.state == FileState.FAILED }
        assertEquals("exactly one file is damaged", 1, failed.size)
        for (f in files - failed.toSet()) {
            val got = host.received.finished.first { it.name == f.name }
            assertEquals(FileState.DONE, got.state)
            assertEquals(f.sha256(), sha256(File(got.location!!)))
        }
    }

    @Test
    fun anUnreadableFileFailsAloneAndAShortSourceIsFlaggedIncomplete() {
        val (host, guest) = pair()
        val shortSource = object : SendSource {
            override val name = "short.bin"
            override val size = 500_000L
            override val mimeType = "application/octet-stream"
            override val lastModified = 0L
            override fun open(): InputStream = ByteArray(120_000) { it.toByte() }.inputStream() // promises 500 000
        }
        val good1 = RandomSource("good-1.bin", 90_000)
        val bad = RandomSource("unreadable.bin", 90_000, failOpen = true)
        val good2 = RandomSource("good-2.bin", 90_000)
        guest.duplex.send(listOf(good1, bad, shortSource, good2))
        guest.sent.awaitFinished(4, 30_000)
        assertEquals(FileState.DONE, guest.sent.finished.first { it.name == "good-1.bin" }.state)
        assertEquals(FileState.FAILED, guest.sent.finished.first { it.name == "unreadable.bin" }.state)
        assertEquals(FileState.FAILED, guest.sent.finished.first { it.name == "short.bin" }.state)
        assertEquals(FileState.DONE, guest.sent.finished.first { it.name == "good-2.bin" }.state)
        host.received.awaitFinished(3, 30_000)
        for (g in listOf(good1, good2)) {
            val got = host.received.finished.first { it.name == g.name }
            assertEquals(g.sha256(), sha256(File(got.location!!)))
        }
        assertTrue(host.received.finished.none { it.name == "short.bin" && it.state == FileState.DONE })
    }

    @Test
    fun aStorageThatBreaksMidFileFailsThatFileOnly() {
        val (host, guest) = pair()
        host.store.writeFailuresLeft = 1
        host.store.writeFailAfter = 20_000
        val files = (0 until 4).map { RandomSource("w-$it.bin", 100_000L) }
        guest.duplex.send(files)
        guest.sent.awaitFinished(4, 30_000)
        val states = files.map { f -> guest.sent.finished.first { it.name == f.name }.state }
        assertEquals(1, states.count { it == FileState.FAILED })
        assertEquals(3, states.count { it == FileState.DONE })
    }

    @Test
    fun aCutLinkLeavesNoFalseDoneAndTheFilesGoThroughOnTheNextLink() {
        val host = phone("Host-Phone", tuningWith())
        val guest = phone("Guest-Phone", tuningWith())
        val cutter = CuttingProxy()
        connect(host, guest) { port -> cutter.start(port).also { cleanup.add { cutter.close() } } }
        val files = (0 until 30).map { RandomSource("cut-$it.bin", 400_000L, key = "cut-key-$it") }
        guest.duplex.send(files)
        // let a few files through, then the link dies
        host.received.await("some files arrived", 20_000) { host.received.finished.size >= 5 }
        cutter.cut()
        guest.sent.awaitFinished(30, 30_000)
        // nothing is reported DONE on the sender unless the receiver really has the file
        for (f in files) {
            val s = guest.sent.finished.first { it.name == f.name }
            if (s.state == FileState.DONE) {
                val got = host.received.finished.firstOrNull { it.name == f.name && it.state == FileState.DONE }
                assertNotNull("sender says ${f.name} is done, the receiver has no such file", got)
                assertEquals(f.sha256(), sha256(File(got!!.location!!)))
            } else {
                assertEquals(f.name, FileState.INTERRUPTED, s.state)
            }
        }
        assertTrue("the cut must have interrupted something", guest.sent.finished.any { it.state == FileState.INTERRUPTED })
        // a later link: the files that are not there yet are sent, those that are there are not stored twice
        cutter.heal()
        guest.link.await("reconnected", 20_000) { guest.link.readyCount(ChannelDirection.SEND) >= 2 }
        val rest = files.filter { f -> guest.sent.finished.first { it.name == f.name }.state != FileState.DONE }
            .map { RandomSource(it.name, it.size, key = "cut-key-" + it.name.removePrefix("cut-").removeSuffix(".bin")) }
        guest.sent.finished.clear()
        guest.duplex.send(rest)
        guest.sent.awaitFinished(rest.size, 60_000)
        for (f in files) {
            val got = host.received.finished.last { it.name == f.name && (it.state == FileState.DONE) }
            assertEquals(f.sha256(), sha256(File(got.location!!)))
        }
    }
}

/** A proxy that can be cut (all connections die) and healed (new connections work again). */
class CuttingProxy : java.io.Closeable {
    private var server: java.net.ServerSocket? = null
    private val sockets = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()

    @Volatile
    private var cutOff = false

    @Volatile
    private var closed = false

    @Volatile
    private var target = 0

    fun start(targetPort: Int): Int {
        target = targetPort
        val s = java.net.ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = s
        val t = Thread {
            try {
                while (!closed) {
                    val client = s.accept()
                    if (cutOff) {
                        client.close()
                        continue
                    }
                    val upstream = java.net.Socket("127.0.0.1", target)
                    sockets.add(client)
                    sockets.add(upstream)
                    pump(client, upstream)
                    pump(upstream, client)
                }
            } catch (_: Exception) {
            }
        }
        t.isDaemon = true
        t.start()
        return s.localPort
    }

    private fun pump(from: java.net.Socket, to: java.net.Socket) {
        val t = Thread {
            try {
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val n = from.getInputStream().read(buf)
                    if (n < 0) break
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

    fun cut() {
        cutOff = true
        sockets.forEach { try { it.close() } catch (_: Exception) {} }
        sockets.clear()
    }

    fun heal() {
        cutOff = false
    }

    override fun close() {
        closed = true
        cut()
        try { server?.close() } catch (_: Exception) {}
    }
}
