package wifip2p.ui.app.transfer

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/*
 * LANES - one big file over several connections, possibly over several physical links.
 *
 * Why: one TCP connection often leaves part of a Wi-Fi Direct link unused (the phone's CPU or the TCP window is the
 * limit, not the radio), and a USB cable (USB tethering = a network over the cable) is far faster than Wi-Fi when
 * it is plugged in. Both are the same mechanism: the receiver lists the addresses at which it can be reached
 * ([LaneOffer]), the sender opens extra connections to them, and the chunks of the file are spread over all
 * connections. A fast lane simply takes more chunks than a slow one. The receiver puts the chunks back in order, so
 * checksum, resume and storage work exactly as with one connection.
 *
 * The sender always dials, the receiver always listens ([LaneServer]), whichever phone is the Wi-Fi Direct host.
 * A lane is admitted only with the one-time [LaneTokens] token that the receiver sent over the (already
 * authenticated) main connection, so a stranger on the same network cannot inject data.
 */

/** What kind of network a lane runs over. The planner gives a cable more lanes than the radio. */
enum class LaneKind(val code: Int) {
    /** The Wi-Fi Direct (or Wi-Fi) link the phones already talk over. */
    DIRECT(0),

    /** A USB cable, used as a network (USB tethering). */
    USB(1),

    /** Another local network both phones are on. */
    LAN(2);

    companion object {
        fun fromCode(code: Int): LaneKind = entries.firstOrNull { it.code == code } ?: DIRECT
    }
}

/** An address at which the receiver accepts lanes. [host] is always a literal IPv4 address, never a name. */
data class LaneEndpoint(val host: String, val port: Int, val kind: LaneKind) {

    /**
     * The sender dials what the receiver says, so only local-network addresses are acceptable: the other phone
     * must never be able to steer this phone towards a host on the internet.
     */
    fun isAcceptable(allowLoopback: Boolean): Boolean {
        if (port !in 1..65535) {
            return false
        }
        if (allowLoopback && LOOPBACK.matches(host)) {
            return true
        }
        return ConnectCode.isPrivateIpv4(host)
    }

    private companion object {
        val LOOPBACK = Regex("""127\.\d{1,3}\.\d{1,3}\.\d{1,3}""")
    }
}

/** The receiver's invitation to open lanes for one file. */
data class LaneOffer(val token: String, val maxLanes: Int, val endpoints: List<LaneEndpoint>)

object LaneTokens {
    const val LENGTH = 32
    private val random = SecureRandom()

    fun create(): String {
        val bytes = ByteArray(LENGTH / 2)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    fun isValid(token: String): Boolean =
        token.length == LENGTH && token.all { it in '0'..'9' || it in 'a'..'f' }
}

/** Decides how many lanes to open and where. Pure, so the policy is unit-tested. */
object LanePlanner {
    const val MAX_LANES = 8
    const val MAX_ENDPOINTS = 8

    /**
     * The extra connections to open, besides the main one (which counts as one DIRECT lane).
     *
     * With a cable (USB endpoints present) about half of all lanes run over it, because it is the faster path;
     * without one, all extra lanes go to the other endpoints. Endpoints of one kind are used round-robin.
     */
    fun plan(offered: List<LaneEndpoint>, totalLanes: Int): List<LaneEndpoint> {
        val total = totalLanes.coerceIn(1, MAX_LANES)
        if (total <= 1 || offered.isEmpty()) {
            return emptyList()
        }
        val usb = offered.filter { it.kind == LaneKind.USB }
        val other = offered.filter { it.kind != LaneKind.USB }
        val extra = total - 1 // the main connection is lane 0
        val usbLanes = when {
            usb.isEmpty() -> 0
            other.isEmpty() -> extra
            else -> minOf(extra, (total + 1) / 2)
        }
        val otherLanes = extra - usbLanes
        val result = ArrayList<LaneEndpoint>(extra)
        repeat(usbLanes) { result.add(usb[it % usb.size]) }
        repeat(otherLanes) { result.add(other[it % other.size]) }
        return result
    }
}

/** Opens a connection to a lane endpoint. Android swaps in a dialer that binds a USB lane to the USB network. */
fun interface LaneDialer {
    @Throws(IOException::class)
    fun connect(endpoint: LaneEndpoint, timeoutMs: Int): Socket
}

object PlainLaneDialer : LaneDialer {
    override fun connect(endpoint: LaneEndpoint, timeoutMs: Int): Socket {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(endpoint.host, endpoint.port), timeoutMs)
            return socket
        } catch (e: IOException) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
            throw e
        }
    }
}

