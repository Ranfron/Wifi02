package wifip2p.ui.app.transfer

import java.io.Closeable
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue

/**
 * A TCP proxy that holds every byte back for [oneWayMs] in each direction (so the round trip is twice that), keeping
 * the order and the throughput. It lets a test on one machine feel what a Wi-Fi link with a real round-trip time does
 * to a protocol that asks a question per file.
 */
class DelayProxy(private val targetPort: Int, private val oneWayMs: Long) : Closeable {
    private val server = ServerSocket(0)
    val port: Int get() = server.localPort

    @Volatile
    private var closed = false

    private class Piece(val dueNanos: Long, val bytes: ByteArray?)

    init {
        val t = Thread {
            try {
                while (!closed) {
                    val client = server.accept()
                    val upstream = Socket("127.0.0.1", targetPort)
                    client.tcpNoDelay = true
                    upstream.tcpNoDelay = true
                    pipe(client, upstream)
                    pipe(upstream, client)
                }
            } catch (_: Exception) {
            }
        }
        t.isDaemon = true
        t.start()
    }

    private fun pipe(from: Socket, to: Socket) {
        val queue = LinkedBlockingQueue<Piece>()
        val reader = Thread {
            try {
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = from.getInputStream().read(buf)
                    if (n < 0) break
                    queue.put(Piece(System.nanoTime() + oneWayMs * 1_000_000L, buf.copyOf(n)))
                }
            } catch (_: Exception) {
            } finally {
                queue.put(Piece(System.nanoTime() + oneWayMs * 1_000_000L, null))
            }
        }
        val writer = Thread {
            try {
                while (true) {
                    val piece = queue.take()
                    val wait = piece.dueNanos - System.nanoTime()
                    if (wait > 0) Thread.sleep(wait / 1_000_000L, (wait % 1_000_000L).toInt())
                    val bytes = piece.bytes ?: break
                    to.getOutputStream().write(bytes)
                    to.getOutputStream().flush()
                }
            } catch (_: Exception) {
            } finally {
                try { from.close() } catch (_: Exception) {}
                try { to.close() } catch (_: Exception) {}
            }
        }
        reader.isDaemon = true
        writer.isDaemon = true
        reader.start()
        writer.start()
    }

    override fun close() {
        closed = true
        try { server.close() } catch (_: Exception) {}
    }
}
