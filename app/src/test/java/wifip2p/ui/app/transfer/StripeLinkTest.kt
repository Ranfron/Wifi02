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
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Big files over several connections, with the complete link around them: handshake, both channels,
 * resume, checksum, and old builds that know nothing about lanes. Real TCP sockets on 127.0.0.1.
 */
class StripeLinkTest {

    private val tuning = Tuning(
        chunkSize = 64 * 1024,
        queueDepth = 4,
        progressIntervalMs = 5,
        stallTimeoutMs = 5_000,
        admissionIdleMs = 600,
        unreachableAfterAttempts = 2,
        heartbeatIntervalMs = 200,
        deadAfterMs = 1_500,
        reconnectMinMs = 100,
        reconnectMaxMs = 500,
        maxLanes = 4,
        stripeMinBytes = 1L * 1024 * 1024,
        laneConnectTimeoutMs = 1_000,
        laneWaitMs = 3_000,
        stripeWindowChunks = 8,
        fastFileMaxBytes = 0 // the careful way is under test here; FastFilesTest covers the fast one
    )
    private val root: File = java.nio.file.Files.createTempDirectory("wfp2p-stripe").toFile()
    private val cleanup = ArrayList<() -> Unit>()

    @After
    fun tearDown() {
        cleanup.forEach { it() }
        root.deleteRecursively()
    }

    private fun lanes(
        t: Tuning = tuning,
        dialer: LaneDialer = PlainLaneDialer,
        local: LocalEndpoints = DirectLocalEndpoints
    ) = LaneSupport(LaneServer(t), dialer, local, allowLoopback = true)

    private fun phone(name: String, support: LaneSupport?, t: Tuning = tuning): Phone {
        val dir = File(root, name).also { it.mkdirs() }
        val p = Phone(name, dir, t, "", support)
        cleanup.add { p.duplex.stop() }
        return p
    }

    private fun connect(host: Phone, guest: Phone, hostPort: Int = freePort(), guestPort: Int = hostPort) {
        host.duplex.startHost(hostPort)
        host.link.await("host listening") { host.link.listening }
        guest.duplex.startGuest("127.0.0.1", guestPort)
        for (p in listOf(host, guest)) {
            p.link.awaitReady(ChannelDirection.SEND)
            p.link.awaitReady(ChannelDirection.RECEIVE)
        }
    }

    private fun connected(
        hostLanes: LaneSupport? = lanes(),
        guestLanes: LaneSupport? = lanes()
    ): Pair<Phone, Phone> {
        val host = phone("Host-Phone", hostLanes)
        val guest = phone("Guest-Phone", guestLanes)
        connect(host, guest)
        return host to guest
    }

    private fun verifyDelivered(from: Phone, to: Phone, files: List<RandomSource>) {
        from.sent.awaitFinished(files.size)
        to.received.awaitFinished(files.size)
        for (f in files) {
            val sent = from.sent.finished.first { it.name == f.name }
            assertEquals("sender state of ${f.name}: ${sent.message}", FileState.DONE, sent.state)
            val got = to.received.finished.first { it.name == f.name }
            assertEquals("receiver state of ${f.name}: ${got.message}", FileState.DONE, got.state)
            val stored = File(got.location!!)
            assertEquals("size of ${f.name}", f.size, stored.length())
            assertEquals("content of ${f.name}", f.sha256(), sha256(stored))
        }
    }

    // ---- the happy path ----------------------------------------------------------------------------

    @Test
    fun aBigFileArrivesBitPerfectOverFourConnections() {
        val hostLanes = lanes()
        val guestLanes = lanes()
        val (host, guest) = connected(hostLanes, guestLanes)
        val file = RandomSource("movie.bin", 12_000_000)
        assertTrue(guest.duplex.send(listOf(file)))
        verifyDelivered(guest, host, listOf(file))
        assertEquals("sender used the main connection and 3 lanes", 4, guestLanes.lastStripe?.lanes)
        assertEquals(true, guestLanes.lastStripe?.sending)
        assertEquals(4, hostLanes.lastStripe?.lanes)
        assertEquals(false, hostLanes.lastStripe?.sending)
        assertEquals(0, guestLanes.lastStripe?.usbLanes)
        assertTrue(host.store.partials().isEmpty())

        // both phones can say where the bytes went: it adds up to the file, over four connections
        for ((who, support, sending) in listOf(Triple("sender", guestLanes, true), Triple("receiver", hostLanes, false))) {
            val report = support.lastReport
            assertNotNull("$who has a report", report)
            assertEquals(sending, report!!.sending)
            assertEquals("$who: four connections", 4, report.lanes.size)
            assertEquals("$who: the bytes add up to the file", file.size, report.totalBytes)
            assertTrue("$who: more than one connection did work", report.lanes.count { it.bytes > 0 } >= 2)
            assertTrue(report.millis > 0)
        }
        assertTrue("the receiver measured its reorder window", hostLanes.lastReport!!.peakBufferedBytes > 0)
    }

