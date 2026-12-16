package wifip2p.ui.app.transfer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream

/** A photo without its place goes through the whole link (fast way and careful way) with the right size and a good checksum. */
class LocationPrivacyLinkTest {
    private val root: File = java.nio.file.Files.createTempDirectory("wfp2p-priv").toFile()
    private val cleanup = ArrayList<() -> Unit>()

    @After
    fun tearDown() {
        cleanup.forEach { it() }
        root.deleteRecursively()
    }

    /** A JPEG-looking file: SOI, an EXIF segment with a GPS section (little endian), then filler of [filler] bytes. */
    private fun photo(filler: Int): ByteArray {
        fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
        fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
        val tiff = java.io.ByteArrayOutputStream()
        tiff.write("II".toByteArray()); tiff.write(le16(42)); tiff.write(le32(8))
        tiff.write(le16(1)); tiff.write(le16(0x8825)); tiff.write(le16(4)); tiff.write(le32(1)); tiff.write(le32(26))
        tiff.write(le32(0))
        tiff.write(le16(1)); tiff.write(le16(2)); tiff.write(le16(5)); tiff.write(le32(3)); tiff.write(le32(44)); tiff.write(le32(0))
        while (tiff.size() < 44) tiff.write(0)
        repeat(24) { tiff.write(0x55) } // the position
        val exif = ("Exif".toByteArray() + byteArrayOf(0, 0)) + tiff.toByteArray()
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte()))
        out.write(byteArrayOf(((exif.size + 2) shr 8).toByte(), (exif.size + 2).toByte()))
        out.write(exif)
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 4, 1, 2))
        val random = java.util.Random(5)
        val body = ByteArray(filler).also { random.nextBytes(it) }
        out.write(body)
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun source(name: String, bytes: ByteArray): SendSource = object : SendSource {
        override val name = name
        override val size = bytes.size.toLong()
        override val mimeType = "image/jpeg"
        override val lastModified = 0L
        override fun open(): InputStream = bytes.inputStream()
    }

    private fun run(fast: Long, filler: Int) {
        val tuning = Tuning(
            chunkSize = 64 * 1024, queueDepth = 4, progressIntervalMs = 5, stallTimeoutMs = 5_000, admissionIdleMs = 600,
            unreachableAfterAttempts = 2, heartbeatIntervalMs = 200, deadAfterMs = 1_500, reconnectMinMs = 100,
            reconnectMaxMs = 500, fastFileMaxBytes = fast
        )
        val host = Phone("Host", File(root, "h$fast$filler").also { it.mkdirs() }, tuning, "", null)
        val guest = Phone("Guest", File(root, "g$fast$filler").also { it.mkdirs() }, tuning, "", null)
        cleanup.add { host.duplex.stop(); guest.duplex.stop() }
        val token = "abcdefghjkmnpqrs"
        host.duplex.accessToken = token
        host.duplex.strictToken = true
        guest.duplex.guestToken = token
        val port = freePort()
        host.duplex.startHost(port)
        host.link.await("listening") { host.link.listening }
        guest.duplex.startGuest("127.0.0.1", port)
        for (p in listOf(host, guest)) {
            p.link.awaitReady(ChannelDirection.SEND)
            p.link.awaitReady(ChannelDirection.RECEIVE)
        }
        val original = photo(filler)
        val expected = LocationPrivacy.wrap(source("p.jpg", original), true).open().use { it.readBytes() }
        assertEquals(original.size, expected.size)
        assertFalse(original.toList() == expected.toList())
        guest.duplex.send(listOf(LocationPrivacy.wrap(source("p.jpg", original), true)))
        guest.sent.awaitFinished(1)
        host.received.awaitFinished(1)
        val got = host.received.finished.first()
        assertEquals(got.message, FileState.DONE, got.state)
        val received = File(got.location!!).readBytes()
        assertEquals("same size", original.size, received.size)
        assertEquals("what arrived is the photo without its place", expected.toList(), received.toList())
        // the position sits 44 bytes into the TIFF block, which starts 12 bytes into the file
        assertTrue("the position was in the original", (56 until 80).all { original[it] == 0x55.toByte() })
        assertTrue("and is zero in what arrived", (56 until 80).all { received[it] == 0.toByte() })
    }

    @Test
    fun theFastWayDeliversThePhotoWithoutItsPlace() = run(fast = 8L * 1024 * 1024, filler = 300_000)

    @Test
    fun theCarefulWayDeliversThePhotoWithoutItsPlace() = run(fast = 0, filler = 300_000)

    @Test
    fun aTinyPhotoToo() = run(fast = 8L * 1024 * 1024, filler = 50)
}
