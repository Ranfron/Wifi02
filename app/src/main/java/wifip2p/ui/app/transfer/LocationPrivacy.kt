package wifip2p.ui.app.transfer

import java.io.IOException
import java.io.InputStream
import kotlin.math.min

/**
 * "Do not send where the photo was taken": the GPS position of a JPEG is overwritten, in the stream, with the SAME number
 * of bytes - zeros in the EXIF GPS section, and the marker of an XMP block that names a position changed so that readers
 * skip it. Because the size does not change, nothing is copied, buffered or staged: the photo goes at full speed and the
 * file can be resumed like any other. Only the first [HEAD] bytes are looked at (that is where a JPEG keeps its EXIF/XMP).
 *
 * Photos only (JPEG). The orientation, the date and the camera model stay. A Motion Photo's built-in video, a HEIC or a
 * video file is not changed. Pure Kotlin.
 */
object LocationPrivacy {

    const val HEAD = 256 * 1024

    /** Bytes at [offset] to be replaced by [data]. */
    class Patch(val offset: Long, val data: ByteArray)

    /** The changes that take the position out of the JPEG whose first bytes are [head]; empty when there is nothing to take out (or it is not a JPEG). Never throws. */
    fun patchesFor(head: ByteArray, length: Int = head.size): List<Patch> {
        return try {
            find(head, min(length, head.size))
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun find(b: ByteArray, n: Int): List<Patch> {
        if (n < 4 || u8(b, 0) != 0xFF || u8(b, 1) != 0xD8) {
            return emptyList()
        }
        val patches = ArrayList<Patch>()
        var p = 2
        while (p + 4 <= n) {
            if (u8(b, p) != 0xFF) break
            val marker = u8(b, p + 1)
            if (marker == 0xFF) { p++; continue }
            if (marker == 0xDA || marker == 0xD9) break // image data / end: no more metadata
            if (marker == 0x01 || marker in 0xD0..0xD8) { p += 2; continue }
            val length = (u8(b, p + 2) shl 8) or u8(b, p + 3)
            if (length < 2) break
            val start = p + 4
            val end = p + 2 + length
            if (end > n) break
            if (marker == 0xE1) {
                if (isExif(b, start, end)) {
                    gpsPatches(b, start + 6, end, patches)
                } else if (isXmpWithPosition(b, start, end)) {
                    // APP1 -> APP15: readers that look for XMP in APP1 no longer find it; the segment length is untouched
                    patches.add(Patch((p + 1).toLong(), byteArrayOf(0xEF.toByte())))
                }
            }
            p = end
        }
        return patches
    }

    private fun isExif(b: ByteArray, start: Int, end: Int): Boolean =
        end - start >= 14 && b[start] == 'E'.code.toByte() && b[start + 1] == 'x'.code.toByte() &&
            b[start + 2] == 'i'.code.toByte() && b[start + 3] == 'f'.code.toByte() && b[start + 4] == 0.toByte() &&
            b[start + 5] == 0.toByte()

    private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/".toByteArray(Charsets.US_ASCII)
    private val GPS_WORDS = listOf("GPSLatitude", "GPSLongitude", "GPSAltitude").map { it.toByteArray(Charsets.US_ASCII) }

    private fun isXmpWithPosition(b: ByteArray, start: Int, end: Int): Boolean {
        if (end - start < XMP_HEADER.size || !matches(b, start, XMP_HEADER)) {
            return false
        }
        return GPS_WORDS.any { indexOf(b, start, end, it) >= 0 }
    }

    private fun matches(b: ByteArray, at: Int, pattern: ByteArray): Boolean {
        if (at + pattern.size > b.size) return false
        for (i in pattern.indices) if (b[at + i] != pattern[i]) return false
        return true
    }

    private fun indexOf(b: ByteArray, from: Int, to: Int, pattern: ByteArray): Int {
        var i = from
        while (i + pattern.size <= to) {
            if (matches(b, i, pattern)) return i
            i++
        }
        return -1
    }

    /** TIFF block of an EXIF segment starts at [tiff]; the segment ends at [end]. Adds a zeroing patch for the GPS IFD. */
    internal fun gpsPatches(b: ByteArray, tiff: Int, end: Int, out: MutableList<Patch>) {
        if (tiff + 8 > end) return
        val little = when {
            b[tiff] == 'I'.code.toByte() && b[tiff + 1] == 'I'.code.toByte() -> true
            b[tiff] == 'M'.code.toByte() && b[tiff + 1] == 'M'.code.toByte() -> false
            else -> return
        }
        fun u16(at: Int): Int = if (little) u8(b, at) or (u8(b, at + 1) shl 8) else (u8(b, at) shl 8) or u8(b, at + 1)
        fun u32(at: Int): Long = if (little) {
            (u8(b, at).toLong()) or (u8(b, at + 1).toLong() shl 8) or (u8(b, at + 2).toLong() shl 16) or (u8(b, at + 3).toLong() shl 24)
        } else {
            (u8(b, at).toLong() shl 24) or (u8(b, at + 1).toLong() shl 16) or (u8(b, at + 2).toLong() shl 8) or u8(b, at + 3).toLong()
        }
        if (u16(tiff + 2) != 42) return
        val ifd0 = u32(tiff + 4)
        if (ifd0 < 8 || tiff + ifd0 + 2 > end) return
        val ifd0At = (tiff + ifd0).toInt()
        val count0 = u16(ifd0At)
        var gpsOffset = -1L
        for (i in 0 until count0) {
            val e = ifd0At + 2 + i * 12
            if (e + 12 > end) return
            if (u16(e) == 0x8825) {
                gpsOffset = u32(e + 8)
            }
        }
        if (gpsOffset < 8 || tiff + gpsOffset + 2 > end) return
        val gpsAt = (tiff + gpsOffset).toInt()
        val countG = u16(gpsAt)
        if (countG > 64 || gpsAt + 2 + countG * 12 > end) return
        // values that do not fit the 4-byte field (latitude, longitude, ... as rationals) are stored elsewhere: zero them too
        for (i in 0 until countG) {
            val e = gpsAt + 2 + i * 12
            val type = u16(e + 2)
            val count = u32(e + 4)
            val unit = when (type) { 1, 2, 6, 7 -> 1; 3, 8 -> 2; 4, 9, 11 -> 4; 5, 10, 12 -> 8; else -> 0 }
            val size = unit.toLong() * count
            if (size > 4) {
                val valueAt = tiff + u32(e + 8)
                if (valueAt >= 0 && valueAt + size <= end) {
                    out.add(Patch(valueAt, ByteArray(size.toInt())))
                }
            }
        }
        // the section itself: entry count 0 (an empty IFD is valid), and its entries zeroed
        out.add(Patch(gpsAt.toLong(), ByteArray(2 + countG * 12)))
    }

    private fun u8(b: ByteArray, at: Int): Int = b[at].toInt() and 0xFF

    /** [inner] with the first bytes looked at and [patchesFor] applied while the bytes go by. Same length as [inner]. */
    class PrivateStream(private val inner: InputStream) : InputStream() {
        private var head: ByteArray = ByteArray(0)
        private var headPos = 0
        private var position = 0L
        private var patches: List<Patch> = emptyList()
        private var prepared = false

        private fun prepare() {
            if (prepared) return
            prepared = true
            val buffer = ByteArray(HEAD)
            var got = 0
            while (got < buffer.size) {
                val n = inner.read(buffer, got, buffer.size - got)
                if (n < 0) break
                got += n
            }
            head = buffer.copyOf(got)
            patches = patchesFor(head, got)
        }

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else one[0].toInt() and 0xFF
        }

        @Throws(IOException::class)
        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            prepare()
            if (len == 0) return 0
            val n: Int
            if (headPos < head.size) {
                n = min(len, head.size - headPos)
                System.arraycopy(head, headPos, buffer, off, n)
                headPos += n
            } else {
                n = inner.read(buffer, off, len)
                if (n < 0) return -1
            }
            apply(buffer, off, n)
            position += n
            return n
        }

        private fun apply(buffer: ByteArray, off: Int, n: Int) {
            for (patch in patches) {
                val from = maxOf(patch.offset, position)
                val to = min(patch.offset + patch.data.size, position + n)
                if (from < to) {
                    System.arraycopy(patch.data, (from - patch.offset).toInt(), buffer, off + (from - position).toInt(), (to - from).toInt())
                }
            }
        }

        override fun available(): Int = (head.size - headPos).coerceAtLeast(0) + (if (prepared && headPos >= head.size) inner.available() else 0)

        override fun close() = inner.close()
    }

    /** A source whose photo goes without its position. The size, name, key and date are those of [inner]. */
    class Source(private val inner: SendSource) : SendSource {
        override val name: String get() = inner.name
        override val size: Long get() = inner.size
        override val mimeType: String get() = inner.mimeType
        override val lastModified: Long get() = inner.lastModified
        override val key: String get() = inner.key
        override fun open(): InputStream = PrivateStream(inner.open())
    }

    /** True for a file that may be a JPEG photo (by name or type): only those are wrapped. */
    fun isJpeg(name: String, mimeType: String): Boolean {
        val lower = name.lowercase()
        return mimeType.equals("image/jpeg", true) || mimeType.equals("image/jpg", true) ||
            lower.endsWith(".jpg") || lower.endsWith(".jpeg")
    }

    /** [source] as it is, or without the position when [strip] is on and it is a JPEG. */
    fun wrap(source: SendSource, strip: Boolean): SendSource =
        when {
            !strip -> source
            isJpeg(source.name, source.mimeType) -> Source(source)
            VideoPrivacy.isVideo(source.name, source.mimeType) -> VideoPrivacy.Source(source)
            VideoPrivacy.isHeic(source.name) -> VideoPrivacy.Source(source, heic = true)
            else -> source
        }
}
