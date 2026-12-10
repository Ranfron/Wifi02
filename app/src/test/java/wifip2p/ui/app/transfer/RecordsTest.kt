package wifip2p.ui.app.transfer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The persistent records: escaping, the outgoing ledger for resume, and the history log. */
class RecordsTest {

    private val root: File = java.nio.file.Files.createTempDirectory("wfp2p-records").toFile()
    private var now = 5_000_000_000L

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun tabLogSurvivesTabsNewlinesAndBackslashes() {
        val fields = listOf("plain", "with\ttab", "two\nlines", "back\\slash", "", "trailing\\")
        val line = TabLog.encode(fields)
        assertTrue("one record is one line", !line.contains('\n'))
        assertEquals(fields, TabLog.decode(line))
    }

    private fun entry(key: String, state: FileState = FileState.INTERRUPTED) = OutgoingEntry(
        key = key, uri = "content://media/$key", name = "$key.bin", size = 100, lastModified = 7,
        state = state, reason = "link broke", updatedAt = 0
    )

    @Test
    fun ledgerKeepsTheOwnerOfAFileAndReadsLinesOfOlderBuilds() {
        val file = File(root, "outgoing.log")
        val ledger = OutgoingLedger(file, clock = { now })
        ledger.put(entry("mine").copy(peerKey = "id:abc", peerName = "Redmi\tNote"))
        // a line as version 1.1.0 wrote it: eight fields, no owner
        file.appendText(TabLog.encode(listOf("old", "content://media/old", "old.bin", "5", "1", "INTERRUPTED", "x", "9")) + "\n")
        val reloaded = OutgoingLedger(file, clock = { now })
        assertEquals("id:abc", reloaded.get("mine")!!.peerKey)
        assertEquals("Redmi\tNote", reloaded.get("mine")!!.peerName)
        assertEquals("", reloaded.get("old")!!.peerKey)
        assertEquals(FileState.INTERRUPTED, reloaded.get("old")!!.state)
    }

    @Test
    fun putAllStoresManyEntriesWithOneWrite() {
        val file = File(root, "outgoing.log")
        val ledger = OutgoingLedger(file, clock = { now })
        ledger.put(entry("old"))
        ledger.putAll((1..3000).map { entry("f$it", FileState.QUEUED) })
        ledger.putAll(emptyList())
        val reloaded = OutgoingLedger(file, clock = { now })
        assertEquals(3001, reloaded.all().size)
        assertEquals("f2999.bin", reloaded.get("f2999")!!.name)
        assertEquals(now, reloaded.get("f1")!!.updatedAt)
    }

    @Test
    fun outgoingLedgerKeepsEntriesAcrossRestarts() {
        val file = File(root, "outgoing.log")
        val ledger = OutgoingLedger(file, clock = { now })
        ledger.put(entry("a"))
        ledger.put(entry("b", FileState.FAILED))
        val reopened = OutgoingLedger(file, clock = { now })
        assertEquals(setOf("a", "b"), reopened.all().map { it.key }.toSet())
        assertEquals(FileState.FAILED, reopened.get("b")!!.state)
        assertEquals("content://media/a", reopened.get("a")!!.uri)
        reopened.remove("a")
        assertNull(OutgoingLedger(file, clock = { now }).get("a"))
    }

    @Test
    fun outgoingLedgerExpiresEntriesNotTouchedForFiveDays() {
        val file = File(root, "outgoing.log")
        val ledger = OutgoingLedger(file, clock = { now })
        ledger.put(entry("old"))
        now += 6L * 24 * 60 * 60 * 1000
        ledger.put(entry("fresh"))
        val expired = ledger.purgeOlderThan(5L * 24 * 60 * 60 * 1000)
        assertEquals(listOf("old"), expired.map { it.key })
        assertEquals(listOf("fresh"), ledger.all().map { it.key })
    }

    @Test
    fun historyKeepsTheNewestEntriesOnly() {
        val history = HistoryLog(File(root, "history.log"), capacity = 3)
        for (i in 1..5) {
            history.add(HistoryEntry(i.toLong(), i % 2 == 0, "peer", "f$i.bin", i * 10L, FileState.DONE, "/x/$i", ""))
        }
        val list = HistoryLog(File(root, "history.log"), capacity = 3).list()
        assertEquals(listOf("f5.bin", "f4.bin", "f3.bin"), list.map { it.name })
        assertTrue(list[0].outgoing.not())
        assertTrue(list[1].outgoing)
        history.clear()
        assertTrue(HistoryLog(File(root, "history.log")).list().isEmpty())
    }
}