    @Test
    fun theHostCanSendStripedToTheGuestToo() {
        val hostLanes = lanes()
        val guestLanes = lanes()
        val (host, guest) = connected(hostLanes, guestLanes)
        val file = RandomSource("down.bin", 9_000_001) // not a multiple of the chunk size
        assertTrue(host.duplex.send(listOf(file)))
        verifyDelivered(host, guest, listOf(file))
        assertEquals(4, hostLanes.lastStripe?.lanes)
        assertEquals(4, guestLanes.lastStripe?.lanes)
    }

    @Test
    fun bothDirectionsAtOnceBothStriped() {
        val (host, guest) = connected()
        val up = RandomSource("up.bin", 10_000_000, throttleBytesPerSecond = 25_000_000)
        val down = RandomSource("down.bin", 10_000_000, throttleBytesPerSecond = 25_000_000)
        guest.duplex.send(listOf(up))
        host.duplex.send(listOf(down))
        verifyDelivered(guest, host, listOf(up))
        verifyDelivered(host, guest, listOf(down))
    }

    @Test
    fun aMixedBatchKeepsItsOrderAndOnlyBigFilesAreStriped() {
        val hostLanes = lanes()
        val (host, guest) = connected(hostLanes, lanes())
        val events = CopyOnWriteArrayList<StripeInfo?>()
        hostLanes.onStripe = { events.add(it) }
        val files = listOf(
            RandomSource("small.bin", 100_000),
            RandomSource("big-1.bin", 6_000_000),
            RandomSource("empty.bin", 0),
            RandomSource("big-2.bin", 3_000_017),
            RandomSource("tiny.bin", 1),
            RandomSource("exactly-limit.bin", 1L * 1024 * 1024)
        )
        guest.duplex.send(files)
        verifyDelivered(guest, host, files)
        assertEquals("three files reach the limit: each started and ended a striped transfer", 6, events.size)
        assertEquals(listOf(true, false, true, false, true, false), events.map { it != null })
    }

    @Test
    fun smallFilesStayOnTheMainConnection() {
        val hostLanes = lanes()
        val guestLanes = lanes()
        val (host, guest) = connected(hostLanes, guestLanes)
        val file = RandomSource("note.bin", 900_000)
        guest.duplex.send(listOf(file))
        verifyDelivered(guest, host, listOf(file))
        assertNull(guestLanes.lastStripe)
        assertNull(hostLanes.lastStripe)
    }

    @Test
    fun maxLanesOneSwitchesStripingOff() {
        val off = tuning.copy(maxLanes = 1)
        val hostLanes = lanes(off)
        val guestLanes = lanes(off)
        val host = phone("Host-Phone", hostLanes, off)
        val guest = phone("Guest-Phone", guestLanes, off)
        connect(host, guest)
        val file = RandomSource("big.bin", 4_000_000)
        guest.duplex.send(listOf(file))
        verifyDelivered(guest, host, listOf(file))
        assertNull(guestLanes.lastStripe)
    }

    // ---- compatibility with builds that know nothing about lanes -----------------------------------

    @Test
    fun aPhoneWithoutLanesStillExchangesBigFilesBothWays() {
        val guestLanes = lanes()
        val (host, guest) = connected(hostLanes = null, guestLanes = guestLanes)
        val up = RandomSource("up.bin", 5_000_000)
        val down = RandomSource("down.bin", 5_000_000)
        guest.duplex.send(listOf(up))
        host.duplex.send(listOf(down))
        verifyDelivered(guest, host, listOf(up))
        verifyDelivered(host, guest, listOf(down))
        assertNull("one side cannot stripe, so nobody does", guestLanes.lastStripe)
    }

