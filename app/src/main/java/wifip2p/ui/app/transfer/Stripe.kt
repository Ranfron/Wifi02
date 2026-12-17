package wifip2p.ui.app.transfer

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.TreeMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A big file is a series of VERIFIED records, each on whichever connection was free:
 * `[offset:8][length:4][crc32:4][bytes]` (big-endian). The CRC-32 covers the record's bytes, so the receiver knows
 * about a damaged chunk the moment it arrives - and keeps everything before it. A record with length 0 ends that
 * connection's part. Records of one connection always have rising offsets, which is what lets the receiver put the
 * file back together with a small, bounded buffer.
 */
object StripeIO {
    const val HEADER_BYTES = 16

    /** A hostile sender cannot make the receiver allocate more than this per record. */
    const val MAX_RECORD = 4 * 1024 * 1024

    @Throws(IOException::class)
    fun writeRecord(out: OutputStream, offset: Long, data: ByteArray, length: Int, crc: Long) {
        require(length in 1..MAX_RECORD) { "Invalid stripe length" }
        out.write(header(offset, length, crc))
        out.write(data, 0, length)
    }

    /** Computes the CRC itself (the sender already has it per chunk and passes it; this is for everybody else). */
    @Throws(IOException::class)
    fun writeRecord(out: OutputStream, offset: Long, data: ByteArray, length: Int) {
        writeRecord(out, offset, data, length, crcOf(data, length))
    }

    @Throws(IOException::class)
    fun writeEnd(out: OutputStream) {
        out.write(header(0L, 0, 0L))
        out.flush()
    }

    fun crcOf(data: ByteArray, length: Int): Long = java.util.zip.CRC32().also { it.update(data, 0, length) }.value

    private fun header(offset: Long, length: Int, crc: Long): ByteArray {
        val h = ByteArray(HEADER_BYTES)
        for (i in 0 until 8) {
            h[i] = (offset ushr (56 - 8 * i)).toByte()
        }
        h[8] = (length ushr 24).toByte()
        h[9] = (length ushr 16).toByte()
        h[10] = (length ushr 8).toByte()
        h[11] = length.toByte()
        h[12] = (crc ushr 24).toByte()
        h[13] = (crc ushr 16).toByte()
        h[14] = (crc ushr 8).toByte()
        h[15] = crc.toByte()
        return h
    }

    internal fun offsetOf(h: ByteArray): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (h[i].toLong() and 0xFF)
        }
        return v
    }

    internal fun crcOf(h: ByteArray): Long =
        ((h[12].toLong() and 0xFF) shl 24) or ((h[13].toLong() and 0xFF) shl 16) or
                ((h[14].toLong() and 0xFF) shl 8) or (h[15].toLong() and 0xFF)

    internal fun lengthOf(h: ByteArray): Int =
        ((h[8].toInt() and 0xFF) shl 24) or ((h[9].toInt() and 0xFF) shl 16) or
                ((h[10].toInt() and 0xFF) shl 8) or (h[11].toInt() and 0xFF)
}

/**
 * Sender: one producer reads the file in order into chunks; one writer thread per connection takes the next
 * chunk whenever its connection is free and writes it as a record. So a fast connection (a USB cable) takes more
 * chunks than a slow one, with no tuning. Memory is bounded by the number of chunks.
 */
/** A record arrived whose bytes do not match its CRC-32: everything before it is verified and kept, from it on is not. */
class RecordCorruptException(val offset: Long) : IOException("Damaged data at byte $offset")

object StripePipe {
    private const val POLL_MS = 100L
    private const val WIND_DOWN_MS = 2_000L
    private val END = Chunk(0)

