package wifip2p.ui.app.transfer

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** A note (chat text, cancel) must arrive both ways while a file is being sent. */
class NoteLinkTest {
    @Test
    fun notesArriveWhileAFileIsSending() {
        val root = java.nio.file.Files.createTempDirectory("wfp2p-note").toFile()
        val tuning = Tuning(reconnectMinMs = 100, reconnectMaxMs = 500)
        val host = Phone("Host", File(root, "h").apply { mkdirs() }, tuning, "")
        val guest = Phone("Guest", File(root, "g").apply { mkdirs() }, tuning, "")
        try {
            val port = ServerSocket(0).use { it.localPort }
            host.duplex.startHost(port)
            host.link.await("host listening") { host.link.listening }
            guest.duplex.startGuest("127.0.0.1", port)
            guest.link.awaitReady(ChannelDirection.SEND)
            host.link.awaitReady(ChannelDirection.SEND)
            val atHost = LinkedBlockingQueue<String>()
            val atGuest = LinkedBlockingQueue<String>()
            host.duplex.onNote = { atHost.add(it) }
            guest.duplex.onNote = { atGuest.add(it) }
            guest.duplex.send(listOf<SendSource>(RandomSource("big.bin", 100_000_000)))
            assertEquals("to host", deliver(guest, atHost, "to host"))
            assertEquals("to guest", deliver(host, atGuest, "to guest"))
        } finally {
            guest.duplex.stop()
            host.duplex.stop()
            root.deleteRecursively()
        }
    }

    private fun deliver(from: Phone, inbox: LinkedBlockingQueue<String>, text: String): String? {
        repeat(50) {
            if (from.duplex.sendNote(text)) return inbox.poll(3, TimeUnit.SECONDS)
            Thread.sleep(100)
        }
        return null
    }
}