    @Test
    fun theOtherWayRoundToo() {
        val hostLanes = lanes()
        val (host, guest) = connected(hostLanes = hostLanes, guestLanes = null)
        val up = RandomSource("up.bin", 5_000_000)
        val down = RandomSource("down.bin", 5_000_000)
        guest.duplex.send(listOf(up))
        host.duplex.send(listOf(down))
        verifyDelivered(guest, host, listOf(up))
        verifyDelivered(host, guest, listOf(down))
        assertNull(hostLanes.lastStripe)
    }

    // ---- when lanes cannot be opened ---------------------------------------------------------------

    @Test
    fun ifNoLaneCanBeOpenedTheFileGoesOverTheMainConnection() {
        val dials = AtomicInteger()
        val failing = LaneDialer { _, _ ->
            dials.incrementAndGet()
            throw IOException("network is unreachable")
        }
        val guestLanes = lanes(dialer = failing)
        val (host, guest) = connected(lanes(), guestLanes)
        val first = RandomSource("first.bin", 5_000_000)
        val second = RandomSource("second.bin", 5_000_000)
        guest.duplex.send(listOf(first))
        verifyDelivered(guest, host, listOf(first))
        val dialsForFirst = dials.get()
        assertTrue("it tried", dialsForFirst > 0)
        assertNull(guestLanes.lastStripe)

        // the failure is remembered: the next big file does not wait for new timeouts
        guest.duplex.send(listOf(second))
        guest.sent.awaitFinished(2)
        host.received.awaitFinished(2)
        assertEquals(FileState.DONE, guest.sent.finished.last().state)
        assertEquals(second.sha256(), sha256(File(host.dir, "second.bin")))
        assertEquals("no new attempts during the cool-down", dialsForFirst, dials.get())
    }

    @Test
    fun laneThatConnectsToTheWrongPlaceIsJustSkipped() {
        // one of three endpoints is dead: the others carry the file
        val dialed = Collections.synchronizedList(ArrayList<LaneEndpoint>())
        val flaky = LaneDialer { endpoint, timeout ->
            dialed.add(endpoint)
            if (dialed.size == 2) throw IOException("refused")
            PlainLaneDialer.connect(endpoint, timeout)
        }
        val guestLanes = lanes(dialer = flaky)
        val (host, guest) = connected(lanes(), guestLanes)
        val file = RandomSource("big.bin", 6_000_000)
        guest.duplex.send(listOf(file))
        verifyDelivered(guest, host, listOf(file))
        assertEquals("main + two of the three lanes", 3, guestLanes.lastStripe?.lanes)
    }

    // ---- the cable ---------------------------------------------------------------------------------

    @Test
    fun aUsbAddressGetsItsShareOfTheLanes() {
        val dialed = Collections.synchronizedList(ArrayList<LaneEndpoint>())
        val recording = LaneDialer { endpoint, timeout ->
            dialed.add(endpoint)
            PlainLaneDialer.connect(endpoint, timeout)
        }
        // This phone is reachable over the link (127.0.0.1) and over "the cable" (127.0.0.2).
        val withCable = LocalEndpoints { main, port ->
            DirectLocalEndpoints.endpoints(main, port) + LaneEndpoint("127.0.0.2", port, LaneKind.USB)
        }
        val hostLanes = lanes(local = withCable)
        val guestLanes = lanes(dialer = recording)
        val (host, guest) = connected(hostLanes, guestLanes)
        val file = RandomSource("big.bin", 10_000_000)
        guest.duplex.send(listOf(file))
        verifyDelivered(guest, host, listOf(file))

        assertEquals(3, dialed.size)
        assertEquals("two of three extra lanes use the cable", 2, dialed.count { it.kind == LaneKind.USB })
        assertEquals(2, guestLanes.lastStripe?.usbLanes)
        assertEquals("the receiver sees the same lanes arrive on its cable address", 2, hostLanes.lastStripe?.usbLanes)
        // the report tells the cable apart from the link, on both phones
        assertEquals(2, guestLanes.lastReport!!.lanes.count { it.kind == LaneKind.USB })
        assertEquals(2, hostLanes.lastReport!!.lanes.count { it.kind == LaneKind.USB })
        assertEquals(LaneKind.DIRECT, hostLanes.lastReport!!.lanes[0].kind)
        assertEquals(file.size, hostLanes.lastReport!!.totalBytes)
    }