    /**
     * @param outputs the connections, the main one first; each receives its own END record at the end
     * @param producer same contract as [ChunkPipe.run]: fills a chunk, false = nothing more
     * @param onWritten called (from writer threads, so it must be thread-safe) after a chunk was fully written
     * @param onAbort called once when the transfer is cancelled or one connection fails: close the extra lanes
     * @param onWriterFailed which connection failed first (0 = the main one), so the caller can blame the right one
     * @return how many bytes of the file each connection carried (same order as [outputs])
     */
    @Throws(Exception::class)
    fun run(
        outputs: List<OutputStream>,
        calibrate: Boolean = false,
        chunkSize: Int,
        bufferCount: Int,
        startOffset: Long,
        cancel: CancelToken,
        threadName: String,
        producer: (Chunk) -> Boolean,
        onWritten: (Int) -> Unit,
        onAbort: () -> Unit,
        onWriterFailed: (Int) -> Unit = {}
    ): LongArray {
        require(outputs.isNotEmpty() && chunkSize > 0)
        val carried = java.util.concurrent.atomic.AtomicLongArray(outputs.size)
        val buffers = maxOf(bufferCount, outputs.size * 2 + 2)
        val free = ArrayBlockingQueue<Chunk>(buffers)
        repeat(buffers) { free.add(Chunk(chunkSize)) }
        // room for every chunk in circulation plus one END per writer, so offering never blocks
        val full = ArrayBlockingQueue<Chunk>(buffers + outputs.size)
        val abort = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        val running = CountDownLatch(outputs.size + 1)
        val tuner = LaneTuner(outputs.size, calibrate)
        LiveStats.out.begin()
        val readerDone = AtomicBoolean(false)

        fun fail(t: Throwable) {
            if (failure.compareAndSet(null, t)) {
                abort.set(true)
                try {
                    onAbort()
                } catch (_: Throwable) {
                }
            }
        }

        val threads = ArrayList<Thread>()
        threads.add(Thread({
            ThreadTuning.apply()
            try {
                var position = startOffset
                while (!abort.get()) {
                    val chunk = free.poll(POLL_MS, TimeUnit.MILLISECONDS) ?: continue
                    chunk.limit = tuner.chunkLimit
                    if (!producer(chunk)) {
                        break
                    }
                    chunk.offset = position
                    position += chunk.length
                    full.put(chunk)
                }
            } catch (t: Throwable) {
                fail(t)
            } finally {
                readerDone.set(true)
                repeat(outputs.size) { full.offer(END) }
                running.countDown()
            }
        }, "$threadName-read"))

        for ((i, out) in outputs.withIndex()) {
            threads.add(Thread({
                ThreadTuning.apply()
                try {
                    var sentAt = System.nanoTime()
                    while (!abort.get()) {
                        if (i >= tuner.active && !readerDone.get() &&
                            System.nanoTime() - sentAt < LaneTuner.KEEP_ALIVE_MS * 1_000_000
                        ) {
                            Thread.sleep(50)
                            continue
                        }
                        val chunk = full.poll(POLL_MS, TimeUnit.MILLISECONDS) ?: continue
                        if (chunk === END) {
                            StripeIO.writeEnd(out)
                            break
                        }
                        StripeIO.writeRecord(out, chunk.offset, chunk.data, chunk.length, chunk.crc)
                        carried.addAndGet(i, chunk.length.toLong())
                        sentAt = System.nanoTime()
                        onWritten(chunk.length)
                        free.offer(chunk)
                    }
                } catch (t: Throwable) {
                    if (failure.get() == null && !abort.get()) {
                        try {
                            onWriterFailed(i)
                        } catch (_: Throwable) {
                        }
                    }
                    fail(t)
                } finally {
                    running.countDown()
                }
            }, "$threadName-write-$i"))
        }
        threads.forEach {
            it.isDaemon = true
            it.start()
        }

        var abortedAt = 0L
        while (!running.await(POLL_MS, TimeUnit.MILLISECONDS)) {
            var total = 0L
            for (i in outputs.indices) total += carried.get(i)
            if (!readerDone.get()) tuner.sample(total)
            LiveStats.out.report(carried, minOf(tuner.active, outputs.size), minOf(tuner.chunkLimit, chunkSize))
            if (cancel.cancelled) {
                fail(CancelledException())
            }
            if (abort.get()) {
                val now = System.nanoTime() / 1_000_000
                if (abortedAt == 0L) {
                    abortedAt = now
                } else if (now - abortedAt > WIND_DOWN_MS) {
                    break // a writer is stuck in a dead socket; the caller closes the connections
                }
            }
        }
        failure.get()?.let { throw it }
        var through = 0L
        for (i in outputs.indices) through += carried.get(i)
        LiveStats.out.finish(through)
        cancel.throwIfCancelled()
        return LongArray(outputs.size) { carried.get(it) }
    }
}

