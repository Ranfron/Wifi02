package wifip2p.ui.app.transfer

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

/**
 * Receiver half of one TCP connection. [serve] loops over incoming batches until the connection ends.
 *
 * Files are streamed straight into the [IncomingStore] and checksummed. Two rules keep transfers
 * robust:
 *  - a connection that breaks keeps the partial bytes (the sender continues from them later);
 *  - a file that cannot be stored is refused or dropped on its own - the rest of the batch goes on.
 *
 * Only a damaged file (checksum mismatch, incomplete source) throws its partial data away.
 */
class ReceiverSession(
    private val socket: Socket,
    private val store: IncomingStore,
    private val tuning: Tuning,
    private val events: SessionEvents,
    /** Null = lanes are off, or the sender is a build that does not understand them. */
    private val lanes: LaneSupport? = null
) : Closeable {

    private val input: InputStream = socket.getInputStream()
    private val output: OutputStream = socket.getOutputStream()
    private val writeLock = Any()
    private val pool = ChunkPool(tuning.chunkSize, tuning.queueDepth)
    private val closed = AtomicBoolean(false)

    private var batchActive = false
    private var batchTotal = 0L
    private var batchBytes = 0L
    private var batchFileLimit = 0
    private var batchFilesSeen = 0
    private var meter = SpeedMeter()
    private var lastEmitNanos = 0L

    /**
     * Fast files: once a file is verified and stored, publishing it (a MediaStore update on many phones) happens here
     * while the next file is already arriving. One thread, so files are published and acknowledged in order.
     */
    private var finisher: ExecutorService? = null
    private val finishing: MutableSet<String> = // newKeySet() needs Android 7
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    private fun runFinisher(key: String, task: () -> Unit) {
        val executor = finisher ?: Executors.newSingleThreadExecutor { r ->
            Thread(r, "wfp2p-finish").also { it.isDaemon = true }
        }.also { finisher = it }
        finishing.add(key)
        executor.execute {
            try {
                task()
            } catch (_: Throwable) {
                // the link may be gone already; the file itself is stored and the sender will find it next time
            } finally {
                finishing.remove(key)
            }
        }
    }

    /** Waits until every file handed to the finisher is published (and acknowledged, if the link still lives). */
    private fun drainFinisher() {
        val executor = finisher ?: return
        val latch = CountDownLatch(1)
        try {
            executor.execute { latch.countDown() }
            latch.await(60, TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
    }

    override fun close() {
        closed.set(true)
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    private fun write(frame: Frame) {
        synchronized(writeLock) {
            FrameIO.write(output, frame)
        }
    }

    /** Blocks until the sender disconnects; always ends with an exception (EOF on a clean close). */
    @Throws(IOException::class)
    fun serve(cancel: CancelToken) {
        startHeartbeat()
        try {
            while (true) {
                cancel.throwIfCancelled()
                // Silence from the sender for longer than this = dead. The sender heartbeats while idle.
                socket.soTimeout = tuning.deadAfterMs.toInt()
                val frame = FrameIO.read(input)
                when (frame.type) {
                    Protocol.TYPE_HEARTBEAT -> Unit
                    Protocol.TYPE_PROBE -> onProbe(Probe.parse(frame))
                    Protocol.TYPE_BATCH -> onBatch(BatchInfo.parse(frame))
                    Protocol.TYPE_FILE -> onFile(FileHeader.parse(frame), cancel)
                    Protocol.TYPE_BATCH_END -> {
                        batchActive = false
                        drainFinisher() // every file of the batch is published before the batch is reported
                        events.onBatchFinished()
                    }

                    else -> throw ProtocolException("Unexpected message ${frame.type}")
                }
            }
        } finally {
            // a verified file is published even when the link just broke
            drainFinisher()
            finisher?.shutdown()
            close()
        }
    }

    private fun startHeartbeat() {
        val thread = Thread({
            try {
                while (!closed.get()) {
                    Thread.sleep(tuning.heartbeatIntervalMs)
                    if (!closed.get()) {
                        write(Heartbeat.frame())
                    }
                }
            } catch (_: Throwable) {
                close()
            }
        }, "wfp2p-receiver-heartbeat")
        thread.isDaemon = true
        thread.start()
    }

    /** Link speed test: read the throw-away bytes as fast as they come, then say that they are all here. */
    @Throws(IOException::class)
    private fun onProbe(probe: Probe) {
        val scratch = ByteArray(tuning.chunkSize)
        var left = probe.bytes
        socket.soTimeout = tuning.stallTimeoutMs
        while (left > 0) {
            val n = input.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
            if (n < 0) {
                throw EOFException("The link test was cut short")
            }
            left -= n
        }
        write(ProbeDone(probe.id).toFrame())
    }

    @Throws(IOException::class)
    private fun onBatch(info: BatchInfo) {
        val free = try {
            store.availableBytes()
        } catch (_: Exception) {
            Long.MAX_VALUE
        }
        batchActive = false
        if (info.totalBytes > free) {
            write(
                BatchReply(
                    false,
                    "Not enough storage on the receiver (needs ${Formatters.size(info.totalBytes)}, " +
                            "free ${Formatters.size(free)})"
                ).toFrame()
            )
            return
        }
        batchActive = true
        batchTotal = info.totalBytes
        batchBytes = 0
        batchFileLimit = info.fileCount
        batchFilesSeen = 0
        meter = SpeedMeter()
        lastEmitNanos = 0
        write(BatchReply(true, "").toFrame())
        events.onBatchStarted(info.fileCount, info.totalBytes)
    }

    private fun emit(index: Int, name: String, fileBytes: Long, fileSize: Long, force: Boolean) {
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

    @Throws(IOException::class)
    private fun onFile(header: FileHeader, cancel: CancelToken) {
        // The storage check happened for the announced batch only: a peer must not be able to
        // sneak in more (or bigger) files than it announced.
        if (!batchActive || batchFilesSeen >= batchFileLimit || batchBytes + header.size > batchTotal) {
            throw ProtocolException("The sender did not follow the announced transfer")
        }
        batchFilesSeen++
        // keeps the folders of a sent folder ("Trip/day1/a.jpg"), but can never leave the receiving folder
        val name = FileNames.sanitizePath(header.name)
        val key = header.key.ifEmpty { "$name|${header.size}|${header.lastModified}" }
        val prefix = CRC32()

        val fast = header.optimistic
        if (fast && finishing.contains(key)) {
            drainFinisher() // the same file is still being published: wait, so it is seen as stored
        }
        val opened: Opened = try {
            store.open(key, name, header.size, header.mimeType, header.lastModified)
        } catch (e: Exception) {
            refuse(header, name, "Cannot create file: ${describeError(e)}", swallow = fast)
            return
        }
        val incoming: IncomingFile = when (opened) {
            is Opened.AlreadyStored -> {
                // Already complete here (the sender's acknowledgement was lost): it is not stored a second time.
                batchBytes += header.size
                events.onFileStarted(header.index, name, header.size)
                events.onFileFinished(header.index, name, FileState.DONE, "Already saved on this phone", opened.location)
                write(FileStart(header.index, header.size, 0L, "", alreadyStored = true).toFrame())
                if (fast) {
                    swallowBody(header.size) // the sender is already sending it
                }
                return
            }

            is Opened.Receiving -> opened.file
        }
        try {
            // The checksum must cover what is already stored; read it before accepting the resume.
            incoming.feedStoredBytes(prefix)
        } catch (_: Exception) {
            incoming.discard()
            refuse(header, name, "The stored part of this file was damaged - it starts again on the next try", swallow = fast)
            return
        }
        receiveInto(incoming, header, name, prefix, cancel, fast)
    }

    /** The sender learns the reason before it sends a single byte of this file. */
    @Throws(IOException::class)
    private fun refuse(header: FileHeader, name: String, reason: String, swallow: Boolean = false) {
        events.onFileStarted(header.index, name, header.size)
        events.onFileFinished(header.index, name, FileState.FAILED, reason, null)
        write(FileStart(header.index, 0, 0L, reason).toFrame())
        if (swallow) {
            swallowBody(header.size)
        }
    }

    /** Reads and throws away [bytes] of a body nobody needs (the stream stays in sync). */
    @Throws(IOException::class)
    private fun discardBytes(bytes: Long) {
        socket.soTimeout = tuning.stallTimeoutMs
        val scratch = ByteArray(minOf(tuning.chunkSize.toLong(), maxOf(bytes, 1L)).toInt())
        var left = bytes
        while (left > 0) {
            val n = input.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
            if (n < 0) {
                throw EOFException("Connection lost while skipping a file")
            }
            left -= n
        }
    }

    /** The whole optimistic body and its FILE_END, for a file that is not wanted. */
    @Throws(IOException::class)
    private fun swallowBody(size: Long) {
        discardBytes(size)
        FileEnd.parse(FrameIO.read(input))
        socket.soTimeout = tuning.deadAfterMs.toInt()
    }

    @Throws(IOException::class)
    private fun receiveInto(
        incoming: IncomingFile, header: FileHeader, name: String, prefix: CRC32, cancel: CancelToken,
        fast: Boolean = false
    ) {
        var open = true
        var reported = false
        var inbox: LaneInbox? = null
        var reader: StripeReader? = null
        var laneSockets: List<Socket> = emptyList()
        var laneKinds: List<LaneKind> = emptyList()
        var stripeStartedAt = 0L

        // Ends this file with a failure. The partial data is kept (resumable) or thrown away (damaged).
        fun finish(message: String, keepPartial: Boolean) {
            if (keepPartial) {
                incoming.suspend()
            } else {
                incoming.discard()
            }
            open = false
            reported = true
            events.onFileFinished(header.index, name, FileState.FAILED, message, null)
            write(FileAck(header.index, false, message).toFrame())
        }

        try {
            val offset = incoming.offset
            events.onFileStarted(header.index, name, header.size)
            val newBytes = header.size - offset
            val crc = CRC32() // covers only the bytes received now; the stored part is in [prefix]
            // A big file comes as verified records, possibly over several connections: say where the sender can
            // open extra ones (no addresses = none, e.g. while a bad lane is being avoided).
            var offer: LaneOffer? = null
            val support = lanes
            if (!fast && support != null && newBytes >= tuning.stripeMinBytes) {
                val canLanes = support.isUsable() && tuning.maxLanes > 1
                val endpoints = if (canLanes) {
                    support.local.endpoints(socket, support.server.port).take(LanePlanner.MAX_ENDPOINTS)
                } else {
                    emptyList()
                }
                val token = LaneTokens.create()
                if (endpoints.isNotEmpty()) {
                    inbox = support.server.expect(token, LanePlanner.MAX_LANES)
                }
                offer = LaneOffer(token, if (endpoints.isEmpty()) 1 else tuning.maxLanes, endpoints)
            }
            write(FileStart(header.index, offset, prefix.value, "", offer = offer).toFrame())
            batchBytes += offset // stored bytes count as received

            socket.soTimeout = tuning.stallTimeoutMs
            if (fast && offset > 0) {
                // the sender did not wait for this answer and sends the file from byte 0: skip what is stored already
                discardBytes(offset)
            }
            if (offer != null) {
                val begin = StripeBegin.parse(FrameIO.read(input))
                if (begin.index != header.index) {
                    throw ProtocolException("Out-of-order stripe start")
                }
                if (begin.lanes > 0) {
                    val waiting = inbox ?: throw ProtocolException("Lanes without an offer")
                    val arrived = waiting.awaitCount(begin.lanes, tuning.laneWaitMs)
                        ?: throw IOException("The extra connections did not come up")
                    laneSockets = arrived
                    for (lane in arrived) {
                        lane.soTimeout = tuning.stallTimeoutMs
                    }
                }
                if (begin.records) {
                    reader = StripeReader(
                        inputs = listOf(input) + laneSockets.map { it.getInputStream() },
                        startOffset = offset,
                        endOffset = header.size,
                        windowBytes = tuning.stripeWindowChunks.toLong() * tuning.chunkSize,
                        stallTimeoutMs = tuning.stallTimeoutMs.toLong(),
                        threadName = "wfp2p-stripe-in"
                    ).also { it.start() }
                    if (laneSockets.isNotEmpty()) {
                        // a lane that arrived on one of our USB addresses is a USB lane
                        val usbHosts = offer.endpoints.filter { it.kind == LaneKind.USB }.map { it.host }.toSet()
                        laneKinds = laneSockets.map {
                            if (it.localAddress?.hostAddress?.substringBefore('%') in usbHosts) LaneKind.USB else LaneKind.DIRECT
                        }
                        val usb = laneKinds.count { it == LaneKind.USB }
                        stripeStartedAt = System.nanoTime()
                        support?.striping(StripeInfo(lanes = laneSockets.size + 1, usbLanes = usb, sending = false))
                    }
                } else if (begin.lanes > 0) {
                    throw ProtocolException("Lanes without records")
                }
            }
            val stripes = reader
            var remaining = newBytes
            var received = offset
            var storageError: IOException? = null
            ChunkPipe.run(
                pool = pool,
                expectedBytes = remaining,
                cancel = cancel,
                threadName = "wfp2p-net-read",
                producer = { chunk ->
                    if (remaining <= 0) {
                        false
                    } else {
                        val want = minOf(chunk.data.size.toLong(), remaining).toInt()
                        val n = if (stripes != null) stripes.readUpTo(chunk.data, want) else FrameIO.readUpTo(input, chunk.data, want)
                        if (n < want) {
                            throw EOFException("Connection lost while receiving \"$name\"")
                        }
                        chunk.length = n
                        remaining -= n
                        true
                    }
                },
                consumer = { chunk ->
                    crc.update(chunk.data, 0, chunk.length)
                    if (storageError == null) {
                        try {
                            incoming.stream.write(chunk.data, 0, chunk.length)
                        } catch (e: IOException) {
                            // e.g. the storage is full: stop writing, keep reading so the stream stays in sync
                            storageError = e
                        }
                    }
                    received += chunk.length
                    batchBytes += chunk.length
                    emit(header.index, name, received, header.size, force = false)
                }
            )
            emit(header.index, name, received, header.size, force = true)
            // The main connection's own END marker must be read before the FILE_END frame that follows it.
            stripes?.awaitEnd(tuning.stallTimeoutMs.toLong())
            if (stripes != null && laneSockets.isNotEmpty()) {
                lanes?.reported(
                    StripeReport(
                        lanes = stripes.bytesPerInput().mapIndexed { i, bytes -> LaneStat(if (i == 0) LaneKind.DIRECT else laneKinds.getOrElse(i - 1) { LaneKind.DIRECT }, bytes) },
                        millis = (System.nanoTime() - stripeStartedAt) / 1_000_000,
                        peakBufferedBytes = stripes.peakBufferedBytes,
                        windowBytes = tuning.stripeWindowChunks.toLong() * tuning.chunkSize,
                        sending = false
                    )
                )
            }
            val end = FileEnd.parse(FrameIO.read(input))
            socket.soTimeout = tuning.deadAfterMs.toInt()

            // All bytes of this file are consumed, so the stream is in sync: nothing below ends the connection.
            val storage = storageError
            when {
                end.incomplete -> {
                    finish("The file was incomplete on the sending phone (it changed or could not be read)", keepPartial = false)
                    return
                }

                end.crc32 != Crc32Combine.combine(prefix.value, crc.value, newBytes) -> {
                    finish("Checksum mismatch - the partial data was removed, the next send starts again", keepPartial = false)
                    return
                }

                storage != null -> {
                    finish("Cannot save file: ${describeError(storage)}", keepPartial = true)
                    return
                }
            }
            if (fast) {
                // Verified and stored. Publishing the file is slow on some phones, so it is done in the background while
                // the next file (already on its way) is read.
                open = false
                reported = true
                val index = header.index
                val key = header.key.ifEmpty { "$name|${header.size}|${header.lastModified}" }
                runFinisher(key) {
                    val published = try {
                        incoming.stream.flush()
                        incoming.commit()
                    } catch (e: Exception) {
                        val message = "Cannot save file: ${describeError(e)}"
                        incoming.suspend()
                        events.onFileFinished(index, name, FileState.FAILED, message, null)
                        try {
                            write(FileAck(index, false, message).toFrame())
                        } catch (_: IOException) {
                        }
                        return@runFinisher
                    }
                    events.onFileFinished(index, name, FileState.DONE, null, published)
                    try {
                        write(FileAck(index, true, "").toFrame())
                    } catch (_: IOException) {
                    }
                }
                return
            }
            val location = try {
                incoming.stream.flush()
                incoming.commit()
            } catch (e: Exception) {
                finish("Cannot save file: ${describeError(e)}", keepPartial = true)
                return
            }
            open = false
            reported = true
            events.onFileFinished(header.index, name, FileState.DONE, null, location)
            write(FileAck(header.index, true, "").toFrame())
        } catch (t: Throwable) {
            // only a broken LANE switches striping off: a broken main link is the link's business
            if ((reader?.failedInput ?: -1) > 0) {
                lanes?.laneFailed(tuning.laneCoolDownMs)
            }
            // A broken connection keeps the partial data: the sender continues from it later.
            if (open) {
                incoming.suspend()
            }
            if (!reported) {
                val cancelled = t is CancelledException || cancel.cancelled
                events.onFileFinished(
                    header.index, name,
                    if (cancelled) FileState.CANCELLED else FileState.INTERRUPTED,
                    describeError(t), null
                )
            }
            if (t is IOException) {
                throw t
            }
            throw IOException(describeError(t), t)
        } finally {
            reader?.close()
            laneSockets.forEach {
                try {
                    it.close()
                } catch (_: IOException) {
                }
            }
            if (laneSockets.isNotEmpty()) {
                lanes?.striping(null)
            }
            inbox?.let { lanes?.server?.forget(it.token) }
        }
    }
}