    @Test
    fun ifTheCableIsNotReachableTheOtherLanesStillWork() {
        val usbDown = LaneDialer { endpoint, timeout ->
            if (endpoint.kind == LaneKind.USB) throw IOException("no route to host")
            PlainLaneDialer.connect(endpoint, timeout)
        }
        val withCable = LocalEndpoints { main, port ->
            DirectLocalEndpoints.endpoints(main, port) + LaneEndpoint("127.0.0.2", port, LaneKind.USB)
        }
        val guestLanes = lanes(dialer = usbDown)
        val (host, guest) = connected(lanes(local = withCable), guestLanes)
        val file = RandomSource("big.bin", 8_000_000)
        guest.duplex.send(listOf(file))
        verifyDelivered(guest, host, listOf(file))
        assertEquals("main + the one direct lane", 2, guestLanes.lastStripe?.lanes)
        assertEquals(0, guestLanes.lastStripe?.usbLanes)
    }

    @Test
    fun theSenderNeverDialsAddressesOutsideTheLocalNetwork() {
        val dialed = Collections.synchronizedList(ArrayList<LaneEndpoint>())
        val recording = LaneDialer { endpoint, timeout ->
            dialed.add(endpoint)
            PlainLaneDialer.connect(endpoint, timeout)
        }
        val hostile = LocalEndpoints { main, port ->
            DirectLocalEndpoints.endpoints(main, port) +
                    listOf(LaneEndpoint("8.8.8.8", 443, LaneKind.USB), LaneEndpoint("evil.example", 80, LaneKind.LAN))
        }
        val guestLanes = lanes(dialer = recording)
        val (host, guest) = connected(lanes(local = hostile), guestLanes)
        val file = RandomSource("big.bin", 6_000_000)
        guest.duplex.send(listOf(file))
        verifyDelivered(guest, host, listOf(file))
        assertTrue(dialed.none { it.host == "8.8.8.8" || it.host == "evil.example" })
    }

    // ---- things that go wrong in the middle --------------------------------------------------------

    @Test
    fun aLaneThatBreaksMidFileInterruptsItAndTheRestResumesOnOneConnection() {
        val stripes = CopyOnWriteArrayList<StripeInfo?>()
        val killedOnce = AtomicInteger()
        val killer = LaneDialer { endpoint, timeout ->
            val socket = PlainLaneDialer.connect(endpoint, timeout)
            if (killedOnce.getAndIncrement() == 0) {
                Thread { Thread.sleep(500); try { socket.close() } catch (_: IOException) {} }.start()
            }
            socket
        }
        val guestLanes = lanes(dialer = killer)
        guestLanes.onStripe = { stripes.add(it) }
        val (host, guest) = connected(lanes(), guestLanes)
        val file = RandomSource("big.bin", 16_000_000, throttleBytesPerSecond = 8_000_000, key = "big-key")
        guest.duplex.send(listOf(file))
        guest.sent.awaitState("big.bin", FileState.INTERRUPTED)
        host.received.await("partial kept", 10_000) { host.store.partials().isNotEmpty() }
        val stored = host.store.partials().single().stored
        assertTrue("part of the file is stored: $stored", stored in 1 until file.size)

        guest.link.awaitReady(ChannelDirection.SEND, count = 2)
        host.link.awaitReady(ChannelDirection.RECEIVE, count = 2)
        assertTrue(guest.duplex.send(listOf(file)))
        guest.sent.awaitFinished(2)
        host.received.awaitFinished(2)
        assertEquals(FileState.DONE, guest.sent.finished.last().state)
        assertEquals(file.sha256(), sha256(File(host.dir, "big.bin")))
        assertEquals("the retry did not stripe again during the cool-down", 2, stripes.size) // start + end of the first
        assertTrue(host.store.partials().isEmpty())
    }

