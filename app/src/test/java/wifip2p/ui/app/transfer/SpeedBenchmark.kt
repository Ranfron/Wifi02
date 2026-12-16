package wifip2p.ui.app.transfer

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.io.InputStream

/**
 * Not a test of correctness: moves big files between two links on this machine and prints MB/s, to see what the
 * engine itself costs (CPU, copies, disk) with no radio in the way. The name does not end in "Test", so the normal
 * run skips it; start it by hand (see tools/runtests.sh in the notes) after a change to the transfer code.
 */
class SpeedBenchmark {

    /** A source that is cheap to produce (a repeated block), so the sender's own cost is the engine's, not the generator's. */
    private class FastSource(override val name: String, override val size: Long) : SendSource {
        override val mimeType = "application/octet-stream"
        override val lastModified = 0L
        override fun open(): InputStream = object : InputStream() {
            private val block = ByteArray(1 shl 20) { (it * 31).toByte() }
            private var left = size
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left <= 0) return -1
                val n = minOf(len.toLong(), left, block.size.toLong()).toInt()
                System.arraycopy(block, 0, b, off, n)
                left -= n
                return n
            }
        }
    }

    private fun run(label: String, maxLanes: Int, bytes: Long, chunk: Int = 512 * 1024, depth: Int = 6): Double {
        val tuning = Tuning(chunkSize = chunk, queueDepth = depth, maxLanes = maxLanes, stripeMinBytes = 16L * 1024 * 1024)
        val root = java.nio.file.Files.createTempDirectory("wfp2p-bench").toFile()
        val token = "abcdefghjkmnpqrs"
        val hostLanes = LaneSupport(LaneServer(tuning), PlainLaneDialer, DirectLocalEndpoints, allowLoopback = true)
        val guestLanes = LaneSupport(LaneServer(tuning), PlainLaneDialer, DirectLocalEndpoints, allowLoopback = true)
        val host = Phone("H", File(root, "h").also { it.mkdirs() }, tuning, "", hostLanes)
        val guest = Phone("G", File(root, "g").also { it.mkdirs() }, tuning, "", guestLanes)
        try {
            val port = freePort()
            host.duplex.accessToken = token
            host.duplex.strictToken = true
            guest.duplex.guestToken = token
            host.duplex.startHost(port)
            host.link.await("listening") { host.link.listening }
            guest.duplex.startGuest("127.0.0.1", port)
            for (p in listOf(host, guest)) {
                p.link.awaitReady(ChannelDirection.SEND)
                p.link.awaitReady(ChannelDirection.RECEIVE)
            }
            val start = System.nanoTime()
            guest.duplex.send(listOf(FastSource("big.bin", bytes)))
            guest.sent.awaitFinished(1, 300_000)
            host.received.awaitFinished(1, 300_000)
            val seconds = (System.nanoTime() - start) / 1e9
            val got = host.received.finished.first()
            assertEquals(FileState.DONE, got.state)
            val mbps = bytes / 1024.0 / 1024.0 / seconds
            println("BENCH %-34s %7.0f MB/s  (%.1f s)".format(label, mbps, seconds))
            return mbps
        } finally {
            host.duplex.stop(); guest.duplex.stop()
            root.deleteRecursively()
        }
    }

    @Test
    fun engineThroughput() {
        val size = 768L * 1024 * 1024
        run("1 connection  (512K x6)", 1, size)
        run("4 lanes       (512K x6)", 4, size)
        run("8 lanes       (512K x6)", 8, size)
        run("4 lanes       (1M x6)", 4, size, chunk = 1024 * 1024)
        run("4 lanes       (256K x8)", 4, size, chunk = 256 * 1024, depth = 8)
    }

    /** Many small files (a folder of photos): the time per file, not the bandwidth, decides. */
    private fun runMany(label: String, count: Int, each: Long, rttMs: Long = 0): Double {
        val tuning = Tuning()
        val root = java.nio.file.Files.createTempDirectory("wfp2p-bench").toFile()
        val token = "abcdefghjkmnpqrs"
        val host = Phone("H", File(root, "h").also { it.mkdirs() }, tuning, "", null)
        val guest = Phone("G", File(root, "g").also { it.mkdirs() }, tuning, "", null)
        try {
            val port = freePort()
            host.duplex.accessToken = token
            host.duplex.strictToken = true
            guest.duplex.guestToken = token
            host.duplex.startHost(port)
            host.link.await("listening") { host.link.listening }
            val proxy = if (rttMs > 0) DelayProxy(port, rttMs / 2) else null
            guest.duplex.startGuest("127.0.0.1", proxy?.port ?: port)
            for (p in listOf(host, guest)) {
                p.link.awaitReady(ChannelDirection.SEND)
                p.link.awaitReady(ChannelDirection.RECEIVE)
            }
            val files = (0 until count).map { FastSource("f$it.jpg", each) }
            val start = System.nanoTime()
            guest.duplex.send(files)
            guest.sent.awaitFinished(count, 300_000)
            host.received.awaitFinished(count, 300_000)
            val seconds = (System.nanoTime() - start) / 1e9
            val mbps = count * each / 1024.0 / 1024.0 / seconds
            println("BENCH %-34s %7.1f MB/s  %6.2f ms per file  (%.1f s)".format(label, mbps, seconds * 1000 / count, seconds))
            return seconds
        } finally {
            host.duplex.stop(); guest.duplex.stop()
            root.deleteRecursively()
        }
    }

    @Test
    fun manySmallFiles() {
        runMany("1000 x 200 KB", 1000, 200L * 1024)
        runMany("3000 x 20 KB", 3000, 20L * 1024)
    }

    /** The same on a link with a round trip of a few milliseconds, like a real Wi-Fi. */
    @Test
    fun manySmallFilesWithLatency() {
        runMany("1000 x 200 KB @ RTT 4 ms", 1000, 200L * 1024, rttMs = 4)
        runMany("300 x 2 MB   @ RTT 4 ms", 300, 2L * 1024 * 1024, rttMs = 4)
    }
}