/**
 * Receiver: one thread per connection parses records and hands them to the file's single consumer, in file order.
 *
 * Every record is checked against its CRC-32 BEFORE it is let in, on the thread of its own connection (so the
 * checking is spread over the lanes). A damaged record fails the transfer at that point; the consumer still receives
 * everything that is verified and contiguous before it, so the caller can keep that part and resume from it.
 *
 * Memory is bounded: a record is let in only while the out-of-order data stays under [windowBytes] - except the
 * record the consumer is waiting for, which is always let in (so a full window can never deadlock: every
 * connection delivers records in rising order, so the record that is missing is always at the head of its
 * connection).
 *
 * Every violation (a record outside the file, overlapping another, a bad length) fails the transfer.
 */
class StripeReader(
    private val inputs: List<InputStream>,
    private val startOffset: Long,
    private val endOffset: Long,
    private val windowBytes: Long,
    private val stallTimeoutMs: Long,
    private val threadName: String
) {
    private class Piece(val offset: Long, val data: ByteArray, val length: Int) {
        var position = 0
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val pieces = TreeMap<Long, Piece>()
    private val spare = ConcurrentLinkedQueue<ByteArray>()

    /** End of the unbroken run of data received so far (it starts at [startOffset]). The record that begins here is the one the consumer needs. */
    private var contiguousEnd = startOffset
    private var buffered = 0L
    private var failure: Throwable? = null
    private var closed = false
    private var finishedReaders = 0
    private var lastActivityNanos = System.nanoTime()

    private val carried = java.util.concurrent.atomic.AtomicLongArray(inputs.size)

    /** How many bytes of the file each connection delivered (verified records only), in the order of the inputs. */
    fun bytesPerInput(): LongArray = LongArray(inputs.size) { carried.get(it) }

    /** The most out-of-order data held at once: close to the window means a slow connection held the others back. */
    @Volatile
    var peakBufferedBytes = 0L
        private set

    /** Which connection failed first (0 = the main one), -1 when none did. A lane that breaks must not be blamed on the main link. */
    @Volatile
    var failedInput = -1
        private set

    // touched by the consumer thread only
    private var deliver = startOffset
    private var current: Piece? = null

    fun start() {
        for ((i, input) in inputs.withIndex()) {
            val thread = Thread({ ThreadTuning.apply(); readerLoop(i, input) }, "$threadName-$i")
            thread.isDaemon = true
            thread.start()
        }
    }

    /** Stops waiting. The connections themselves are closed by the caller. */
    fun close() {
        lock.withLock {
            closed = true
            changed.signalAll()
        }
    }

    /**
     * Copies the next bytes of the file, in order, into [buffer]; reads until [length] bytes are there or the
     * file is complete. Returns the number of bytes (less than [length] only at the end of the file).
     */
    @Throws(IOException::class)
    fun readUpTo(buffer: ByteArray, length: Int): Int {
        var total = 0
        while (total < length) {
            var piece = current
            if (piece == null) {
                if (deliver >= endOffset) {
                    break
                }
                piece = awaitPiece()
                current = piece
            }
            val n = minOf(length - total, piece.length - piece.position)
            System.arraycopy(piece.data, piece.position, buffer, total, n)
            piece.position += n
            deliver += n
            total += n
            lock.withLock {
                buffered -= n
                lastActivityNanos = System.nanoTime()
                changed.signalAll()
            }
            if (piece.position == piece.length) {
                if (spare.size < SPARE_BUFFERS) {
                    spare.offer(piece.data)
                }
                current = null
            }
        }
        return total
    }

    /**
     * Waits until every connection has ended its part. Call it after the last byte was read and before the
     * main connection is read again (its reader thread may still hold the end marker).
     */
    @Throws(IOException::class)
    fun awaitEnd(timeoutMs: Long) {
        lock.withLock {
            var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (finishedReaders < inputs.size) {
                throwFailure()
                if (left <= 0) {
                    throw SocketTimeoutException("The stripes did not end")
                }
                left = changed.awaitNanos(left)
            }
            throwFailure()
            if (deliver != endOffset || contiguousEnd != endOffset || pieces.isNotEmpty()) {
                throw ProtocolException("The stripes did not cover the file")
            }
        }
    }

    // ---- consumer side ---------------------------------------------------------------------------

    private fun awaitPiece(): Piece {
        lock.lock()
        try {
            while (true) {
                if (closed) {
                    throw IOException("The transfer was closed")
                }
                // verified data that is already here is handed over even after a failure: the caller keeps it
                pieces.remove(deliver)?.let { return it }
                throwFailure()
                if (finishedReaders == inputs.size) {
                    throw EOFException("The stripes ended before the whole file arrived")
                }
                changed.await(POLL_MS, TimeUnit.MILLISECONDS)
                if ((System.nanoTime() - lastActivityNanos) / 1_000_000 > stallTimeoutMs) {
                    throw SocketTimeoutException("The transfer stalled")
                }
            }
        } finally {
            lock.unlock()
        }
    }

    // ---- reader threads --------------------------------------------------------------------------

    private fun readerLoop(index: Int, input: InputStream) {
        try {
            val header = ByteArray(StripeIO.HEADER_BYTES)
            val check = java.util.zip.CRC32()
            while (true) {
                FrameIO.readFully(input, header, header.size)
                val length = StripeIO.lengthOf(header)
                if (length == 0) {
                    break // this connection's END
                }
                val offset = StripeIO.offsetOf(header)
                if (length < 0 || length > StripeIO.MAX_RECORD) {
                    throw ProtocolException("Invalid stripe length")
                }
                if (offset < startOffset || offset > endOffset || length > endOffset - offset) {
                    throw ProtocolException("A stripe lies outside the file")
                }
                val expected = StripeIO.crcOf(header)
                val buffer = reserve(offset, length)
                FrameIO.readFully(input, buffer, length)
                check.reset()
                check.update(buffer, 0, length)
                if (check.value != expected) {
                    throw RecordCorruptException(offset)
                }
                publish(offset, length, buffer)
                carried.addAndGet(index, length.toLong())
                LiveStats.incoming.report(carried, -1, length)
            }
            lock.withLock {
                finishedReaders++
                lastActivityNanos = System.nanoTime()
                changed.signalAll()
            }
        } catch (t: Throwable) {
            fail(t, index)
        }
    }

    /** Waits for room (see the class comment), counts the record and returns a buffer for its bytes. */
    private fun reserve(offset: Long, length: Int): ByteArray {
        lock.withLock {
            while (true) {
                throwFailure()
                if (offset == contiguousEnd || buffered + length <= windowBytes) {
                    break
                }
                changed.await(POLL_MS, TimeUnit.MILLISECONDS)
            }
            buffered += length
            if (buffered > peakBufferedBytes) {
                peakBufferedBytes = buffered
            }
        }
        val reused = spare.poll()
        return if (reused != null && reused.size >= length) reused else ByteArray(length)
    }

    private fun publish(offset: Long, length: Int, data: ByteArray) {
        lock.withLock {
            if (offset < contiguousEnd) {
                throw ProtocolException("A stripe overlaps data that already arrived")
            }
            val before = pieces.floorEntry(offset)
            val after = pieces.ceilingEntry(offset)
            if ((before != null && before.value.offset + before.value.length > offset) ||
                (after != null && after.key < offset + length)
            ) {
                throw ProtocolException("Two stripes overlap")
            }
            pieces[offset] = Piece(offset, data, length)
            if (offset == contiguousEnd) {
                contiguousEnd = offset + length
                while (true) {
                    val next = pieces[contiguousEnd] ?: break
                    contiguousEnd += next.length
                }
            }
            lastActivityNanos = System.nanoTime()
            changed.signalAll()
        }
    }

    private fun fail(t: Throwable, index: Int) {
        lock.withLock {
            if (failure == null) {
                failure = t
                failedInput = index
            }
            changed.signalAll()
        }
    }

    /** Callers hold [lock]. */
    private fun throwFailure() {
        failure?.let { throw if (it is IOException) it else IOException(it.message ?: it.javaClass.simpleName, it) }
        if (closed) {
            throw IOException("The transfer was closed")
        }
    }

    private companion object {
        const val POLL_MS = 100L
        const val SPARE_BUFFERS = 24
    }
}
