package wifip2p.ui.app.transfer

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * Keeps a two-way transfer link alive on top of an existing Wi-Fi network between two phones.
 *
 * A link consists of TWO independent TCP connections, one per direction:
 *  - the SEND channel carries the files this phone sends,
 *  - the RECEIVE channel carries the files this phone receives.
 * Both phones can send and receive at the same time, and a problem in one direction does not
 * disturb the other.
 *
 * Which phone listens ([startHost]) and which one connects ([startGuest]) is a question of the
 * network only. The guest opens both connections and says in its HELLO which direction each one is.
 *
 * The link heals itself: when a channel ends (cancel, silence, network change) the guest connects it
 * again with exponential backoff, and the host accepts again, until [stop] is called.
 */
class DuplexLink(
    private val deviceName: String,
    private val tuning: Tuning,
    private val store: IncomingStore,
    outRaw: SessionEvents,
    inRaw: SessionEvents,
    private val listener: LinkListener,
    /** This installation's id, sent in the HELLO ("" = none). */
    private val deviceId: String = "",
    /** Lets big files use several connections, USB included. Null = one connection per direction, as before. */
    private val lanes: LaneSupport? = null
) {
    /** What this build tells the other phone it can do. */
    private val myCaps: Int = Protocol.CAP_PROBE or Protocol.CAP_NOTES or
        (if (tuning.fastFileMaxBytes > 0) Protocol.CAP_FAST_FILES else 0) or
        (if (lanes != null) Protocol.CAP_LANES or Protocol.CAP_VERIFIED else 0)

    // The app's callbacks are guarded: an exception in the UI is reported, never allowed to break the link.
    private val outEvents = GuardedEvents(outRaw, ::reportInternal)
    private val inEvents = GuardedEvents(inRaw, ::reportInternal)

    private class Slot {
        val socket = AtomicReference<Socket?>(null)
        val generation = AtomicInteger(0)

        @Volatile
        var cancel = CancelToken()
    }

    private val stopped = AtomicBoolean(false)
    private val sendSlot = Slot()
    private val receiveSlot = Slot()
    private val sender = AtomicReference<SenderSession?>(null)
    private val admission = Admission(tuning.admissionIdleMs)

    /** Host side: the nonce of the current QR code. Null accepts every guest; an empty token (found by search) is accepted. */
    @Volatile
    var accessToken: String? = null

    /**
     * Host side, for a network anybody can join (hotspot, router): the token is the only thing that keeps strangers out,
     * so a guest WITHOUT the exact token is refused - an empty token is not accepted, and an unknown guest is dropped
     * without a message on the screen (anybody on the network could otherwise fill it with warnings).
     */
    @Volatile
    var strictToken: Boolean = false

    /** Guest side: the nonce of the QR code this phone scanned. Empty when the host was found by search. */
    @Volatile
    var guestToken: String = ""

    /**
     * Guest side: a token made fresh for every connection attempt (a remembered phone's proof changes every minute).
     * Wins over [guestToken] when set.
     */
    @Volatile
    var guestTokenSource: (() -> String)? = null

    /** Host side: the token the last accepted guest presented (the QR code's, a remembered phone's proof, or empty). */
    @Volatile
    var lastAcceptedToken: String = ""

    /** Host side: a token that is not the QR code's may still be a remembered phone's proof. */
    @Volatile
    var trustedCheck: ((String) -> Boolean)? = null

    /**
     * Same-network mode with encryption switched on: every connection of this link goes through it ([LinkSecurity]).
     * Set before [startHost] / [startGuest]; null = plain connections, exactly as before.
     */
    @Volatile
    var security: LinkSecurity? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    private val sendExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread({ ThreadTuning.apply(); runnable.run() }, "wfp2p-send").also { it.isDaemon = true }
    }

    /** Group owner side: wait for the other phone. */
    fun startHost(port: Int = Protocol.PORT) {
        lanes?.server?.start()
        startThread("wfp2p-host") { hostLoop(port) }
    }

    /** Client side: connect both channels to the host at [address]. */
    fun startGuest(address: String, port: Int = Protocol.PORT) {
        lanes?.server?.start()
        startThread("wfp2p-guest-send") { guestLoop(ChannelDirection.SEND, address, port) }
        startThread("wfp2p-guest-receive") { guestLoop(ChannelDirection.RECEIVE, address, port) }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) {
            return
        }
        sendSlot.cancel.cancel()
        receiveSlot.cancel.cancel()
        closeQuietly(serverSocket)
        closeQuietly(sendSlot.socket.get())
        closeQuietly(receiveSlot.socket.get())
        closeQuietly(notes.get())
        sendExecutor.shutdownNow()
        lanes?.server?.close()
    }

    /**
     * Queues [sources] for sending to the other phone. Returns false when the send channel is not
     * ready. Batches are executed one after the other.
     */
    fun send(sources: List<SendSource>): Boolean {
        if (stopped.get()) {
            return false
        }
        val session = sender.get() ?: return false
        if (session.isClosed) {
            return false
        }
        val cancel = sendSlot.cancel
        try {
            sendExecutor.execute {
                if (!session.isClosed && !cancel.cancelled) {
                    session.sendBatch(sources, cancel)
                }
            }
        } catch (_: RejectedExecutionException) {
            return false
        }
        return true
    }

    /** What the phone on the other end of the SEND channel said it can do in its HELLO. */
    @Volatile
    private var sendPeerCaps = 0

    /**
     * Link speed test over the send channel: [bytes] of throw-away data, measured with no disk and no checksum in the
     * way. [onResult] gets the result, or null when the test failed. Returns false when it cannot start (no connection,
     * or the other phone's app is too old to answer). The test waits for a file that is being sent, it does not cut in.
     */
    fun probe(bytes: Long, onResult: (ProbeResult?) -> Unit): Boolean {
        if (stopped.get() || sendPeerCaps and Protocol.CAP_PROBE == 0) {
            return false
        }
        val session = sender.get() ?: return false
        if (session.isClosed) {
            return false
        }
        val cancel = sendSlot.cancel
        try {
            sendExecutor.execute {
                val result = try {
                    if (session.isClosed || cancel.cancelled) null else session.probe(bytes, cancel)
                } catch (_: Exception) {
                    null
                }
                try {
                    onResult(result)
                } catch (_: Exception) {
                    // a listener that throws must not stop the send thread
                }
            }
        } catch (_: RejectedExecutionException) {
            return false
        }
        return true
    }

    /** Stops everything this phone is sending. The partial data stays on the other side. */
    fun cancelSending() {
        sendSlot.cancel.cancel()
        closeQuietly(sendSlot.socket.get())
    }

    /** Stops everything this phone is receiving. The partial data is kept for a later resume. */
    fun cancelReceiving() {
        receiveSlot.cancel.cancel()
        closeQuietly(receiveSlot.socket.get())
    }

    // ---- host ------------------------------------------------------------------------------------

    private fun hostLoop(port: Int) {
        val server = ServerSocket()
        try {
            server.reuseAddress = true // must be set BEFORE bind() to have any effect
            if (tuning.socketBufferSize > 0) {
                server.receiveBufferSize = tuning.socketBufferSize
            }
            bindWithRetry(server, port)
            serverSocket = server
            if (stopped.get()) {
                return
            }
            tell { onListening() }
            while (!stopped.get()) {
                val client = try {
                    server.accept()
                } catch (e: SocketException) {
                    if (stopped.get()) {
                        break
                    }
                    throw e
                }
                spawn("wfp2p-session") { handleIncoming(client) }
            }
        } finally {
            closeQuietly(server)
        }
    }

    private fun bindWithRetry(server: ServerSocket, port: Int) {
        var attempt = 0
        while (true) {
            try {
                server.bind(InetSocketAddress(port))
                return
            } catch (e: IOException) {
                attempt++
                if (attempt >= 6 || stopped.get()) {
                    throw IOException("Cannot listen on port $port: ${e.message}", e)
                }
                sleepQuietly(300)
            }
        }
    }

    private fun handleIncoming(raw: Socket) {
        var socket = raw
        try {
            SocketOptions.apply(raw, tuning)
            // encrypted link: the TLS handshake comes first, then the normal HELLO runs inside it
            security?.let { socket = it.wrapAccepted(raw, tuning.handshakeTimeoutMs) }
            val guest = Handshake.asHost(
                socket,
                deviceName,
                tuning.handshakeTimeoutMs,
                tokenOk = { token ->
                    val accepted = if (strictToken) {
                        val expected = accessToken
                        (expected != null && token.isNotEmpty() &&
                                java.security.MessageDigest.isEqual(token.toByteArray(), expected.toByteArray())) ||
                            // a remembered phone proves itself with a token of its own instead of the QR code's
                            (token.isNotEmpty() && trustedCheck?.invoke(token) == true)
                    } else {
                        token.isEmpty() || accessToken == null || token == accessToken ||
                            (token.isNotEmpty() && trustedCheck?.invoke(token) == true)
                    }
                    if (accepted) {
                        lastAcceptedToken = token
                    }
                    accepted
                },
                deviceId = deviceId,
                caps = myCaps
            ) {
                admission.admit(raw.inetAddress)
            }
            // The guest proved the token: from now on this link belongs to the phone behind this certificate
            security?.let { if (!it.learnPeer(socket)) throw IOException("Unknown phone") }
            // The guest sends on its SENDER connection: that is where this phone receives, and vice versa.
            if (guest.role == Protocol.ROLE_CONTROL) {
                runNotes(socket)
            } else if (guest.role == Protocol.ROLE_SENDER) {
                runReceive(socket, guest)
            } else {
                runSend(socket, guest)
            }
        } catch (_: VersionMismatchException) {
            tell { onIncompatible() }
        } catch (_: StaleCodeException) {
            if (!strictToken) {
                tell { onStaleCode() }
            }
        } catch (_: Throwable) {
            // not admitted, bad HELLO, timeout, or the channel simply ended: drop the connection
        } finally {
            closeQuietly(socket)
            closeQuietly(raw)
        }
    }

    // ---- notes -----------------------------------------------------------------------------------

    private val notes = AtomicReference<Socket?>(null)
    private val notesStarted = AtomicBoolean(false)

    /** A short message from the other phone (called on a link thread). */
    @Volatile
    var onNote: ((String) -> Unit)? = null

    /** False when there is no note connection; then send the normal way. Not for the main thread. */
    fun sendNote(text: String): Boolean {
        val socket = notes.get() ?: return false
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > Protocol.MAX_PAYLOAD) return false
        return try {
            synchronized(notes) {
                val out = socket.getOutputStream()
                FrameIO.write(out, Frame(Protocol.TYPE_NOTE, bytes))
                out.flush()
            }
            true
        } catch (_: IOException) {
            closeQuietly(socket)
            false
        }
    }

    private fun runNotes(socket: Socket) {
        socket.soTimeout = 0
        closeQuietly(notes.getAndSet(socket))
        try {
            val input = socket.getInputStream()
            while (!stopped.get()) {
                val frame = FrameIO.read(input)
                if (frame.type == Protocol.TYPE_NOTE) onNote?.invoke(String(frame.payload, Charsets.UTF_8))
            }
        } finally {
            notes.compareAndSet(socket, null)
        }
    }

    private fun noteLoop(address: String, port: Int) {
        while (!stopped.get()) {
            val raw = Socket()
            var socket: Socket = raw
            try {
                raw.connect(InetSocketAddress(address, port), tuning.connectTimeoutMs)
                security?.let { socket = it.wrapConnected(raw, address, port, tuning.handshakeTimeoutMs) }
                Handshake.asGuest(socket, Protocol.ROLE_CONTROL, deviceName, tuning.handshakeTimeoutMs, guestTokenSource?.invoke() ?: guestToken, deviceId, myCaps)
                runNotes(socket)
            } catch (_: IOException) {
                // the link is down; try again below
            } finally {
                closeQuietly(socket)
                closeQuietly(raw)
            }
            sleepQuietly(2_000)
        }
    }

    // ---- guest -----------------------------------------------------------------------------------

    private fun guestLoop(direction: ChannelDirection, address: String, port: Int) {
        var attempts = 0
        while (!stopped.get()) {
            val raw = Socket()
            var socket: Socket = raw
            val host: Hello
            try {
                raw.connect(InetSocketAddress(address, port), tuning.connectTimeoutMs)
                SocketOptions.apply(raw, tuning)
                security?.let { socket = it.wrapConnected(raw, address, port, tuning.handshakeTimeoutMs) }
                val myRole = if (direction == ChannelDirection.SEND) Protocol.ROLE_SENDER else Protocol.ROLE_RECEIVER
                host = Handshake.asGuest(socket, myRole, deviceName, tuning.handshakeTimeoutMs, guestTokenSource?.invoke() ?: guestToken, deviceId, myCaps)
                attempts = 0
                // only a phone that understands notes gets the third connection
                if (host.caps and Protocol.CAP_NOTES != 0 && notesStarted.compareAndSet(false, true)) {
                    startThread("wfp2p-guest-notes") { noteLoop(address, port) }
                }
            } catch (_: VersionMismatchException) {
                closeQuietly(socket)
                tell { onIncompatible() }
                sleepQuietly(tuning.reconnectMaxMs) // keep trying: the other phone may be updated later
                continue
            } catch (_: IOException) {
                closeQuietly(socket)
                attempts++
                if (direction == ChannelDirection.SEND && attempts == tuning.unreachableAfterAttempts) {
                    tell { onHostUnreachable() }
                }
                sleepQuietly(backoffMs(attempts))
                continue
            }
            try {
                if (direction == ChannelDirection.SEND) {
                    runSend(socket, host)
                } else {
                    runReceive(socket, host)
                }
            } finally {
                closeQuietly(socket)
            }
            if (!stopped.get()) {
                sleepQuietly(backoffMs(1))
            }
        }
    }

    /** Exponential backoff from [Tuning.reconnectMinMs] up to [Tuning.reconnectMaxMs], with jitter. */
    private fun backoffMs(attempts: Int): Long {
        val exponent = minOf(attempts - 1, 10)
        val delay = minOf(tuning.reconnectMinMs * (1L shl exponent), tuning.reconnectMaxMs)
        return delay + Random.nextLong(0, delay / 4 + 1)
    }

    // ---- channels (same code on both sides) -------------------------------------------------------

    /** This phone SENDS on [socket]. Blocks until the connection is gone. */
    private fun runSend(socket: Socket, peer: Hello) {
        val slot = sendSlot
        val generation = slot.generation.incrementAndGet()
        fun current() = slot.generation.get() == generation && !stopped.get()

        closeQuietly(slot.socket.getAndSet(socket)) // the newest connection wins
        val cancel = CancelToken()
        slot.cancel = cancel
        sendPeerCaps = peer.caps
        val session = SenderSession(
            socket, tuning, outEvents, lanesFor(peer),
            fastFiles = tuning.fastFileMaxBytes > 0 && Protocol.supportsFastFiles(peer.caps)
        )
        admission.opened()
        try {
            session.start()
            sender.set(session)
            if (current()) {
                tell { onChannel(ChannelDirection.SEND, true, peer.deviceName, peer.deviceId, null) }
            }
            session.awaitClosed()
            session.awaitIdle(2_000) // let a running batch report why its files were interrupted first
            if (current()) {
                tell { onChannel(ChannelDirection.SEND, false, peer.deviceName, peer.deviceId, session.cause?.let { "Connection closed ($it)" } ?: "Connection closed") }
            }
        } catch (t: Throwable) {
            if (current()) {
                tell { onChannel(ChannelDirection.SEND, false, peer.deviceName, peer.deviceId, describe(t)) }
            }
        } finally {
            admission.closed()
            sender.compareAndSet(session, null)
            slot.socket.compareAndSet(socket, null)
            closeQuietly(socket)
        }
    }

    /** This phone RECEIVES on [socket]. Blocks until the connection is gone. */
    private fun runReceive(socket: Socket, peer: Hello) {
        val slot = receiveSlot
        val generation = slot.generation.incrementAndGet()
        fun current() = slot.generation.get() == generation && !stopped.get()

        closeQuietly(slot.socket.getAndSet(socket))
        val cancel = CancelToken()
        slot.cancel = cancel
        val session = ReceiverSession(socket, store, tuning, inEvents, lanesFor(peer))
        admission.opened()
        try {
            if (current()) {
                tell { onChannel(ChannelDirection.RECEIVE, true, peer.deviceName, peer.deviceId, null) }
            }
            session.serve(cancel)
        } catch (t: Throwable) {
            if (current()) {
                tell { onChannel(ChannelDirection.RECEIVE, false, peer.deviceName, peer.deviceId, describe(t)) }
            }
        } finally {
            admission.closed()
            slot.socket.compareAndSet(socket, null)
            closeQuietly(socket)
        }
    }

    /**
     * Lanes and verified records are used with a peer only when it said in its HELLO that it understands them. Builds
     * before 1.4.0 say nothing; the 1.4.0 preview said "lanes" but not "verified" (its records had no checksum) and is
     * treated like an old build: its files go over one plain connection.
     */
    private fun lanesFor(peer: Hello): LaneSupport? =
        if (Protocol.supportsVerifiedRecords(peer.caps)) lanes else null

    private fun describe(t: Throwable): String = if (t is EOFException) "Connection closed" else describeError(t)

    /**
     * Once a phone is connected, a different phone (a bystander who photographed the QR code, for
     * instance) cannot take the link over: connections from another address are refused until the
     * first phone has been gone for [idleMs].
     */
    private class Admission(private val idleMs: Long) {
        private var address: String? = null
        private var open = 0
        private var lastClosedAt = 0L

        @Synchronized
        fun admit(peer: InetAddress?): Boolean {
            val candidate = peer?.hostAddress ?: return false
            val now = System.nanoTime() / 1_000_000
            if (address == null || address == candidate || (open == 0 && now - lastClosedAt > idleMs)) {
                address = candidate
                return true
            }
            return false
        }

        @Synchronized
        fun opened() {
            open++
        }

        @Synchronized
        fun closed() {
            open--
            lastClosedAt = System.nanoTime() / 1_000_000
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------

    /** Reports a bug that was caught (the connection itself is kept). */
    private fun reportInternal(error: Throwable) {
        try {
            listener.onInternalError(error)
        } catch (_: Throwable) {
        }
    }

    /** Calls the app's link listener; an exception there must not tear down the connection. */
    private inline fun tell(block: LinkListener.() -> Unit) {
        try {
            listener.block()
        } catch (t: Throwable) {
            reportInternal(t)
        }
    }

    private fun startThread(name: String, body: () -> Unit) {
        val thread = Thread({
            try {
                body()
            } catch (t: Throwable) {
                if (!stopped.get()) {
                    tell { onFailed(describeError(t)) }
                }
            }
        }, name)
        thread.isDaemon = true
        thread.start()
    }

    private fun spawn(name: String, body: () -> Unit) {
        val thread = Thread({
            ThreadTuning.apply()
            try {
                body()
            } catch (_: Throwable) {
            }
        }, name)
        thread.isDaemon = true
        thread.start()
    }

    private fun closeQuietly(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (_: Exception) {
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
