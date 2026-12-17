package wifip2p.ui.app.transfer

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Arrays
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32

class RejectedException(message: String) : IOException(message)

internal fun describeError(t: Throwable): String {
    return when (t) {
        is CancelledException -> "Cancelled"
        is SocketTimeoutException -> "Timed out"
        else -> t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    }
}

/**
 * Sender half of one TCP connection. Long-lived: after [start] any number of batches can be sent
 * with [sendBatch].
 *
 * Connection health:
 *  - a heartbeat thread keeps the other side informed while idle,
 *  - the other side's heartbeats are watched: silence for [Tuning.deadAfterMs] means "dead", and the
 *    connection is closed at once instead of waiting minutes for the TCP stack to notice.
 *
 * Failures are classified:
 *  - a problem with ONE file (unreadable, refused, damaged) fails only that file;
 *  - a broken connection marks the unfinished files INTERRUPTED: they continue on the next link.
 */
class SenderSession(
    private val socket: Socket,
    private val tuning: Tuning,
    private val events: SessionEvents,
    /** Null = this build or this link does not open extra lanes. */
    private val lanes: LaneSupport? = null,
    /** The receiver understands [Protocol.CAP_FAST_FILES]: small files go without a question per file. */
    private val fastFiles: Boolean = false
) : Closeable {

    private val input: InputStream = socket.getInputStream()
    private val output: OutputStream = socket.getOutputStream()
    private val pool = ChunkPool(tuning.chunkSize, tuning.queueDepth)

    /** Every write to the socket goes through this lock, so frames and raw data never interleave. */
    private val writeLock = Any()

    // Frames from the receiver (BATCH_REPLY, FILE_START, FILE_ACK) or the CLOSED marker.
    private val inbox = LinkedBlockingQueue<Any>()
    private val closeLatch = CountDownLatch(1)
    private val closed = AtomicBoolean(false)
    private val lastInbound = AtomicLong(System.nanoTime())
    private val lastProgress = AtomicLong(System.nanoTime())

    // Held while a batch runs, so "the connection closed" can wait until the batch has reported
    // the precise reason of every file (see awaitIdle).
    private val batchLock = ReentrantLock()

    @Volatile
    private var transferring = false

    /** True from a FILE header until its FILE_END: no heartbeat may appear inside that span (guarded by writeLock). */
    private var fileInProgress = false

    /** Why this side closed the connection on purpose (silence, stall), if it did. */
    @Volatile
    private var closeReason: String? = null

    /** Why the connection ended, when more is known than "closed". */
    val cause: String? get() = closeReason

    val isClosed: Boolean
        get() = closed.get()

    /** Starts the reader, the heartbeat and the health watchdog. The HELLO exchange is already done. */
    fun start() {
        startReader()
        startHeartbeat()
        startWatchdog()
    }

    /** Blocks until the connection is gone. */
    fun awaitClosed() {
        closeLatch.await()
    }

    /** Waits (bounded) until a running batch has finished reporting. */
    fun awaitIdle(timeoutMs: Long) {
        try {
            if (batchLock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)) {
                batchLock.unlock()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun closeBecause(reason: String) {
        if (closeReason == null) {
            closeReason = reason
        }
        close()
    }

    private fun write(frame: Frame) {
        synchronized(writeLock) {
            FrameIO.write(output, frame)
        }
    }

    private fun startThread(name: String, body: () -> Unit) {
        val thread = Thread({
            try {
                body()
            } catch (_: Throwable) {
            }
        }, name)
        thread.isDaemon = true
        thread.start()
    }

    private fun startReader() {
        startThread("wfp2p-sender-reader") {
            try {
                while (true) {
                    val frame = FrameIO.read(input)
                    lastInbound.set(System.nanoTime())
                    if (frame.type != Protocol.TYPE_HEARTBEAT) {
                        inbox.put(frame)
                    }
                }
            } catch (t: Throwable) {
                if (!closed.get() && closeReason == null && t !is java.io.EOFException) closeReason = "while reading: $t"
                // connection closed or broken - reported through the CLOSED marker below
            } finally {
                inbox.offer(CLOSED)
                closeLatch.countDown()
            }
        }
    }

    private fun startHeartbeat() {
        startThread("wfp2p-sender-heartbeat") {
            try {
                while (!closed.get()) {
                    Thread.sleep(tuning.heartbeatIntervalMs)
                    if (!closed.get()) {
                        synchronized(writeLock) {
                            if (!fileInProgress) {
                                FrameIO.write(output, Heartbeat.frame())
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                closeBecause("Connection lost")
            }
        }
    }

    private fun startWatchdog() {
        startThread("wfp2p-sender-watchdog") {
            while (!closed.get()) {
                Thread.sleep(250)
                val now = System.nanoTime()
                if (millisSince(lastInbound, now) > tuning.deadAfterMs) {
                    closeBecause("The other phone stopped responding")
                } else if (transferring && millisSince(lastProgress, now) > tuning.stallTimeoutMs) {
                    closeBecause("The transfer stalled")
                }
            }
        }
    }

    private fun millisSince(at: AtomicLong, now: Long): Long = (now - at.get()) / 1_000_000

    private fun touch() {
        lastProgress.set(System.nanoTime())
    }

    @Throws(IOException::class)
    private fun awaitFrame(expectedType: Int, timeoutMs: Long, cancel: CancelToken, alsoType: Int = -1): Frame {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            cancel.throwIfCancelled()
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remainingMs <= 0) {
                throw SocketTimeoutException("The receiver did not answer in time")
            }
            val item = inbox.poll(minOf(remainingMs, 200L), TimeUnit.MILLISECONDS) ?: continue
            if (item === CLOSED) {
                inbox.offer(CLOSED) // keep later waiters informed as well
                throw EOFException("Connection closed by the receiver")
            }
            val frame = item as Frame
            if (frame.type != expectedType && frame.type != alsoType) {
                throw ProtocolException("Unexpected message ${frame.type} (expected $expectedType)")
            }
            return frame
        }
    }

    // ---- fast files: announce and send at once, confirm later ----------------------------------------------------

    /**
     * Small enough to go without a question per file. A file that is big enough for extra lanes keeps the careful way
     * (the receiver's answer carries the lane offer); so does a file above [Tuning.fastFileMaxBytes], where one round
     * trip is nothing next to the bytes and a cut link should resume instead of starting again.
     */
    private fun isFast(source: SendSource): Boolean =
        fastFiles && source.size <= tuning.fastFileMaxBytes && (lanes == null || source.size < tuning.stripeMinBytes)

    /** A fast file whose bytes are all written; the receiver's START / ACK for it are still to come. */
    private class Pending(val name: String, val size: Long, val incomplete: Boolean) {
        var startSeen = false
    }

    private class Tally {
        var done = 0
        var failed = 0
    }

    private fun finishFast(index: Int, pending: LinkedHashMap<Int, Pending>, tally: Tally, state: FileState, message: String?) {
        val p = pending.remove(index) ?: return
        events.onFileFinished(index, p.name, state, message, null)
        if (state == FileState.DONE) tally.done++ else tally.failed++
    }

    /** Takes one answer of the receiver and settles the file it is about. */
    private fun handleReply(frame: Frame, pending: LinkedHashMap<Int, Pending>, tally: Tally) {
        if (frame.type == Protocol.TYPE_FILE_START) {
            val start = FileStart.parse(frame)
            val p = pending[start.index] ?: throw ProtocolException("Unexpected file start")
            when {
                start.alreadyStored -> finishFast(start.index, pending, tally, FileState.DONE, "Already saved on the other phone")
                !start.accepted -> finishFast(start.index, pending, tally, FileState.FAILED, start.refusal)
                start.offset > p.size -> throw ProtocolException("Invalid resume offset")
                else -> p.startSeen = true
            }
        } else {
            val ack = FileAck.parse(frame)
            val p = pending[ack.index]
                ?: throw ProtocolException(if (!ack.ok) ack.message.ifEmpty { "The receiver stopped" } else "Unexpected acknowledgement")
            if (!p.startSeen) {
                throw ProtocolException("Acknowledgement before start")
            }
            if (ack.ok && !p.incomplete) {
                finishFast(ack.index, pending, tally, FileState.DONE, null)
            } else {
                val message = if (p.incomplete) {
                    "Could not read the whole file on this phone"
                } else {
                    ack.message.ifEmpty { "The receiver could not store the file" }
                }
                finishFast(ack.index, pending, tally, FileState.FAILED, message)
            }
        }
    }

    /** Settles every answer that has already arrived, without waiting for more. */
    private fun pollReplies(pending: LinkedHashMap<Int, Pending>, tally: Tally) {
        while (pending.isNotEmpty()) {
            val item = inbox.poll() ?: return
            if (item === CLOSED) {
                inbox.offer(CLOSED) // the next wait reports it
                return
            }
            val frame = item as Frame
            if (frame.type != Protocol.TYPE_FILE_START && frame.type != Protocol.TYPE_FILE_ACK) {
                throw ProtocolException("Unexpected message ${frame.type}")
            }
            handleReply(frame, pending, tally)
        }
    }

    /** Waits until the receiver has answered for every fast file sent so far. */
    private fun settle(pending: LinkedHashMap<Int, Pending>, tally: Tally, cancel: CancelToken) {
        while (pending.isNotEmpty()) {
            handleReply(awaitFrame(Protocol.TYPE_FILE_START, tuning.ackTimeoutMs, cancel, Protocol.TYPE_FILE_ACK), pending, tally)
        }
    }

    /**
     * Sends a small file at once: header, all bytes, END - without waiting for START (it can only say "resume from
     * byte N", "I have it" or "no", and the receiver copes with the bytes it does not need) and without waiting for the
     * ACK of this or any earlier file. Returns true when the file failed before anything was sent.
     */
    private fun sendFast(
        index: Int, source: SendSource, cancel: CancelToken, tracker: Tracker,
        pending: LinkedHashMap<Int, Pending>, tally: Tally
    ): Boolean {
        events.onFileStarted(index, source.name, source.size)
        val key = source.key.ifEmpty { "${source.name}|${source.size}|${source.lastModified}" }
        val stream: InputStream = try {
            source.open()
        } catch (e: Exception) {
            events.onFileFinished(index, source.name, FileState.FAILED, "Cannot read file: ${describeError(e)}", null)
            return true
        }
        try {
            // bounded: a broken link makes the sender repeat at most this many small files
            while (pending.size >= tuning.fastWindowFiles) {
                handleReply(awaitFrame(Protocol.TYPE_FILE_START, tuning.ackTimeoutMs, cancel, Protocol.TYPE_FILE_ACK), pending, tally)
            }
            val size = source.size
            val crc = CRC32()
            var incomplete = false
            var sourceDone = false
            var produced = 0L
            var sent = 0L
            val produce: (Chunk) -> Boolean = { chunk ->
                val remaining = size - produced
                if (remaining <= 0) {
                    false
                } else {
                    val want = minOf(chunk.data.size.toLong(), remaining).toInt()
                    var got = 0
                    if (!sourceDone) {
                        got = try {
                            FrameIO.readUpTo(stream, chunk.data, want)
                        } catch (_: Exception) {
                            -1
                        }
                        if (got < want) {
                            sourceDone = true
                            incomplete = true
                            got = maxOf(got, 0)
                        }
                    }
                    // what the source could not deliver is padded: the receiver drops the file but the stream stays in sync
                    if (got < want) {
                        Arrays.fill(chunk.data, got, want, 0.toByte())
                    }
                    crc.update(chunk.data, 0, want)
                    chunk.length = want
                    produced += want
                    true
                }
            }
            synchronized(writeLock) {
                fileInProgress = true
                FrameIO.write(
                    output,
                    FileHeader(index, source.name, size, source.mimeType, source.lastModified, key, optimistic = true).toFrame()
                )
                transferring = true
                touch()
                ChunkPipe.run(
                    pool = pool,
                    expectedBytes = size,
                    cancel = cancel,
                    threadName = "wfp2p-read",
                    producer = produce,
                    consumer = { chunk ->
                        output.write(chunk.data, 0, chunk.length)
                        sent += chunk.length
                        tracker.batchBytes += chunk.length
                        touch()
                        tracker.emit(index, source.name, sent, size, force = false)
                    }
                )
                FrameIO.write(output, FileEnd(crc.value, incomplete).toFrame())
                fileInProgress = false
            }
            transferring = false
            tracker.emit(index, source.name, sent, size, force = true)
            pending[index] = Pending(source.name, size, incomplete)
            return false
        } finally {
            transferring = false
            synchronized(writeLock) {
                fileInProgress = false
            }
            try {
                stream.close()
            } catch (_: Exception) {
            }
        }
    }

    private inner class Tracker(val batchTotal: Long) {
        var batchBytes = 0L
        private val meter = SpeedMeter()
        private var lastEmitNanos = 0L

        fun emit(index: Int, name: String, fileBytes: Long, fileSize: Long, force: Boolean) {
            val now = System.nanoTime()
            if (!force && now - lastEmitNanos < tuning.progressIntervalMs * 1_000_000) {
                return
            }
            lastEmitNanos = now
            meter.record(batchBytes)
            events.onProgress(
                FileProgress(index, name, fileBytes, fileSize, batchBytes, batchTotal, meter.bytesPerSecond())
            )
        }
    }

    /**
     * Sends all [sources]. Never throws: every file gets exactly one
     * [SessionEvents.onFileFinished] callback and the returned [BatchResult] summarises the batch.
     */
    /**
     * Link speed test: sends [bytes] of throw-away data over this one connection and measures the time until the
     * receiver confirms it has them all. No disk on either side, no checksum, no lanes: only what the link itself and
     * the connection can do. Compared with a real file it shows whether the speed is limited by the network or by
     * something in the app.
     */
    @Throws(IOException::class)
    fun probe(bytes: Long, cancel: CancelToken): ProbeResult {
        batchLock.lock()
        try {
            val id = (System.nanoTime() and 0x7FFFFFFF).toInt()
            val block = ByteArray(tuning.chunkSize).also { java.util.Random(7).nextBytes(it) }
            write(Probe(id, bytes).toFrame())
            val started = System.nanoTime()
            synchronized(writeLock) {
                var left = bytes
                while (left > 0) {
                    cancel.throwIfCancelled()
                    val n = minOf(block.size.toLong(), left).toInt()
                    output.write(block, 0, n)
                    left -= n
                    touch()
                }
                output.flush()
            }
            val done = ProbeDone.parse(awaitFrame(Protocol.TYPE_PROBE_DONE, tuning.stallTimeoutMs.toLong(), cancel))
            if (done.id != id) {
                throw ProtocolException("Out-of-order link test answer")
            }
            return ProbeResult(bytes, System.nanoTime() - started)
        } finally {
            batchLock.unlock()
        }
    }

    fun sendBatch(sources: List<SendSource>, cancel: CancelToken): BatchResult {
        batchLock.lock()
        try {
            return sendBatchLocked(sources, cancel)
        } finally {
            batchLock.unlock()
        }
    }

    private fun sendBatchLocked(sources: List<SendSource>, cancel: CancelToken): BatchResult {
        val total = sources.sumOf { it.size }
        events.onBatchStarted(sources.size, total)
        val tracker = Tracker(total)
        val tally = Tally()
        val pending = LinkedHashMap<Int, Pending>()
        var index = 0
        try {
            write(BatchInfo(sources.size, total).toFrame())
            val reply = BatchReply.parse(awaitFrame(Protocol.TYPE_BATCH_REPLY, tuning.ackTimeoutMs, cancel))
            if (!reply.accepted) {
                throw RejectedException(reply.message.ifEmpty { "The receiver refused the files" })
            }
            while (index < sources.size) {
                cancel.throwIfCancelled()
                val source = sources[index]
                if (source in SkippedSends) {
                    events.onFileFinished(index, source.name, FileState.CANCELLED, null, null)
                    index++
                } else if (isFast(source)) {
                    if (sendFast(index, source, cancel, tracker, pending, tally)) {
                        tally.failed++
                    }
                    index++
                    pollReplies(pending, tally) // settles what has already come back, never waits
                } else {
                    // a careful file expects the very next frame to be its own answer: settle the fast ones first
                    settle(pending, tally, cancel)
                    when (sendOne(index, source, cancel, tracker)) {
                        FileState.DONE -> tally.done++
                        else -> tally.failed++
                    }
                    index++
                }
            }
            settle(pending, tally, cancel)
            write(Frame(Protocol.TYPE_BATCH_END))
            return BatchResult(tally.done, tally.failed, 0, null)
        } catch (t: Throwable) {
            val cancelled = cancel.cancelled || t is CancelledException
            val state = when {
                cancelled -> FileState.CANCELLED
                t is RejectedException || t is ProtocolException -> FileState.FAILED
                t is IOException -> FileState.INTERRUPTED // the link broke: the files continue later
                else -> FileState.FAILED
            }
            val message = when {
                cancelled || t is RejectedException -> describeError(t)
                else -> closeReason ?: receiverExplanation() ?: describeError(t)
            }
            // fast files that were sent but not confirmed: the receiver may have them or not - they continue later
            for ((i, p) in pending) {
                events.onFileFinished(i, p.name, state, message, null)
            }
            for (i in index until sources.size) {
                events.onFileFinished(i, sources[i].name, state, message, null)
            }
            val done = tally.done
            val failed = tally.failed
            val unfinished = sources.size - index + pending.size
            if (t !is RejectedException) {
                closeBecause("while sending: $t") // the byte stream may be in the middle of a file
            }
            return if (cancelled) {
                BatchResult(done, failed, unfinished, message)
            } else {
                BatchResult(done, failed + unfinished, 0, message)
            }
        } finally {
            transferring = false
            events.onBatchFinished()
        }
    }

    /**
     * When the receiver gives up it sends a FILE_ACK(false, reason) right before hanging up.
     * That reason is more useful than a generic "Broken pipe".
     */
    private fun receiverExplanation(): String? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400)
        while (System.nanoTime() < deadline) {
            val item = inbox.poll(50, TimeUnit.MILLISECONDS) ?: continue
            if (item === CLOSED) {
                inbox.offer(CLOSED)
                return null
            }
            val frame = item as Frame
            if (frame.type == Protocol.TYPE_FILE_ACK) {
                try {
                    val ack = FileAck.parse(frame)
                    if (!ack.ok && ack.message.isNotEmpty()) {
                        return ack.message
                    }
                } catch (_: IOException) {
                }
            }
        }
        return null
    }

    /** Skips [bytes] of [stream] cheaply where possible. Returns how many bytes were really skipped. */
    private fun skipExact(stream: InputStream, bytes: Long): Long {
        var left = bytes
        while (left > 0) {
            val skipped = stream.skip(left)
            if (skipped > 0) {
                left -= skipped
                continue
            }
            if (stream.read() < 0) {
                break // the source is shorter than the receiver believes
            }
            left--
        }
        return bytes - left
    }

    /**
     * Sends one file. Returns DONE or FAILED for problems that leave the connection usable; only
     * socket and protocol errors are thrown, because they end the session.
     */
    @Throws(Exception::class)
    private fun sendOne(index: Int, source: SendSource, cancel: CancelToken, tracker: Tracker): FileState {
        events.onFileStarted(index, source.name, source.size)
        val key = source.key.ifEmpty { "${source.name}|${source.size}|${source.lastModified}" }

        // Opened before anything is announced: an unreadable file costs nothing on the wire.
        val stream: InputStream = try {
            source.open()
        } catch (e: Exception) {
            events.onFileFinished(index, source.name, FileState.FAILED, "Cannot read file: ${describeError(e)}", null)
            return FileState.FAILED
        }
        try {
            synchronized(writeLock) {
                fileInProgress = true
                FrameIO.write(
                    output,
                    FileHeader(index, source.name, source.size, source.mimeType, source.lastModified, key).toFrame()
                )
            }
            val start = FileStart.parse(awaitFrame(Protocol.TYPE_FILE_START, tuning.ackTimeoutMs, cancel))
            if (start.index != index) {
                throw ProtocolException("Out-of-order file start")
            }
            if (start.alreadyStored) {
                // the receiver has this file already: nothing is sent, and no FILE_END or ACK follows
                tracker.batchBytes += source.size
                events.onFileFinished(index, source.name, FileState.DONE, "Already saved on the other phone", null)
                return FileState.DONE
            }
            if (!start.accepted) {
                events.onFileFinished(index, source.name, FileState.FAILED, start.refusal, null)
                return FileState.FAILED
            }
            if (start.offset > source.size) {
                throw ProtocolException("Invalid resume offset")
            }
            val offset = start.offset
            val toSend = source.size - offset
            val crc = CRC32()
            var incomplete = false

            // Resume: continue after the bytes the receiver already stores. Their checksum comes from the
            // receiver (start.prefixCrc), so nothing is read twice.
            val skipped = try {
                skipExact(stream, offset)
            } catch (_: Exception) {
                -1L
            }
            if (skipped < offset) {
                incomplete = true
            }

            var sourceDone = incomplete
            var produced = 0L
            var sent = offset
            tracker.batchBytes += offset // the bytes the receiver already has count as done

            // The receiver may have offered extra connections (lanes): open what can be opened and say how many
            // (always answered when an offer came, even with 0, so the receiver knows what follows).
            val openLanes = beginStripe(start.offer, index, toSend)
            val records = openLanes.records
            // With records every chunk carries its own CRC; the CRC of the whole body is built from them (no second pass).
            val chunkCrc = CRC32()
            var recordsCrc = 0L
            transferring = true
            touch()

            val produce: (Chunk) -> Boolean = { chunk ->
                val remaining = toSend - produced
                if (remaining <= 0) {
                    false
                } else {
                    val want = minOf(minOf(chunk.data.size, chunk.limit).toLong(), remaining).toInt()
                    var got = 0
                    if (!sourceDone) {
                        got = try {
                            FrameIO.readUpTo(stream, chunk.data, want)
                        } catch (_: Exception) {
                            -1
                        }
                        if (got < want) {
                            sourceDone = true
                            incomplete = true
                            got = maxOf(got, 0)
                        }
                    }
                    // What the source could not deliver is padded with zeros: the receiver drops the
                    // file (it is flagged incomplete) but the stream stays in sync.
                    if (got < want) {
                        Arrays.fill(chunk.data, got, want, 0.toByte())
                    }
                    if (records) {
                        chunkCrc.reset()
                        chunkCrc.update(chunk.data, 0, want)
                        chunk.crc = chunkCrc.value
                        recordsCrc = Crc32Combine.combine(recordsCrc, chunk.crc, want.toLong())
                    } else {
                        crc.update(chunk.data, 0, want)
                    }
                    chunk.length = want
                    produced += want
                    true
                }
            }

            var carriedBytes: LongArray? = null
            val stripeStartedAt = System.nanoTime()
            try {
                if (!records) {
                    synchronized(writeLock) {
                        ChunkPipe.run(
                            pool = pool,
                            expectedBytes = toSend,
                            cancel = cancel,
                            threadName = "wfp2p-read",
                            producer = produce,
                            consumer = { chunk ->
                                output.write(chunk.data, 0, chunk.length)
                                sent += chunk.length
                                tracker.batchBytes += chunk.length
                                touch()
                                tracker.emit(index, source.name, sent, source.size, force = false)
                            }
                        )
                    }
                } else {
                    // Verified records over the main connection and the lanes (if any), whichever is free.
                    val trackLock = Any()
                    carriedBytes = synchronized(writeLock) {
                        StripePipe.run(
                            outputs = listOf(output) + openLanes.sockets.map { it.getOutputStream() },
                            chunkSize = tuning.chunkSize,
                            bufferCount = tuning.queueDepth,
                            startOffset = offset,
                            calibrate = toSend > LaneTuner.BIG_FILE,
                            cancel = cancel,
                            threadName = "wfp2p-stripe-out",
                            producer = produce,
                            onWritten = { n ->
                                synchronized(trackLock) {
                                    sent += n
                                    tracker.batchBytes += n
                                    touch()
                                    tracker.emit(index, source.name, sent, source.size, force = false)
                                }
                            },
                            onAbort = { openLanes.sockets.forEach(::closeQuietly) },
                            // only a broken LANE switches striping off: a broken main link is the link's business
                            onWriterFailed = { i -> if (i > 0) lanes?.laneFailed(tuning.laneCoolDownMs) }
                        )
                    }
                }
            } finally {
                openLanes.sockets.forEach(::closeQuietly)
                if (openLanes.sockets.isNotEmpty()) {
                    lanes?.striping(null)
                }
            }
            val bodyCrc = if (records) recordsCrc else crc.value
            val carried = carriedBytes
            if (carried != null && openLanes.sockets.isNotEmpty()) {
                lanes?.reported(
                    StripeReport(
                        lanes = carried.mapIndexed { i, bytes -> LaneStat(if (i == 0) LaneKind.DIRECT else openLanes.kinds.getOrElse(i - 1) { LaneKind.DIRECT }, bytes) },
                        millis = (System.nanoTime() - stripeStartedAt) / 1_000_000,
                        peakBufferedBytes = 0L, // the receiver measures this
                        windowBytes = 0L,
                        sending = true
                    )
                )
            }
            transferring = false
            tracker.emit(index, source.name, sent, source.size, force = true)
            // The checksum of the WHOLE file: the receiver's stored part combined with the bytes sent now.
            val wholeCrc = Crc32Combine.combine(start.prefixCrc, bodyCrc, toSend)
            synchronized(writeLock) {
                FrameIO.write(output, FileEnd(wholeCrc, incomplete).toFrame())
                fileInProgress = false
            }
            val ack = FileAck.parse(awaitFrame(Protocol.TYPE_FILE_ACK, tuning.ackTimeoutMs, cancel))
            if (ack.index != index) {
                throw ProtocolException("Out-of-order acknowledgement")
            }
            if (ack.ok && !incomplete) {
                events.onFileFinished(index, source.name, FileState.DONE, null, null)
                return FileState.DONE
            }
            val message = if (incomplete) {
                "Could not read the whole file on this phone"
            } else {
                ack.message.ifEmpty { "The receiver could not store the file" }
            }
            events.onFileFinished(index, source.name, FileState.FAILED, message, null)
            return FileState.FAILED
        } finally {
            transferring = false
            synchronized(writeLock) {
                fileInProgress = false
            }
            try {
                stream.close()
            } catch (_: Exception) {
            }
        }
    }

    private class OpenLanes(val sockets: List<Socket>, val usbLanes: Int, val records: Boolean, val kinds: List<LaneKind> = emptyList())

    /**
     * Answers a lane offer: opens the lanes the plan asks for (those that fail are left out) and tells the receiver
     * how many came up and that the file follows as verified records. Without an offer nothing is sent and the file
     * follows as plain bytes.
     */
    @Throws(IOException::class)
    private fun beginStripe(offer: LaneOffer?, index: Int, toSend: Long): OpenLanes {
        if (offer == null) {
            return NO_LANES
        }
        val support = lanes
        var opened: List<Pair<LaneEndpoint, Socket>> = emptyList()
        if (support != null && support.isUsable() && tuning.maxLanes > 1 && toSend >= tuning.stripeMinBytes) {
            val acceptable = offer.endpoints.filter { it.isAcceptable(support.allowLoopback) }
            val plan = LanePlanner.plan(acceptable, minOf(offer.maxLanes, tuning.maxLanes))
            if (plan.isNotEmpty()) {
                opened = dialLanes(support, plan, offer.token)
                if (opened.isEmpty()) {
                    // nothing could be reached (a cable that is not a network, a firewall): do not retry for every file
                    support.laneFailed(tuning.laneCoolDownMs)
                }
            }
        }
        // a phone that has lanes switched on can always send verified records (even with no extra lane)
        val records = support != null
        try {
            write(StripeBegin(index, opened.size, records).toFrame())
        } catch (t: Throwable) {
            opened.forEach { closeQuietly(it.second) }
            throw t
        }
        val usb = opened.count { it.first.kind == LaneKind.USB }
        if (opened.isNotEmpty()) {
            support?.striping(StripeInfo(lanes = opened.size + 1, usbLanes = usb, sending = true))
        }
        return OpenLanes(opened.map { it.second }, usb, records, opened.map { it.first.kind })
    }

    /** Opens all lanes at the same time; the ones that did not make it within the timeout are dropped. */
    private fun dialLanes(support: LaneSupport, plan: List<LaneEndpoint>, token: String): List<Pair<LaneEndpoint, Socket>> {
        val slots = arrayOfNulls<Socket>(plan.size)
        val latch = CountDownLatch(plan.size)
        val abandoned = AtomicBoolean(false)
        for ((i, endpoint) in plan.withIndex()) {
            startThread("wfp2p-lane-dial") {
                try {
                    val socket = LaneClient.open(support.dialer, endpoint, token, i + 1, tuning)
                    synchronized(slots) {
                        if (abandoned.get()) closeQuietly(socket) else slots[i] = socket
                    }
                } catch (_: Throwable) {
                    // this lane is simply not used
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await(tuning.laneConnectTimeoutMs + 1_000L, TimeUnit.MILLISECONDS)
        synchronized(slots) {
            abandoned.set(true)
            return plan.indices.filter { slots[it] != null }.map { plan[it] to slots[it]!! }
        }
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    private companion object {
        val CLOSED = Any()
        private val NO_LANES = OpenLanes(emptyList(), 0, false)
    }
}
