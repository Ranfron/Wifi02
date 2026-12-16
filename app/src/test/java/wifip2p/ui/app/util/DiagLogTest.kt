package wifip2p.ui.app.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DiagLogTest {
    private val root: File = java.nio.file.Files.createTempDirectory("wfp2p-diag").toFile()

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private val t0 = 1_800_000_000_000L

    @Test
    fun linesHaveATimeATagAndStayOnOneLine() {
        val log = DiagLog(File(root, "d.log")) { t0 }
        log.log("link up", "peer=Pixel\nsecond line\r")
        val text = log.tail()
        assertEquals(1, text.lines().filter { it.isNotBlank() }.size)
        assertTrue(text, text.contains("link_up peer=Pixel second line"))
        assertTrue(text.startsWith("2027-") || text.startsWith("2026-") || text.startsWith("2025-"))
    }

    @Test
    fun theLogIsCutToItsNewestPartAndKeepsWorking() {
        val file = File(root, "d.log")
        val log = DiagLog(file, maxBytes = 4_000) { t0 }
        for (i in 0 until 300) log.log("T", "line number $i with some padding to make it longer")
        assertTrue("size ${file.length()}", file.length() <= 4_000 + 200)
        val text = log.tail()
        assertTrue(text.contains("line number 299"))
        assertFalse(text.contains("line number 0 "))
        // every kept line is whole
        assertTrue(text.lines().filter { it.isNotBlank() }.all { it.contains(" T line number ") })
        log.log("T", "after the cut")
        assertTrue(log.tail().contains("after the cut"))
    }

    @Test
    fun tailReturnsWholeLinesOnly() {
        val log = DiagLog(File(root, "d.log")) { t0 }
        for (i in 0 until 50) log.log("T", "message $i")
        val short = log.tail(200)
        assertTrue(short.length <= 200)
        assertTrue(short.lines().filter { it.isNotBlank() }.all { it.contains(" T message ") })
    }

    @Test
    fun aCrashIsLoggedWithItsStack() {
        val log = DiagLog(File(root, "d.log")) { t0 }
        log.crash("main", IllegalStateException("boom"))
        val text = log.tail()
        assertTrue(text.contains("CRASH thread=main"))
        assertTrue(text.contains("IllegalStateException: boom"))
        assertTrue(text.lines().filter { it.isNotBlank() }.size == 1)
    }

    @Test
    fun clearAndAnUnwritablePlaceNeverThrow() {
        val log = DiagLog(File(root, "d.log")) { t0 }
        log.log("T", "x")
        log.clear()
        assertEquals("", log.tail())
        val blocked = File(root, "afile").also { it.writeText("x") }
        DiagLog(File(blocked, "inside/d.log")).log("T", "x") // the parent is a file: nothing can be written, nothing is thrown
    }
}
