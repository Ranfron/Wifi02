package wifip2p.ui.app.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Received names: direction tricks, invisible characters and broken surrogates; risky-file badge; speed trend. */
class NameSafetyTest {

    @Test
    fun rightToLeftOverrideCannotReorderTheName() {
        // "invoice" + RLO + "fdp.exe" would be drawn as "invoiceexe.pdf"
        val clean = FileNames.sanitize("invoice\u202Efdp.exe")
        assertEquals("invoice_fdp.exe", clean)
        assertTrue(FileNames.looksSpoofed("invoice\u202Efdp.exe"))
        assertEquals("a_b.txt", FileNames.sanitize("a\u2066b.txt"))
        assertEquals("a_b.txt", FileNames.sanitize("a\u200Fb.txt"))
    }

    @Test
    fun invisibleCharactersAreDropped() {
        assertEquals("report.pdf", FileNames.sanitize("rep\u200Bort\uFEFF.pdf"))
        assertEquals("ab.txt", FileNames.sanitize("a\u2060b.txt"))
        assertTrue(FileNames.looksSpoofed("a\u200Bb"))
    }

    @Test
    fun hindiJoinersAndEmojiSurvive() {
        // ZWJ / ZWNJ shape Hindi and Persian words; a complete surrogate pair is one emoji
        val hindi = "\u0915\u094D\u200D\u0937.pdf"
        assertEquals(hindi, FileNames.sanitize(hindi))
        assertFalse(FileNames.looksSpoofed(hindi))
        val emoji = "trip \uD83D\uDE80.mp4"
        assertEquals(emoji, FileNames.sanitize(emoji))
        assertFalse(FileNames.looksSpoofed(emoji))
    }

    @Test
    fun loneSurrogatesBecomeUnderscores() {
        assertEquals("a_b.txt", FileNames.sanitize("a\uD83Db.txt"))
        assertEquals("a_b.txt", FileNames.sanitize("a\uDE80b.txt"))
        assertTrue(FileNames.looksSpoofed("a\uD83Db"))
    }

    @Test
    fun cleanNamesAreUntouched() {
        assertFalse(FileNames.looksSpoofed("photo (1).jpg"))
        assertFalse(FileNames.looksSpoofed(null))
        assertEquals("photo (1).jpg", FileNames.sanitize("photo (1).jpg"))
        // inside a folder path every part is cleaned: the override becomes "_", the zero-width space vanishes
        assertEquals("Trip/day_1/ab.jpg", FileNames.sanitizePath("Trip/day\u202E1/a\u200Bb.jpg"))
    }

    @Test
    fun spoofedNameStillNeverEmpty() {
        assertEquals("file", FileNames.sanitize("\u200B\u200B"))
        assertEquals("file", FileNames.sanitize("\u2060"))
    }

    // ---- RiskyFile

    @Test
    fun runnableFilesAreMarked() {
        assertEquals(RiskyFile.Kind.APP, RiskyFile.kindOf("Game_1.2.apk"))
        assertEquals(RiskyFile.Kind.APP, RiskyFile.kindOf("bundle.XAPK"))
        assertEquals(RiskyFile.Kind.PROGRAM, RiskyFile.kindOf("setup.exe"))
        assertEquals(RiskyFile.Kind.PROGRAM, RiskyFile.kindOf("setup.exe. "))
        assertEquals(RiskyFile.Kind.SCRIPT, RiskyFile.kindOf("run.BAT"))
        assertEquals(RiskyFile.Kind.SCRIPT, RiskyFile.kindOf("x.ps1"))
    }

    @Test
    fun ordinaryFilesAreNotMarked() {
        assertNull(RiskyFile.kindOf("photo.jpg"))
        assertNull(RiskyFile.kindOf("notes.txt"))
        assertNull(RiskyFile.kindOf("archive.zip"))
        assertNull(RiskyFile.kindOf("noextension"))
        assertNull(RiskyFile.kindOf("endswithdot."))
        assertNull(RiskyFile.kindOf(null))
        assertNull(RiskyFile.kindOf(".gitignore"))
    }

    @Test
    fun doubleExtensionIsCaught() {
        assertTrue(RiskyFile.hasDoubleExtension("invoice.pdf.exe"))
        assertTrue(RiskyFile.hasDoubleExtension("photo.JPG.apk"))
        assertFalse(RiskyFile.hasDoubleExtension("setup.exe"))
        assertFalse(RiskyFile.hasDoubleExtension("my.app.apk"))
        assertFalse(RiskyFile.hasDoubleExtension("photo.jpg"))
        assertFalse(RiskyFile.hasDoubleExtension(null))
    }

    // ---- SpeedTrend

    @Test
    fun trendKeepsOrderAndPeak() {
        val t = SpeedTrend(capacity = 4, minGapMillis = 100)
        for (i in 1..3) {
            assertTrue(t.push(i * 1000L, i * 200L))
        }
        assertEquals(3, t.size)
        assertEquals(3000L, t.peak)
        assertEquals(listOf(1000.0, 2000.0, 3000.0), t.samples().toList())
    }

    @Test
    fun trendDropsOldSamplesWhenFull() {
        val t = SpeedTrend(capacity = 3, minGapMillis = 10)
        for (i in 1..5) {
            t.push(i * 10L, i * 100L)
        }
        assertEquals(listOf(30.0, 40.0, 50.0), t.samples().toList())
        assertEquals(50L, t.peak)
    }

    @Test
    fun trendMergesSamplesCloserThanTheGap() {
        val t = SpeedTrend(capacity = 8, minGapMillis = 250)
        assertTrue(t.push(100, 0))
        assertFalse(t.push(500, 100))   // too soon: replaces the last value, no new sample
        assertEquals(1, t.size)
        assertEquals(listOf(500.0), t.samples().toList())
        assertEquals(500L, t.peak)
        assertTrue(t.push(700, 400))
        assertEquals(2, t.size)
    }

    @Test
    fun averageIgnoresIdleStart() {
        val t = SpeedTrend(capacity = 8, minGapMillis = 1)
        t.push(0, 0)
        t.push(0, 10)
        t.push(2000, 20)
        t.push(4000, 30)
        assertEquals(3000L, t.averageActive())
        t.reset()
        assertEquals(0, t.size)
        assertEquals(0L, t.peak)
        assertEquals(0L, t.averageActive())
    }

    @Test
    fun negativeSpeedIsIgnored() {
        val t = SpeedTrend()
        assertFalse(t.push(-5, 0))
        assertEquals(0, t.size)
    }
}