    @Test
    fun cuttingTheMainLinkMidStripeResumesFromTheStoredPrefix() {
        val port = freePort()
        val host = phone("Host-Phone", lanes())
        val guest = phone("Guest-Phone", lanes())
        host.duplex.startHost(port)
        host.link.await("host listening") { host.link.listening }
        val proxy = CuttableProxy(port)
        cleanup.add { proxy.close() }
        guest.duplex.startGuest("127.0.0.1", proxy.port)
        for (p in listOf(host, guest)) {
            p.link.awaitReady(ChannelDirection.SEND)
            p.link.awaitReady(ChannelDirection.RECEIVE)
        }

        val file = RandomSource("big.bin", 20_000_000, throttleBytesPerSecond = 10_000_000, key = "big-key")
        guest.duplex.send(listOf(file))
        host.received.await("first part stored", 15_000) { host.store.partials().any { it.stored > 2_000_000 } }
        proxy.cutAll()
        guest.sent.awaitState("big.bin", FileState.INTERRUPTED)
        host.received.await("partial kept", 10_000) { host.store.partials().isNotEmpty() }
        val stored = host.store.partials().single().stored
        assertTrue(stored in 1 until file.size)

        guest.link.awaitReady(ChannelDirection.SEND, count = 2)
        host.link.awaitReady(ChannelDirection.RECEIVE, count = 2)
        val before = guest.sent.progress.size
        assertTrue(guest.duplex.send(listOf(file)))
        guest.sent.awaitFinished(2)
        host.received.awaitFinished(2)
        assertEquals(FileState.DONE, guest.sent.finished.last().state)
        val firstOfResume = guest.sent.progress.subList(before, guest.sent.progress.size).first()
        assertTrue("resumed at ${firstOfResume.fileBytes}, stored $stored", firstOfResume.fileBytes >= stored)
        assertEquals(file.sha256(), sha256(File(host.dir, "big.bin")))
        assertTrue(host.store.partials().isEmpty())
    }

    /** After an interruption: both channels come back, the file is sent again, and it must resume (not start over). */
    private fun resumeAndVerify(host: Phone, guest: Phone, file: RandomSource, storedBefore: Long) {
        guest.link.awaitReady(ChannelDirection.SEND, count = 2)
        host.link.awaitReady(ChannelDirection.RECEIVE, count = 2)
        val before = guest.sent.progress.size
        assertTrue(guest.duplex.send(listOf(file)))
        guest.sent.awaitFinished(2)
        host.received.awaitFinished(2)
        assertEquals(guest.sent.finished.last().message, FileState.DONE, guest.sent.finished.last().state)
        val firstOfResume = guest.sent.progress.subList(before, guest.sent.progress.size).first()
        assertTrue("resumed at ${firstOfResume.fileBytes}, verified part was $storedBefore", firstOfResume.fileBytes >= storedBefore)
        assertEquals(file.sha256(), sha256(File(host.dir, file.name)))
        assertTrue(host.store.partials().isEmpty())
    }

    @Test
    fun aBitFlippedOnALaneStopsAtThatChunkAndTheFileResumesFromTheVerifiedPart() {
        val proxies = ArrayList<CorruptingProxy>()
        val stripes = CopyOnWriteArrayList<StripeInfo?>()
        val damaging = LaneDialer { endpoint, timeout ->
            if (proxies.isEmpty()) {
                // the first lane goes through a proxy that flips one bit inside the file data
                val proxy = CorruptingProxy(endpoint.port, flipAtByte = 300_000)
                proxies.add(proxy)
                cleanup.add { proxy.close() }
                PlainLaneDialer.connect(LaneEndpoint("127.0.0.1", proxy.port, endpoint.kind), timeout)
            } else {
                PlainLaneDialer.connect(endpoint, timeout)
            }
        }
        val guestLanes = lanes(dialer = damaging)
        guestLanes.onStripe = { stripes.add(it) }
        val (host, guest) = connected(lanes(), guestLanes)
        val file = RandomSource("damaged.bin", 12_000_000, throttleBytesPerSecond = 20_000_000, key = "damaged-key")
        guest.duplex.send(listOf(file))
        guest.sent.awaitState("damaged.bin", FileState.INTERRUPTED)
        host.received.await("verified part kept", 10_000) { host.store.partials().isNotEmpty() }
        val stored = host.store.partials().single().stored
        assertTrue("the data before the damaged chunk is kept: $stored", stored in 1 until file.size)
        val receiverSaw = host.received.finished.first { it.name == "damaged.bin" }
        assertEquals(FileState.INTERRUPTED, receiverSaw.state)
        assertTrue(receiverSaw.message!!, receiverSaw.message!!.contains("Damaged data"))

        resumeAndVerify(host, guest, file, stored)
        assertEquals("the retry stayed off the lane that delivered damaged data", 2, stripes.size)
    }

