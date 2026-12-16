package wifip2p.ui.app.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** A JPEG goes without its position, with the same size and every other byte as it was. */
class LocationPrivacyTest {

    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
    private fun be16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    private fun be32(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())

    /**
     * A JPEG: SOI, an EXIF segment with IFD0 (orientation + GPS pointer) and a GPS IFD (ref, lat, lon as rationals),
     * an XMP segment (optionally with a position), then some "image data".
     */
    private fun jpeg(little: Boolean, xmpPosition: Boolean = false, withGps: Boolean = true): ByteArray {
        val w16: (Int) -> ByteArray = if (little) ::le16 else ::be16
        val w32: (Int) -> ByteArray = if (little) ::le32 else ::be32
        val tiff = ByteArrayOutputStream()
        tiff.write(if (little) "II".toByteArray() else "MM".toByteArray())
        tiff.write(w16(42)); tiff.write(w32(8))
        // IFD0 at 8: 2 entries (orientation, GPS pointer) -> 2 + 24 + 4 = 30 bytes, GPS IFD at 38
        tiff.write(w16(if (withGps) 2 else 1))
        tiff.write(w16(0x0112)); tiff.write(w16(3)); tiff.write(w32(1)); tiff.write(w16(6)); tiff.write(w16(0)) // orientation 6
        if (withGps) {
            tiff.write(w16(0x8825)); tiff.write(w16(4)); tiff.write(w32(1)); tiff.write(w32(38))
        }
        tiff.write(w32(0)) // next IFD
        if (withGps) {
            // GPS IFD at 38: 3 entries: ref (ascii 2 chars, inline), latitude (3 rationals = 24 bytes, at 80), longitude (at 104)
            tiff.write(w16(3))
            tiff.write(w16(1)); tiff.write(w16(2)); tiff.write(w32(2)); tiff.write(byteArrayOf('N'.code.toByte(), 0, 0, 0))
            tiff.write(w16(2)); tiff.write(w16(5)); tiff.write(w32(3)); tiff.write(w32(80))
            tiff.write(w16(4)); tiff.write(w16(5)); tiff.write(w32(3)); tiff.write(w32(104))
            tiff.write(w32(0))
            while (tiff.size() < 80) tiff.write(0)
            repeat(48) { tiff.write(0x40 + (it % 16)) } // the position
        }
        val exif = ByteArrayOutputStream()
        exif.write("Exif".toByteArray()); exif.write(0); exif.write(0)
        exif.write(tiff.toByteArray())
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte())); out.write(be16(exif.size() + 2)); out.write(exif.toByteArray())
        val xmp = ("http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta " + (if (xmpPosition) "exif:GPSLatitude=\"12,34N\" " else "") + "xmp:Rating=\"3\"/>").toByteArray()
        out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte())); out.write(be16(xmp.size + 2)); out.write(xmp)
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 4, 1, 2))
        repeat(2000) { out.write(it % 251) }
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun patched(bytes: ByteArray): ByteArray {
        val src = object : SendSource {
            override val name = "a.jpg"
            override val size = bytes.size.toLong()
            override val mimeType = "image/jpeg"
            override val lastModified = 0L
            override fun open(): InputStream = bytes.inputStream()
        }
        return LocationPrivacy.wrap(src, true).open().use { it.readBytes() }
    }

    private fun differingOffsets(a: ByteArray, b: ByteArray) = a.indices.filter { a[it] != b[it] }

    @Test
    fun theGpsValuesAndSectionAreZeroedAndNothingElseChanges() {
        for (little in listOf(true, false)) {
            val original = jpeg(little)
            val clean = patched(original)
            assertEquals("same size", original.size, clean.size)
            val changed = differingOffsets(original, clean)
            assertTrue("something was blanked", changed.isNotEmpty())
            // the orientation entry, the date-less IFD0 and the image data are exactly as they were
            val gpsIfdStart = original.indexOfSequence(("Exif".toByteArray() + byteArrayOf(0, 0))) + 6 + 38
            assertTrue("only the GPS section (and its values) changed", changed.all { it >= gpsIfdStart })
            // the position bytes (0x40..0x4F) are gone
            val tiffAt = original.indexOfSequence("Exif".toByteArray() + byteArrayOf(0, 0)) + 6
            assertTrue("the position was there", (80 until 128).any { original[tiffAt + it].toInt() != 0 })
            assertTrue("and is gone", (80 until 128).all { clean[tiffAt + it].toInt() == 0 })
            // the GPS IFD now says "0 entries"
            val ifd = original.indexOfSequence("Exif".toByteArray() + byteArrayOf(0, 0)) + 6 + 38
            assertEquals(0, clean[ifd].toInt()); assertEquals(0, clean[ifd + 1].toInt())
            // the image data is untouched
            assertEquals(original.takeLast(2000).toList(), clean.takeLast(2000).toList())
        }
    }

    @Test
    fun aPhotoWithoutPositionIsNotChanged() {
        val original = jpeg(true, withGps = false)
        assertEquals(original.toList(), patched(original).toList())
    }

    @Test
    fun anXmpBlockWithAPositionIsHiddenFromReaders() {
        val original = jpeg(false, xmpPosition = true, withGps = false)
        val clean = patched(original)
        assertEquals(original.size, clean.size)
        val changed = differingOffsets(original, clean)
        assertEquals(1, changed.size)
        assertEquals(0xE1, original[changed[0]].toInt() and 0xFF)
        assertEquals(0xEF, clean[changed[0]].toInt() and 0xFF)
        // an XMP block without a position is left alone
        val plain = jpeg(false, xmpPosition = false, withGps = false)
        assertEquals(plain.toList(), patched(plain).toList())
    }

    @Test
    fun filesThatAreNotJpegsOrAreDamagedPassUnchanged() {
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()) + ByteArray(500) { it.toByte() }
        assertEquals(png.toList(), patched(png).toList())
        val truncated = jpeg(true).copyOf(40) // cut in the middle of the EXIF segment
        assertEquals(truncated.toList(), patched(truncated).toList())
        val garbage = ByteArray(300) { (it * 7).toByte() }
        assertEquals(garbage.toList(), patched(garbage).toList())
        assertEquals(0, patched(ByteArray(0)).size)
        // a lying segment length or entry count must not crash anything
        val lying = jpeg(true)
        lying[5] = 0xFF.toByte(); lying[6] = 0xFF.toByte()
        assertEquals(lying.size, patched(lying).size)
    }

    @Test
    fun readingInSmallPiecesGivesTheSameBytes() {
        val original = jpeg(true)
        val whole = patched(original)
        val src = object : SendSource {
            override val name = "a.jpg"; override val size = original.size.toLong(); override val mimeType = "image/jpeg"
            override val lastModified = 0L
            override fun open(): InputStream = original.inputStream()
        }
        val pieces = ByteArrayOutputStream()
        LocationPrivacy.wrap(src, true).open().use { s ->
            val buf = ByteArray(7)
            while (true) { val n = s.read(buf); if (n < 0) break; pieces.write(buf, 0, n) }
        }
        assertEquals(whole.toList(), pieces.toByteArray().toList())
        // a resume skips the first bytes: the rest is the same as in the whole
        val skipped = LocationPrivacy.wrap(src, true).open().use { s -> var left = 100L; val skipBuf = ByteArray(33); while (left > 0) { val n = s.read(skipBuf, 0, minOf(skipBuf.size.toLong(), left).toInt()); if (n < 0) break; left -= n }; s.readBytes() }
        assertEquals(whole.drop(100), skipped.toList())
    }

    @Test
    fun onlyJpegsAreWrappedAndOnlyWhenSwitchedOn() {
        val src = object : SendSource {
            override val name = "IMG.JPG"; override val size = 1L; override val mimeType = "image/jpeg"; override val lastModified = 0L
            override fun open(): InputStream = ByteArray(1).inputStream()
        }
        assertTrue(LocationPrivacy.wrap(src, true) is LocationPrivacy.Source)
        assertTrue(LocationPrivacy.wrap(src, false) === src)
        val doc = object : SendSource {
            override val name = "a.pdf"; override val size = 1L; override val mimeType = "application/pdf"; override val lastModified = 0L
            override fun open(): InputStream = ByteArray(1).inputStream()
        }
        assertTrue(LocationPrivacy.wrap(doc, true) === doc)
        assertTrue(LocationPrivacy.isJpeg("x.JPEG", "application/octet-stream"))
    }

    private fun ByteArray.indexOfSequence(pattern: ByteArray): Int {
        outer@ for (i in 0..size - pattern.size) {
            for (j in pattern.indices) if (this[i + j] != pattern[j]) continue@outer
            return i
        }
        return -1
    }
}
