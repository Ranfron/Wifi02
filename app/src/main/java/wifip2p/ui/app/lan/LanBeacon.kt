package wifip2p.ui.app.lan

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * "I am here" on a network both phones are on (hotspot, same Wi-Fi). A phone that waits for a friend sends a small UDP
 * packet every second or two; a phone that wants to join listens and shows the phones it knows. Nothing secret is sent:
 * the name of the phone (it is public in Wi-Fi Direct too), a short id that only a phone paired with it can match, and
 * the port. Pure Kotlin (plain sockets), tested on the JVM.
 */
object LanBeacon {

    const val PORT = 48395
    private const val MAGIC = "WP2P1"

    data class Beacon(
        val shortId: String,
        val name: String,
        val port: Int,
        /** The host wants an encrypted link (its QR code has a certificate pin). */
        val secure: Boolean
    )

    fun encode(beacon: Beacon): ByteArray {
        val name = beacon.name.replace('\t', ' ').replace('\n', ' ').take(40)
        return listOf(MAGIC, beacon.shortId, name, beacon.port.toString(), if (beacon.secure) "1" else "0")
            .joinToString("\t").toByteArray(Charsets.UTF_8)
    }

    fun decode(bytes: ByteArray, length: Int = bytes.size): Beacon? {
        if (length <= 0 || length > 300) {
            return null
        }
        val f = String(bytes, 0, length, Charsets.UTF_8).split('\t')
        if (f.size < 5 || f[0] != MAGIC) {
            return null
        }
        val short = f[1]
        if (short.length != 8 || !short.all { it in '0'..'9' || it in 'a'..'f' }) {
            return null
        }
        val port = f[3].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        return Beacon(short, f[2].take(40), port, f[4] == "1")
    }

    /** The broadcast address of [ip]/[prefix] ("192.168.43.1", 24 -> "192.168.43.255"), or null for anything but IPv4. */
    fun broadcastOf(ip: String, prefix: Int): String? {
        val parts = ip.split('.')
        if (parts.size != 4 || prefix !in 8..30) {
            return null
        }
        val octets = parts.map { it.toIntOrNull()?.takeIf { v -> v in 0..255 } ?: return null }
        val address = (octets[0] shl 24) or (octets[1] shl 16) or (octets[2] shl 8) or octets[3]
        val hostMask = (1 shl (32 - prefix)) - 1
        val b = address or hostMask
        return "${(b ushr 24) and 255}.${(b ushr 16) and 255}.${(b ushr 8) and 255}.${b and 255}"
    }

    /** Sends [beacon] to every address of [targets] every [intervalMs] until closed. */
    class Announcer(
        private val beacon: Beacon,
        private val targets: () -> List<String>,
        private val intervalMs: Long = 1_500,
        private val port: Int = PORT
    ) : Closeable {
        @Volatile
        private var closed = false
        private val thread = Thread({ run() }, "wfp2p-beacon-send").also { it.isDaemon = true }

        fun start(): Announcer {
            thread.start()
            return this
        }

        private fun run() {
            val bytes = encode(beacon)
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket().also { it.broadcast = true }
                while (!closed) {
                    for (target in targets()) {
                        try {
                            socket.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(target), port))
                        } catch (_: Exception) {
                            // one address (a network that just went away) must not stop the others
                        }
                    }
                    Thread.sleep(intervalMs)
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
            } finally {
                socket?.close()
            }
        }

        override fun close() {
            closed = true
            thread.interrupt()
        }
    }

    /** Calls [onBeacon] with each valid beacon heard and the address it came from, until closed. */
    class Listener(
        private val port: Int = PORT,
        private val onBeacon: (Beacon, String) -> Unit
    ) : Closeable {
        @Volatile
        private var closed = false
        private var socket: DatagramSocket? = null
        private val thread = Thread({ run() }, "wfp2p-beacon-listen").also { it.isDaemon = true }

        /** Returns false when the port cannot be opened (another app has it without sharing). */
        fun start(): Boolean {
            return try {
                val s = DatagramSocket(null)
                s.reuseAddress = true
                s.bind(InetSocketAddress(port))
                s.soTimeout = 1_000
                socket = s
                thread.start()
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun run() {
            val s = socket ?: return
            val buffer = ByteArray(512)
            while (!closed) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    s.receive(packet)
                    val beacon = decode(packet.data, packet.length) ?: continue
                    onBeacon(beacon, packet.address.hostAddress.orEmpty().substringBefore('%'))
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                    if (closed) break
                }
            }
        }

        override fun close() {
            closed = true
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }
}