    @Test
    fun aBitFlippedOnTheMainConnectionIsHealedToo() {
        val port = freePort()
        val host = phone("Host-Phone", lanes())
        val guest = phone("Guest-Phone", lanes())
        host.duplex.startHost(port)
        host.link.await("host listening") { host.link.listening }
        val proxy = CorruptingProxy(port, flipAtByte = 1_000_000, once = true) // a one-off glitch
        cleanup.add { proxy.close() }
        guest.duplex.startGuest("127.0.0.1", proxy.port)
        for (p in listOf(host, guest)) {
            p.link.awaitReady(ChannelDirection.SEND)
            p.link.awaitReady(ChannelDirection.RECEIVE)
        }
        val file = RandomSource("glitch.bin", 12_000_000, throttleBytesPerSecond = 20_000_000, key = "glitch-key")
        guest.duplex.send(listOf(file))
        guest.sent.awaitState("glitch.bin", FileState.INTERRUPTED)
        host.received.await("verified part kept", 10_000) { host.store.partials().isNotEmpty() }
        val stored = host.store.partials().single().stored
        assertTrue("stored $stored", stored in 1 until file.size)
        resumeAndVerify(host, guest, file, stored)
    }

    @Test
    fun aBigFileOnASingleConnectionIsVerifiedAndHealedToo() {
        // Turbo with one connection only: no extra lane, but the file still travels as verified records.
        val single = tuning.copy(maxLanes = 1)
        val hostLanes = lanes(single)
        val guestLanes = lanes(single)
        val port = freePort()
        val host = phone("Host-Phone", hostLanes, single)
        val guest = phone("Guest-Phone", guestLanes, single)
        host.duplex.startHost(port)
        host.link.await("host listening") { host.link.listening }
        val proxy = CorruptingProxy(port, flipAtByte = 700_000, once = true)
        cleanup.add { proxy.close() }
        guest.duplex.startGuest("127.0.0.1", proxy.port)
        for (p in listOf(host, guest)) {
            p.link.awaitReady(ChannelDirection.SEND)
            p.link.awaitReady(ChannelDirection.RECEIVE)
        }
        val file = RandomSource("single.bin", 4_000_000, throttleBytesPerSecond = 10_000_000, key = "single-key")
        guest.duplex.send(listOf(file))
        guest.sent.awaitState("single.bin", FileState.INTERRUPTED)
        host.received.await("verified part kept", 10_000) { host.store.partials().isNotEmpty() }
        val stored = host.store.partials().single().stored
        assertTrue("stored $stored", stored in 1 until file.size)
        resumeAndVerify(host, guest, file, stored)
        assertNull("no extra connection was ever opened", guestLanes.lastStripe)
    }

    @Test
    fun aCleanBigFileOnASingleConnectionStillArrivesBitPerfect() {
        val single = tuning.copy(maxLanes = 1)
        val host = phone("Host-Phone", lanes(single), single)
        val guest = phone("Guest-Phone", lanes(single), single)
        connect(host, guest)
        val file = RandomSource("one.bin", 5_000_017)
        guest.duplex.send(listOf(file))
        verifyDelivered(guest, host, listOf(file))
    }

    @Test
    fun aStrangerCannotJoinOrDisturbAStripedTransfer() {
        val hostLanes = lanes()
        val (host, guest) = connected(hostLanes, lanes())
        val file = RandomSource("big.bin", 12_000_000, throttleBytesPerSecond = 12_000_000)
        guest.duplex.send(listOf(file))
        host.received.await("transfer running", 10_000) { host.received.progress.any { it.fileBytes > 1_000_000 } }
        // somebody on the same network tries the lane port with a made-up token
        val refused = try {
            LaneClient.open(
                PlainLaneDialer, LaneEndpoint("127.0.0.1", hostLanes.server.port, LaneKind.DIRECT),
                LaneTokens.create(), 1, tuning
            ).close()
            false
        } catch (_: IOException) {
            true
        }
        assertTrue(refused)
        verifyDelivered(guest, host, listOf(file))
    }

    @Test
    fun theLanePortOpensOnlyForTheLifetimeOfTheLink() {
        val hostLanes = lanes()
        val (host, _) = connected(hostLanes, lanes())
        val port = hostLanes.server.port
        assertTrue(port > 0)
        host.duplex.stop()
        Thread.sleep(200)
        val stillOpen = try {
            Socket("127.0.0.1", port).use { true }
        } catch (_: IOException) {
            false
        }
        assertFalse("the listener must be gone after stop()", stillOpen)
        assertNotNull(hostLanes)
    }
}
