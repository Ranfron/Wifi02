package wifip2p.ui.app.transfer

import java.io.FilterInputStream
import java.io.InputStream

/**
 * Hides where an MP4 / MOV video was recorded. Both ways of storing it (Android's "©xyz", Apple's
 * location key) are ISO 6709 text inside the "moov" box, so the digits are overwritten with zeros while
 * the file is read. Nothing moves, the size stays the same and the video data is not looked at.
 */
object VideoPrivacy {

    private const val MAX_HEIC = 16L * 1024 * 1024
    private const val MAX_MOOV = 64L * 1024 * 1024
    private val PLACE = Regex("[+-]\\d{2}(\\.\\d+)?[+-]\\d{3}(\\.\\d+)?([+-]\\d+(\\.\\d+)?)?/")

    private class Patch(val at: Long, val bytes: ByteArray)

    fun isVideo(name: String, mimeType: String): Boolean =
        mimeType.startsWith("video/", true) ||
            name.substringAfterLast('.', "").lowercase() in setOf("mp4", "mov", "m4v", "3gp")

    class Source(private val inner: SendSource, private val heic: Boolean = false) : SendSource {
        override val name: String get() = inner.name
        override val size: Long get() = inner.size
        override val mimeType: String get() = inner.mimeType
        override val lastModified: Long get() = inner.lastModified
        override val key: String get() = inner.key

        /** Looked up once, however often the file is opened. */
        private val patches: List<Patch> by lazy { inner.open().use { if (heic) findHeic(it, inner.size) else find(it) } }

        override fun open(): InputStream {
            val found = patches
            val stream = inner.open()
            return if (found.isEmpty()) stream else Patched(stream, found)
        }
    }

    fun isHeic(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in setOf("heic", "heif")

    /** A HEIC photo keeps its position in an ordinary Exif block somewhere in the (small) file. */
    private fun findHeic(input: InputStream, size: Long): List<Patch> {
        if (size <= 0 || size > MAX_HEIC) return emptyList()
        val data = readExact(input, size.toInt()) ?: return emptyList()
        val text = String(data, Charsets.ISO_8859_1)
        val found = ArrayList<LocationPrivacy.Patch>()
        var at = text.indexOf("Exif\u0000\u0000")
        while (at >= 0) {
            runCatching { LocationPrivacy.gpsPatches(data, at + 6, data.size, found) }
            at = text.indexOf("Exif\u0000\u0000", at + 6)
        }
        val xmp = Regex("exif:GPS(?:Latitude|Longitude|Altitude)(?:=\"|>)([^\"<]+)").findAll(text).mapNotNull { m ->
            m.groups[1]?.let { Patch(it.range.first.toLong(), it.value.replace(Regex("[1-9]"), "0").toByteArray(Charsets.ISO_8859_1)) }
        }
        return found.map { Patch(it.offset, it.data) } + xmp
    }

    /** Reads the box headers up to "moov"; everything else is skipped over. */
    private fun find(input: InputStream): List<Patch> {
        var at = 0L
        repeat(1000) {
            val head = readExact(input, 8) ?: return emptyList()
            var length = number(head, 0, 4)
            var used = 8L
            if (length == 1L) {
                length = number(readExact(input, 8) ?: return emptyList(), 0, 8)
                used = 16L
            }
            if (length < used) return emptyList()
            val body = length - used
            if (String(head, 4, 4, Charsets.ISO_8859_1) == "moov") {
                if (body > MAX_MOOV) return emptyList()
                val moov = readExact(input, body.toInt()) ?: return emptyList()
                return PLACE.findAll(String(moov, Charsets.ISO_8859_1)).map { match ->
                    val blank = match.value.replace(Regex("[1-9]"), "0")
                    Patch(at + used + match.range.first, blank.toByteArray(Charsets.ISO_8859_1))
                }.toList()
            }
            if (!skipExact(input, body)) return emptyList()
            at += length
        }
        return emptyList()
    }

    private fun number(b: ByteArray, from: Int, count: Int): Long {
        var value = 0L
        for (i in from until from + count) value = (value shl 8) or (b[i].toLong() and 0xff)
        return value
    }

    private fun readExact(input: InputStream, count: Int): ByteArray? {
        val out = ByteArray(count)
        var done = 0
        while (done < count) {
            val n = input.read(out, done, count - done)
            if (n < 0) return null
            done += n
        }
        return out
    }

    private fun skipExact(input: InputStream, count: Long): Boolean {
        var left = count
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) {
                left -= skipped
            } else {
                if (input.read() < 0) return false
                left--
            }
        }
        return true
    }

    private class Patched(input: InputStream, private val patches: List<Patch>) : FilterInputStream(input) {
        private var position = 0L

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == 1) one[0].toInt() and 0xff else -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = `in`.read(b, off, len)
            if (n <= 0) return n
            for (patch in patches) {
                val from = maxOf(position, patch.at)
                val to = minOf(position + n, patch.at + patch.bytes.size)
                if (from < to) {
                    System.arraycopy(patch.bytes, (from - patch.at).toInt(), b, off + (from - position).toInt(), (to - from).toInt())
                }
            }
            position += n
            return n
        }

        override fun skip(n: Long): Long = `in`.skip(n).also { position += it }

        override fun markSupported() = false
    }
}
