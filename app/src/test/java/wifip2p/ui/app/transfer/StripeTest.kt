package wifip2p.ui.app.transfer

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.Socket
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger

/** The lane machinery without the link around it: planner, wire format, reordering, writer pool, lane listener. */
class StripeTest {

    private val cleanup = ArrayList<() -> Unit>()

    @After
    fun tearDown() = cleanup.forEach { it() }

    private fun bytes(size: Int, seed: Long = 7): ByteArray = ByteArray(size).also { Random(seed).nextBytes(it) }

    private fun record(offset: Long, data: ByteArray, from: Int, to: Int): ByteArray {
        val out = ByteArrayOutputStream()
        StripeIO.writeRecord(out, offset, data.copyOfRange(from, to), to - from)
        return out.toByteArray()
    }

    private fun end(): ByteArray = ByteArrayOutputStream().also { StripeIO.writeEnd(it) }.toByteArray()

    private fun reader(
        inputs: List<InputStream>,
        start: Long,
        end: Long,
        window: Long = 1L shl 20,
        stall: Long = 3_000
    ) = StripeReader(inputs, start, end, window, stall, "test-stripe").also { it.start() }

    private fun readAll(r: StripeReader, size: Int, chunk: Int = 1000): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(chunk)
        var left = size
        while (left > 0) {
            val want = minOf(chunk, left)
            val n = r.readUpTo(buffer, want)
            if (n < want) {
                throw EOFException("short: $n of $want")
            }
            out.write(buffer, 0, n)
            left -= n
        }
        return out.toByteArray()
    }

    // ---- planner -----------------------------------------------------------------------------------

    private val direct = LaneEndpoint("192.168.49.1", 4000, LaneKind.DIRECT)
    private val usb = LaneEndpoint("192.168.42.129", 4000, LaneKind.USB)

    @Test
    fun plannerOneConnectionMeansNoLanes() {
        assertTrue(LanePlanner.plan(listOf(direct), 1).isEmpty())
        assertTrue(LanePlanner.plan(emptyList(), 4).isEmpty())
    }

    @Test
    fun plannerWithoutCableOpensExtraLanesOnTheLink() {
        val plan = LanePlanner.plan(listOf(direct), 4)
        assertEquals(3, plan.size) // main + 3
        assertTrue(plan.all { it == direct })
    }

    @Test
    fun plannerGivesTheCableHalfOfTheLanes() {
        val plan = LanePlanner.plan(listOf(direct, usb), 4)
        assertEquals(3, plan.size)
        assertEquals(2, plan.count { it.kind == LaneKind.USB })
        assertEquals(1, plan.count { it.kind == LaneKind.DIRECT })
    }

    @Test
    fun plannerWithOnlyACableUsesItForEveryExtraLane() {
        val plan = LanePlanner.plan(listOf(usb), 4)
        assertEquals(3, plan.size)
        assertTrue(plan.all { it.kind == LaneKind.USB })
    }

    @Test
    fun plannerTwoLanesIsMainPlusTheCable() {
        val plan = LanePlanner.plan(listOf(direct, usb), 2)
        assertEquals(listOf(usb), plan)
    }

    @Test
    fun plannerNeverExceedsTheLimit() {
        assertEquals(LanePlanner.MAX_LANES - 1, LanePlanner.plan(listOf(direct, usb), 1000).size)
    }

    @Test
    fun plannerSpreadsOverSeveralEndpointsOfOneKind() {
        val usb2 = LaneEndpoint("10.0.0.2", 4001, LaneKind.USB)
        val plan = LanePlanner.plan(listOf(usb, usb2), 5)
        assertEquals(setOf(usb, usb2), plan.toSet())
    }

    // ---- who may be dialed -------------------------------------------------------------------------

    @Test
    fun onlyLocalNetworkAddressesAreDialed() {
        assertTrue(LaneEndpoint("192.168.49.1", 4000, LaneKind.DIRECT).isAcceptable(false))
        assertTrue(LaneEndpoint("10.1.2.3", 4000, LaneKind.USB).isAcceptable(false))
        assertTrue(LaneEndpoint("172.16.0.9", 4000, LaneKind.LAN).isAcceptable(false))
        assertFalse("a peer must not steer us to the internet", LaneEndpoint("8.8.8.8", 4000, LaneKind.DIRECT).isAcceptable(false))
        assertFalse("no names, so no DNS", LaneEndpoint("example.com", 4000, LaneKind.DIRECT).isAcceptable(false))
        assertFalse(LaneEndpoint("127.0.0.1", 4000, LaneKind.DIRECT).isAcceptable(false))
        assertTrue(LaneEndpoint("127.0.0.1", 4000, LaneKind.DIRECT).isAcceptable(true))
        assertFalse(LaneEndpoint("192.168.1.1", 0, LaneKind.DIRECT).isAcceptable(false))
        assertFalse(LaneEndpoint("192.168.1.1", 70000, LaneKind.DIRECT).isAcceptable(false))
    }

    @Test
    fun tokensAreRandomAndWellFormed() {
        val a = LaneTokens.create()
        val b = LaneTokens.create()
        assertTrue(LaneTokens.isValid(a))
        assertTrue(a != b)
        assertFalse(LaneTokens.isValid("short"))
        assertFalse(LaneTokens.isValid("Z".repeat(LaneTokens.LENGTH)))
    }

    // ---- wire format: old and new builds understand each other ------------------------------------

    @Test
    fun fileStartWithAnOfferSurvivesTheWire() {
        val offer = LaneOffer(LaneTokens.create(), 4, listOf(direct, usb))
        val parsed = FileStart.parse(FileStart(3, 1_000L, 0xABCDL, "", false, offer).toFrame())
        assertEquals(offer, parsed.offer)
        assertEquals(3, parsed.index)
        assertEquals(1_000L, parsed.offset)
    }

    @Test
    fun fileStartWithoutAnOfferIsTheOldFrame() {
        val frame = FileStart(1, 5L).toFrame()
        assertNull(FileStart.parse(frame).offer)
    }

    @Test
    fun anOldFileStartFrameHasNoOffer() {
        // what a build before 1.4.0 sends: nothing after "alreadyStored"
        val old = Frame(Protocol.TYPE_FILE_START, ByteArrayOutputStream().also { b ->
            DataOutputStream(b).apply {
                writeInt(2); writeLong(10L); writeInt(0); writeUTF(""); writeBoolean(false)
            }
        }.toByteArray())
        val parsed = FileStart.parse(old)
        assertNull(parsed.offer)
        assertEquals(10L, parsed.offset)
    }

    @Test
    fun anOldBuildIgnoresTheOfferAtTheEndOfFileStart() {
        // the old parser reads exactly the fields up to "alreadyStored" and stops: simulate it
        val withOffer = FileStart(1, 5L, 0L, "", false, LaneOffer(LaneTokens.create(), 2, listOf(direct))).toFrame()
        val input = java.io.DataInputStream(ByteArrayInputStream(withOffer.payload))
        assertEquals(1, input.readInt())
        assertEquals(5L, input.readLong())
        input.readInt()
        assertEquals("", input.readUTF())
        assertFalse(input.readBoolean())
    }

    @Test
    fun badOffersAreRejected() {
        val bad = Frame(Protocol.TYPE_FILE_START, ByteArrayOutputStream().also { b ->
            DataOutputStream(b).apply {
                writeInt(0); writeLong(0); writeInt(0); writeUTF(""); writeBoolean(false)
                writeBoolean(true); writeUTF("not-a-token"); writeByte(2); writeByte(0)
            }
        }.toByteArray())
        try {
            FileStart.parse(bad)
            fail("an invalid token must be rejected")
        } catch (_: ProtocolException) {
        }
    }

    @Test
    fun helloCarriesCapabilitiesAndOldHellosHaveNone() {
        val parsed = Hello.parse(Hello(Protocol.ROLE_SENDER, "Pixel", deviceId = "abc", caps = Protocol.CAP_LANES).toFrame())
        assertEquals(Protocol.CAP_LANES, parsed.caps)
        assertEquals("abc", parsed.deviceId)
        // an old HELLO ends after the device id
        val old = Hello(Protocol.ROLE_SENDER, "Pixel", deviceId = "abc").toFrame()
        val cut = Frame(Protocol.TYPE_HELLO, old.payload.copyOf(old.payload.size - 4))
        assertEquals(0, Hello.parse(cut).caps)
    }

    @Test
    fun stripeBeginRoundTrip() {
        assertEquals(StripeBegin(4, 3, true), StripeBegin.parse(StripeBegin(4, 3, true).toFrame()))
        assertEquals(StripeBegin(4, 0, false), StripeBegin.parse(StripeBegin(4, 0, false).toFrame()))
    }

    @Test
    fun aStripeBeginFromThePreviewBuildMeansPlainBytes() {
        // the 1.4.0 preview sent only index and lane count
        val old = Frame(Protocol.TYPE_STRIPE_BEGIN, ByteArrayOutputStream().also { b ->
            DataOutputStream(b).apply { writeInt(2); writeByte(3) }
        }.toByteArray())
        assertEquals(StripeBegin(2, 3, false), StripeBegin.parse(old))
    }

    @Test
    fun onlyPeersThatSayTheyVerifyGetLanes() {
        assertFalse("1.3.x says nothing", Protocol.supportsVerifiedRecords(0))
        assertFalse("the 1.4.0 preview had lanes without checksums", Protocol.supportsVerifiedRecords(Protocol.CAP_LANES))
        assertTrue(Protocol.supportsVerifiedRecords(Protocol.CAP_LANES or Protocol.CAP_VERIFIED))
    }

    // ---- records are verified ----------------------------------------------------------------------

    @Test
    fun readerRejectsARecordWhoseBytesDoNotMatchItsChecksum() {
        val data = bytes(2_000)
        val damaged = record(0, data, 0, 1_000).also { it[StripeIO.HEADER_BYTES + 10] = (it[StripeIO.HEADER_BYTES + 10].toInt() xor 1).toByte() }
        val r = reader(listOf(ByteArrayInputStream(damaged + record(1_000, data, 1_000, 2_000) + end())), 0, 2_000)
        try {
            readAll(r, 2_000)
            fail("a damaged record must be refused")
        } catch (e: RecordCorruptException) {
            assertEquals(0L, e.offset)
        }
    }

    @Test
    fun readerHandsOverEverythingVerifiedBeforeADamagedRecord() {
        val data = bytes(4_000)
        val third = record(2_000, data, 2_000, 3_000).also { it[StripeIO.HEADER_BYTES + 500] = (it[StripeIO.HEADER_BYTES + 500].toInt() xor 0x10).toByte() }
        val stream = record(0, data, 0, 1_000) + record(1_000, data, 1_000, 2_000) + third + record(3_000, data, 3_000, 4_000) + end()
        val r = reader(listOf(ByteArrayInputStream(stream)), 0, 4_000)
        // the two good records come out intact...
        assertArrayEquals(data.copyOfRange(0, 2_000), readAll(r, 2_000, chunk = 700))
        // ...and the damaged one stops the transfer exactly there, so the caller can keep 2000 bytes and resume from them
        try {
            readAll(r, 1_000)
            fail("must stop at the damaged record")
        } catch (e: RecordCorruptException) {
            assertEquals(2_000L, e.offset)
        }
    }

    @Test
    fun aDamagedRecordIsBlamedOnItsConnection() {
        val data = bytes(2_000)
        val good = ByteArrayInputStream(record(0, data, 0, 1_000) + end())
        val bad = record(1_000, data, 1_000, 2_000).also { it[StripeIO.HEADER_BYTES] = (it[StripeIO.HEADER_BYTES].toInt() xor 0xFF).toByte() }
        val r = reader(listOf(good, ByteArrayInputStream(bad + end())), 0, 2_000)
        try {
            readAll(r, 2_000)
            fail()
        } catch (_: RecordCorruptException) {
        }
        assertEquals(1, r.failedInput)
    }

    @Test
    fun aWrongChecksumFieldIsCaughtToo() {
        val data = bytes(1_000)
        val wrongCrc = record(0, data, 0, 1_000).also { it[StripeIO.HEADER_BYTES - 1] = (it[StripeIO.HEADER_BYTES - 1].toInt() xor 1).toByte() }
        assertFailsWith("crc field", listOf(ByteArrayInputStream(wrongCrc + end())), 0, 1_000, 1_000)
    }

    // ---- StripeReader ------------------------------------------------------------------------------

    @Test
    fun readerPutsRecordsFromTwoConnectionsBackInOrder() {
        val data = bytes(10_000)
        // connection A carries the even blocks, B the odd ones, as the sender's writers would
        val a = ByteArrayOutputStream()
        val b = ByteArrayOutputStream()
        for (i in 0 until 10) {
            (if (i % 2 == 0) a else b).write(record(i * 1000L, data, i * 1000, (i + 1) * 1000))
        }
        a.write(end()); b.write(end())
        val r = reader(listOf(ByteArrayInputStream(a.toByteArray()), ByteArrayInputStream(b.toByteArray())), 0, 10_000)
        assertArrayEquals(data, readAll(r, 10_000, chunk = 700))
        r.awaitEnd(2_000)
    }

    @Test
    fun readerHandlesRecordsOfUnequalSizesAndAResumeOffset() {
        val data = bytes(9_000)
        val start = 2_500L
        val a = ByteArrayOutputStream()
        val b = ByteArrayOutputStream()
        a.write(record(2_500, data, 2_500, 4_000)); a.write(record(6_000, data, 6_000, 9_000)); a.write(end())
        b.write(record(4_000, data, 4_000, 6_000)); b.write(end())
        val r = reader(listOf(ByteArrayInputStream(a.toByteArray()), ByteArrayInputStream(b.toByteArray())), start, 9_000)
        assertArrayEquals(data.copyOfRange(2_500, 9_000), readAll(r, 6_500, chunk = 4096))
        r.awaitEnd(2_000)
    }

    @Test(timeout = 20_000)
    fun aFullWindowNeverDeadlocks() {
        // A window of two records; connection B delivers the record everybody is waiting for only LATE.
        val data = bytes(10_000)
        val a = ByteArrayOutputStream()
        for (i in 1 until 10) {
            a.write(record(i * 1000L, data, i * 1000, (i + 1) * 1000))
        }
        a.write(end())
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut, 64 * 1024)
        val r = reader(listOf(ByteArrayInputStream(a.toByteArray()), pipeIn), 0, 10_000, window = 2_000)
        Thread.sleep(400) // A has filled the window and is blocked
        pipeOut.write(record(0, data, 0, 1000))
        pipeOut.write(end())
        pipeOut.flush()
        assertArrayEquals(data, readAll(r, 10_000))
        r.awaitEnd(2_000)
    }

    @Test
    fun readerMemoryStaysWithinTheWindow() {
        // Records 1..49 arrive first and record 0 last: at most the window may be held while waiting.
        val size = 50 * 1000
        val data = bytes(size)
        val late = PipedOutputStream()
        val lateIn = PipedInputStream(late, 8 * 1024)
        val a = ByteArrayOutputStream()
        for (i in 1 until 50) a.write(record(i * 1000L, data, i * 1000, (i + 1) * 1000))
        a.write(end())
        val r = reader(listOf(ByteArrayInputStream(a.toByteArray()), lateIn), 0, size.toLong(), window = 5_000)
        Thread.sleep(300)
        late.write(record(0, data, 0, 1000)); late.write(end()); late.flush()
        assertArrayEquals(data, readAll(r, size, chunk = 3000))
    }

    private fun assertFailsWith(message: String, inputs: List<InputStream>, start: Long, end: Long, size: Int) {
        val r = reader(inputs, start, end)
        try {
            readAll(r, size)
            fail("$message: must fail")
        } catch (_: IOException) {
        }
    }

    @Test
    fun readerRejectsARecordOutsideTheFile() {
        val data = bytes(2_000)
        assertFailsWith("past the end", listOf(ByteArrayInputStream(record(1_500, data, 0, 1_000) + end())), 0, 2_000, 2_000)
    }

    @Test
    fun readerRejectsARecordBeforeTheResumeOffset() {
        val data = bytes(2_000)
        assertFailsWith("before start", listOf(ByteArrayInputStream(record(0, data, 0, 500) + end())), 1_000, 2_000, 1_000)
    }

    @Test
    fun readerRejectsOverlappingRecords() {
        val data = bytes(3_000)
        val one = record(0, data, 0, 1_000) + record(500, data, 500, 1_500) + end()
        assertFailsWith("overlap", listOf(ByteArrayInputStream(one)), 0, 3_000, 3_000)
    }

    @Test
    fun readerRejectsTheSameRecordTwice() {
        val data = bytes(3_000)
        val a = ByteArrayInputStream(record(1_000, data, 1_000, 2_000) + end())
        val b = ByteArrayInputStream(record(1_000, data, 1_000, 2_000) + end())
        assertFailsWith("duplicate", listOf(a, b), 0, 3_000, 3_000)
    }

    @Test
    fun readerRejectsAnAbsurdLength() {
        val h = ByteArray(StripeIO.HEADER_BYTES)
        h[8] = 0x7F // ~2 GB
        assertFailsWith("length", listOf(ByteArrayInputStream(h)), 0, 10, 10)
    }

    @Test
    fun readerFailsWhenTheConnectionsEndBeforeTheFileIsComplete() {
        val data = bytes(2_000)
        assertFailsWith("short", listOf(ByteArrayInputStream(record(0, data, 0, 1_000) + end())), 0, 2_000, 2_000)
    }

    @Test
    fun readerFailsWhenAConnectionDiesMidRecord() {
        val data = bytes(2_000)
        val torn = record(0, data, 0, 2_000).copyOf(500)
        val r = reader(listOf(ByteArrayInputStream(torn)), 0, 2_000)
        try {
            readAll(r, 2_000)
            fail()
        } catch (_: IOException) {
        }
        assertEquals(0, r.failedInput)
    }

    @Test
    fun readerBlamesTheLaneThatBroke() {
        val data = bytes(2_000)
        val good = ByteArrayInputStream(record(0, data, 0, 1_000) + end())
        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("lane reset")
        }
        val r = reader(listOf(good, broken), 0, 2_000)
        try {
            readAll(r, 2_000)
            fail()
        } catch (_: IOException) {
        }
        assertEquals("the second connection is lane 1", 1, r.failedInput)
    }

    @Test
    fun readerStallsOutInsteadOfWaitingForever() {
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut)
        val r = reader(listOf(pipeIn), 0, 1_000, stall = 400)
        val started = System.nanoTime()
        try {
            readAll(r, 1_000)
            fail()
        } catch (_: IOException) {
        }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)
        pipeOut.close()
    }

    // ---- StripePipe: the sender's writers feed the receiver's reader --------------------------------

    private class SlowOut(private val target: OutputStream, private val pauseMs: Long) : OutputStream() {
        override fun write(b: Int) = target.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (pauseMs > 0 && len > 100) Thread.sleep(pauseMs)
            target.write(b, off, len)
        }
    }

    private fun source(data: ByteArray): (Chunk) -> Boolean {
        var position = 0
        return { chunk ->
            if (position >= data.size) false else {
                val n = minOf(chunk.data.size, data.size - position)
                System.arraycopy(data, position, chunk.data, 0, n)
                chunk.length = n
                chunk.crc = StripeIO.crcOf(chunk.data, n)
                position += n
                true
            }
        }
    }

    @Test(timeout = 30_000)
    fun writersAndReaderRoundTripOverUnequalLanes() {
        val data = bytes(3_000_000, seed = 99)
        val pipes = List(3) { PipedOutputStream() to null }.map { (o, _) -> o to PipedInputStream(o, 256 * 1024) }
        val outputs = listOf(
            SlowOut(pipes[0].first, 0), // the fast lane (a cable)
            SlowOut(pipes[1].first, 3), // the slow one
            SlowOut(pipes[2].first, 1)
        )
        val r = reader(pipes.map { it.second }, 0, data.size.toLong(), window = 600_000)
        val written = AtomicInteger()
        var failure: Throwable? = null
        val sender = Thread {
            try {
                StripePipe.run(
                    outputs, chunkSize = 30_000, bufferCount = 4, startOffset = 0, cancel = CancelToken(),
                    threadName = "t", producer = source(data), onWritten = { written.addAndGet(it) }, onAbort = {}
                )
            } catch (t: Throwable) {
                failure = t
            }
        }
        sender.start()
        assertArrayEquals(data, readAll(r, data.size, chunk = 50_000))
        r.awaitEnd(5_000)
        sender.join(5_000)
        assertNull(failure)
        assertEquals(data.size, written.get())
    }

    @Test(timeout = 30_000)
    fun theBytesEachConnectionCarriedAddUpToTheFile() {
        val data = bytes(2_400_000, seed = 11)
        val pipes = List(3) { PipedOutputStream().let { o -> o to PipedInputStream(o, 256 * 1024) } }
        val r = reader(pipes.map { it.second }, 0, data.size.toLong(), window = 400_000)
        var sent: LongArray? = null
        val t = Thread {
            sent = StripePipe.run(
                listOf(SlowOut(pipes[0].first, 0), SlowOut(pipes[1].first, 2), SlowOut(pipes[2].first, 0)),
                chunkSize = 20_000, bufferCount = 4, startOffset = 0, cancel = CancelToken(), threadName = "t",
                producer = source(data), onWritten = {}, onAbort = {}
            )
        }
        t.start()
        assertArrayEquals(data, readAll(r, data.size, chunk = 30_000))
        r.awaitEnd(5_000)
        t.join(5_000)
        val writers = sent!!
        assertEquals("the writers account for every byte", data.size.toLong(), writers.sum())
        assertArrayEquals("what was sent per connection is what arrived per connection", writers, r.bytesPerInput())
        assertTrue("some out-of-order data was held at some point: ${r.peakBufferedBytes}", r.peakBufferedBytes > 0)
    }

    @Test(timeout = 30_000)
    fun aFastLaneTakesMoreChunksThanASlowOne() {
        val data = bytes(2_000_000, seed = 5)
        val fast = ByteArrayOutputStream()
        val slow = ByteArrayOutputStream()
        StripePipe.run(
            listOf(fast, SlowOut(slow, 5)), chunkSize = 20_000, bufferCount = 4, startOffset = 0, cancel = CancelToken(),
            threadName = "t", producer = source(data), onWritten = {}, onAbort = {}
        )
        assertTrue("fast ${fast.size()} slow ${slow.size()}", fast.size() > slow.size() * 2)
    }

    @Test(timeout = 30_000)
    fun aResumeOffsetIsCarriedInTheRecords() {
        val data = bytes(100_000)
        val out = ByteArrayOutputStream()
        StripePipe.run(
            listOf(out), chunkSize = 40_000, bufferCount = 2, startOffset = 7_000, cancel = CancelToken(),
            threadName = "t", producer = source(data), onWritten = {}, onAbort = {}
        )
        val r = reader(listOf(ByteArrayInputStream(out.toByteArray())), 7_000, 7_000L + data.size)
        assertArrayEquals(data, readAll(r, data.size, chunk = 33_333))
    }

    @Test(timeout = 30_000)
    fun aBrokenLaneFailsTheTransferAndIsReported() {
        val data = bytes(1_000_000)
        val failedLane = AtomicInteger(-1)
        val aborted = AtomicInteger()
        val broken = object : OutputStream() {
            override fun write(b: Int) = throw IOException("reset")
            override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("reset")
        }
        try {
            StripePipe.run(
                listOf(ByteArrayOutputStream(), broken), chunkSize = 10_000, bufferCount = 4, startOffset = 0,
                cancel = CancelToken(), threadName = "t", producer = source(data), onWritten = {},
                onAbort = { aborted.incrementAndGet() }, onWriterFailed = { failedLane.set(it) }
            )
            fail("must fail")
        } catch (e: IOException) {
            assertEquals("reset", e.message)
        }
        assertEquals(1, failedLane.get())
        assertEquals("abort runs exactly once", 1, aborted.get())
    }

    @Test(timeout = 30_000)
    fun cancellingStopsAllWriters() {
        val data = bytes(50_000_000, seed = 3)
        val cancel = CancelToken()
        val sink = object : OutputStream() {
            override fun write(b: Int) {}
            override fun write(b: ByteArray, off: Int, len: Int) = Thread.sleep(2)
        }
        Thread { Thread.sleep(300); cancel.cancel() }.start()
        try {
            StripePipe.run(
                listOf(sink, sink), chunkSize = 100_000, bufferCount = 4, startOffset = 0, cancel = cancel,
                threadName = "t", producer = source(data), onWritten = {}, onAbort = {}
            )
            fail("must be cancelled")
        } catch (_: CancelledException) {
        }
    }

    @Test(timeout = 30_000)
    fun anEmptyRestStillEndsEveryLane() {
        val a = ByteArrayOutputStream()
        val b = ByteArrayOutputStream()
        StripePipe.run(
            listOf(a, b), chunkSize = 1_000, bufferCount = 2, startOffset = 0, cancel = CancelToken(),
            threadName = "t", producer = { false }, onWritten = {}, onAbort = {}
        )
        assertEquals(StripeIO.HEADER_BYTES, a.size())
        assertEquals(StripeIO.HEADER_BYTES, b.size())
    }

    // ---- LaneServer --------------------------------------------------------------------------------

    private fun server(): LaneServer {
        val s = LaneServer(Tuning())
        assertTrue(s.start())
        cleanup.add { s.close() }
        return s
    }

    private fun dialLane(port: Int, token: String): Socket =
        LaneClient.open(PlainLaneDialer, LaneEndpoint("127.0.0.1", port, LaneKind.DIRECT), token, 1, Tuning(laneConnectTimeoutMs = 2_000))

    @Test
    fun aLaneWithTheRightTokenIsAdmitted() {
        val s = server()
        val token = LaneTokens.create()
        val inbox = s.expect(token, 4)
        val lane = dialLane(s.port, token)
        cleanup.add { lane.close() }
        val arrived = inbox.awaitCount(1, 2_000)
        assertNotNull(arrived)
        assertEquals(1, arrived!!.size)
    }

    @Test
    fun aLaneWithAnUnknownTokenIsRefused() {
        val s = server()
        s.expect(LaneTokens.create(), 4)
        try {
            dialLane(s.port, LaneTokens.create())
            fail("unknown token must be refused")
        } catch (_: IOException) {
        }
    }

    @Test
    fun aSpentTokenIsRefused() {
        val s = server()
        val token = LaneTokens.create()
        s.expect(token, 4)
        s.forget(token)
        try {
            dialLane(s.port, token)
            fail("a spent token must be refused")
        } catch (_: IOException) {
        }
    }

    @Test
    fun noMoreLanesThanAllowedPerToken() {
        val s = server()
        val token = LaneTokens.create()
        val inbox = s.expect(token, 2)
        val ok = List(2) { dialLane(s.port, token).also { l -> cleanup.add { l.close() } } }
        assertEquals(2, ok.size)
        assertNotNull(inbox.awaitCount(2, 2_000))
        // the third is answered "1" before the inbox says no, then dropped: it must never become a lane
        runCatching { dialLane(s.port, token).also { l -> cleanup.add { l.close() } } }
        Thread.sleep(200)
        assertEquals(2, inbox.awaitCount(2, 100)!!.size)
        assertNull("only two lanes exist", inbox.awaitCount(3, 300))
    }

    @Test
    fun garbageOnTheLanePortIsDropped() {
        val s = server()
        val token = LaneTokens.create()
        val inbox = s.expect(token, 4)
        Socket("127.0.0.1", s.port).use { raw ->
            raw.getOutputStream().write(ByteArray(64) { 0x41 })
            raw.getOutputStream().flush()
            raw.soTimeout = 2_000
            assertEquals("the connection is closed without an answer", -1, raw.getInputStream().read())
        }
        assertNull(inbox.awaitCount(1, 200))
    }

    @Test
    fun closingTheInboxClosesItsLanes() {
        val s = server()
        val token = LaneTokens.create()
        val inbox = s.expect(token, 4)
        val lane = dialLane(s.port, token)
        cleanup.add { lane.close() }
        assertNotNull(inbox.awaitCount(1, 2_000))
        s.forget(token)
        lane.soTimeout = 2_000
        assertEquals(-1, lane.getInputStream().read())
    }
}
