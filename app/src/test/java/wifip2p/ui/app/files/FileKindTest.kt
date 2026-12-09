package wifip2p.ui.app.files

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class FileKindTest {

    @Test
    fun kindFromExtension() {
        assertEquals(FileKind.IMAGE, FileKind.of("IMG_1.JPG"))
        assertEquals(FileKind.VIDEO, FileKind.of("clip.mp4"))
        assertEquals(FileKind.AUDIO, FileKind.of("song.mp3"))
        assertEquals(FileKind.DOCUMENT, FileKind.of("report.pdf"))
        assertEquals(FileKind.DOCUMENT, FileKind.of("sheet.xlsx"))
        assertEquals(FileKind.APK, FileKind.of("app-release.apk"))
        assertEquals(FileKind.APK, FileKind.of("game.xapk"))
        assertEquals(FileKind.ARCHIVE, FileKind.of("backup.zip"))
        assertEquals(FileKind.ARCHIVE, FileKind.of("data.7z"))
        assertEquals(FileKind.OTHER, FileKind.of("mystery.bin"))
        assertEquals(FileKind.OTHER, FileKind.of("noextension"))
    }

    @Test
    fun kindOfAPathUsesTheFileName() {
        assertEquals(FileKind.IMAGE, FileKind.of("Trip.zip/day1/a.jpg"))
        assertEquals(FileKind.OTHER, FileKind.of("photos.jpg/readme"))
    }

    @Test
    fun mimeTypeIsUsedWhenTheExtensionSaysNothing() {
        assertEquals(FileKind.IMAGE, FileKind.of("photo", "image/jpeg"))
        assertEquals(FileKind.VIDEO, FileKind.of("clip", "video/mp4"))
        assertEquals(FileKind.AUDIO, FileKind.of("voice", "audio/amr"))
        assertEquals(FileKind.DOCUMENT, FileKind.of("notes", "text/plain"))
        assertEquals(FileKind.APK, FileKind.of("install", "application/vnd.android.package-archive"))
        assertEquals(FileKind.ARCHIVE, FileKind.of("pack", "application/zip"))
        assertEquals(FileKind.OTHER, FileKind.of("blob", "application/octet-stream"))
    }

    private val zone = TimeZone.getTimeZone("Asia/Kolkata")

    private fun at(day: Int, hour: Int): Long {
        val c = Calendar.getInstance(zone)
        c.clear()
        c.set(2026, Calendar.DECEMBER, day, hour, 30, 0)
        return c.timeInMillis
    }

    @Test
    fun dateBuckets() {
        val now = at(20, 15)
        assertEquals(DateBucket.TODAY, DateBucket.of(at(20, 0), now, zone))
        assertEquals(DateBucket.TODAY, DateBucket.of(at(20, 23), now, zone))
        assertEquals(DateBucket.TODAY, DateBucket.of(at(21, 9), now, zone))
        assertEquals(DateBucket.YESTERDAY, DateBucket.of(at(19, 23), now, zone))
        assertEquals(DateBucket.THIS_WEEK, DateBucket.of(at(18, 8), now, zone))
        assertEquals(DateBucket.THIS_WEEK, DateBucket.of(at(14, 8), now, zone))
        assertEquals(DateBucket.THIS_MONTH, DateBucket.of(at(13, 8), now, zone))
        assertEquals(DateBucket.THIS_MONTH, DateBucket.of(at(1, 8), now, zone))
        assertEquals(DateBucket.EARLIER, DateBucket.of(at(20, 8) - 40L * 86_400_000L, now, zone))
    }
}