/** Wraps another dialer so that every lane it opens is encrypted ([LinkSecurity], guest side). */
class SecureLaneDialer(private val inner: LaneDialer, private val security: LinkSecurity) : LaneDialer {
    @Throws(IOException::class)
    override fun connect(endpoint: LaneEndpoint, timeoutMs: Int): Socket {
        val raw = inner.connect(endpoint, timeoutMs)
        return security.wrapConnected(raw, endpoint.host, endpoint.port, timeoutMs)
    }
}

/** The addresses of THIS phone at which the other phone may open lanes (the phone's USB address, for instance). */
fun interface LocalEndpoints {
    /** [main] is the connection the file is announced on; [port] is the lane server's port. */
    fun endpoints(main: Socket, port: Int): List<LaneEndpoint>
}

/** Only the address the main connection runs on. */
object DirectLocalEndpoints : LocalEndpoints {
    override fun endpoints(main: Socket, port: Int): List<LaneEndpoint> {
        val address = main.localAddress?.hostAddress?.substringBefore('%') ?: return emptyList()
        return listOf(LaneEndpoint(address, port, LaneKind.DIRECT))
    }
}

/** What the last striped file used. For the screen ("4 lanes, 2 over USB") and for tests. */
data class StripeInfo(val lanes: Int, val usbLanes: Int, val sending: Boolean)

/** One connection of a striped file: what kind of link it ran over and how many bytes of the file it carried. */
data class LaneStat(val kind: LaneKind, val bytes: Long)

/**
 * What a striped file did, to find out WHERE time is lost before anything is tuned: how the bytes were spread over the
 * connections, how long it took, and how much of the receiver's reorder window was needed at most (a window that is
 * often full means a slow connection holds the others back).
 */
data class StripeReport(
    val lanes: List<LaneStat>,
    val millis: Long,
    val peakBufferedBytes: Long,
    val windowBytes: Long,
    val sending: Boolean
) {
    val totalBytes: Long get() = lanes.sumOf { it.bytes }

    /** Average MB/s of each connection over the whole file (they ran side by side, so they add up). */
    fun megabytesPerSecond(): List<Double> =
        lanes.map { if (millis <= 0) 0.0 else it.bytes / 1_000_000.0 / (millis / 1000.0) }
}

/**
 * Everything the engine needs to stripe files: the listener, how to dial, which local addresses to advertise.
 * One instance per link; [DuplexLink] starts and stops the [server].
 */
class LaneSupport(
    val server: LaneServer,
    val dialer: LaneDialer = PlainLaneDialer,
    val local: LocalEndpoints = DirectLocalEndpoints,
    /** Tests run on 127.0.0.1; a phone must never accept loopback endpoints. */
    val allowLoopback: Boolean = false,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    @Volatile
    private var offUntilMs = Long.MIN_VALUE

    @Volatile
    var lastStripe: StripeInfo? = null
        private set

    /** Called (on an engine thread) when a striped file starts or ends (null). */
    @Volatile
    var onStripe: ((StripeInfo?) -> Unit)? = null

    fun isUsable(): Boolean = server.port != 0 && clockMs() >= offUntilMs

    /** A lane broke: stay on one connection for [coolDownMs], so a bad lane cannot make every retry fail. */
    fun laneFailed(coolDownMs: Long) {
        offUntilMs = clockMs() + coolDownMs
    }

    @Volatile
    var lastReport: StripeReport? = null
        private set

    /** Called (on an engine thread) when a striped file is complete, with where its bytes went. */
    @Volatile
    var onReport: ((StripeReport) -> Unit)? = null

    internal fun reported(report: StripeReport) {
        lastReport = report
        try {
            onReport?.invoke(report)
        } catch (_: Throwable) {
        }
    }

    internal fun striping(info: StripeInfo?) {
        if (info != null) {
            lastStripe = info
        }
        try {
            onStripe?.invoke(info)
        } catch (_: Throwable) {
        }
    }
}

/** Sockets that arrived for one offer, waiting for the receiver to claim them. */
class LaneInbox internal constructor(val token: String, private val maxLanes: Int) : Closeable {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val sockets = ArrayList<Socket>()
    private var closed = false

    internal fun offer(socket: Socket): Boolean = lock.withLock {
        if (closed || sockets.size >= maxLanes) {
            return false
        }
        sockets.add(socket)
        changed.signalAll()
        true
    }

    /** Waits until [count] lanes arrived. Returns them, or null on timeout (nothing is closed then). */
    fun awaitCount(count: Int, timeoutMs: Long): List<Socket>? = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (sockets.size < count && !closed) {
            if (left <= 0) {
                return null
            }
            left = changed.awaitNanos(left)
        }
        if (sockets.size < count) null else ArrayList(sockets.subList(0, count))
    }

    /** Closes every lane that arrived. */
    override fun close() {
        val toClose = lock.withLock {
            closed = true
            changed.signalAll()
            ArrayList(sockets).also { sockets.clear() }
        }
        for (s in toClose) {
            try {
                s.close()
            } catch (_: IOException) {
            }
        }
    }
}

/**
 * Listens for lanes on an ephemeral port. A connection is admitted only if it names a token that
 * [expect] registered; everything else is dropped after the hello, without a word.
 */
class LaneServer(
    private val tuning: Tuning,
    /** Encrypted link: every lane is wrapped before its first byte is read. null = plain lanes. */
    private val security: LinkSecurity? = null
) : Closeable {
    private val inboxes = ConcurrentHashMap<String, LaneInbox>()
    private val handshaking = AtomicInteger(0)

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var closed = false

    /** 0 until [start] succeeded. */
    val port: Int
        get() = server?.localPort ?: 0

    /** Opens the listener. Safe to call twice. Returns false when the port cannot be opened (lanes stay off). */
    @Synchronized
    fun start(): Boolean {
        if (server != null) {
            return true
        }
        if (closed) {
            return false
        }
        val s = ServerSocket()
        try {
            s.reuseAddress = true
            s.bind(InetSocketAddress(0))
        } catch (_: IOException) {
            try {
                s.close()
            } catch (_: IOException) {
            }
            return false
        }
        server = s
        val thread = Thread({ acceptLoop(s) }, "wfp2p-lane-accept")
        thread.isDaemon = true
        thread.start()
        return true
    }

    /** Registers a one-time token. The lanes that arrive with it can be collected from the returned inbox. */
    fun expect(token: String, maxLanes: Int): LaneInbox {
        val inbox = LaneInbox(token, maxLanes)
        inboxes[token] = inbox
        return inbox
    }

    /** The token is spent: later connections with it are refused, and the lanes still waiting are closed. */
    fun forget(token: String) {
        inboxes.remove(token)?.close()
    }

    override fun close() {
        closed = true
        val s = server
        server = null
        try {
            s?.close()
        } catch (_: IOException) {
        }
        for (token in inboxes.keys.toList()) {
            forget(token)
        }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!closed) {
            val client = try {
                s.accept()
            } catch (_: IOException) {
                break
            }
            if (handshaking.incrementAndGet() > MAX_HANDSHAKES) {
                handshaking.decrementAndGet()
                closeQuietly(client)
                continue
            }
            val thread = Thread({
                try {
                    admit(client)
                } finally {
                    handshaking.decrementAndGet()
                }
            }, "wfp2p-lane-hello")
            thread.isDaemon = true
            thread.start()
        }
    }

    private fun admit(raw: Socket) {
        var socket = raw
        try {
            raw.soTimeout = HELLO_TIMEOUT_MS
            SocketOptions.apply(raw, tuning)
            security?.let { socket = it.wrapAccepted(raw, HELLO_TIMEOUT_MS) }
            val input = DataInputStream(socket.getInputStream())
            if (input.readInt() != LANE_MAGIC) {
                throw ProtocolException("Not a lane")
            }
            val token = input.readUTF()
            input.readUnsignedByte() // the lane's number: for diagnostics only
            val inbox = inboxes[token] ?: throw ProtocolException("Unknown lane token")
            // The answer comes BEFORE the lane is handed over, so a sender that got "1" knows it will be found.
            val output = socket.getOutputStream()
            output.write(1)
            output.flush()
            socket.soTimeout = 0
            if (!inbox.offer(socket)) {
                throw ProtocolException("Lane refused")
            }
        } catch (_: Throwable) {
            closeQuietly(socket)
            closeQuietly(raw)
        }
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    internal companion object {
        const val LANE_MAGIC = 0x57464C4E // "WFLN"
        const val HELLO_TIMEOUT_MS = 5_000
        const val MAX_HANDSHAKES = 16
    }
}

/** The sender's side of a lane's first moments. */
object LaneClient {

    /** Opens one lane to [endpoint] and says which token it belongs to. Throws when it cannot be set up. */
    @Throws(IOException::class)
    fun open(dialer: LaneDialer, endpoint: LaneEndpoint, token: String, index: Int, tuning: Tuning): Socket {
        val socket = dialer.connect(endpoint, tuning.laneConnectTimeoutMs)
        try {
            SocketOptions.apply(socket, tuning)
            socket.soTimeout = tuning.laneConnectTimeoutMs
            val output = DataOutputStream(socket.getOutputStream())
            output.writeInt(LaneServer.LANE_MAGIC)
            output.writeUTF(token)
            output.writeByte(index)
            output.flush()
            if (socket.getInputStream().read() != 1) {
                throw ProtocolException("The other phone did not accept the lane")
            }
            socket.soTimeout = 0
            return socket
        } catch (t: Throwable) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
            throw if (t is IOException) t else IOException(t.message, t)
        }
    }
}
