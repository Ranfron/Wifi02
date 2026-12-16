package wifip2p.ui.app.transfer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The registry of already-saved files is appended to (one line per file), survives a restart and a torn last line. */
class CompletedLogTest {
    private val root: File = java.nio.file.Files.createTempDirectory("wfp2p-log").toFile()

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun store() = FileIncomingStore(File(root, "meta"), FileMedium(File(root, "files").also { it.mkdirs() }))

    private fun save(store: FileIncomingStore, i: Int) {
        val opened = store.open("key-$i", "f$i.bin", 10, "application/octet-stream", 1_000L + i) as Opened.Receiving
        opened.file.stream.write(ByteArray(10) { i.toByte() })
        opened.file.commit()
    }

    @Test
    fun oneLinePerFileAndEverythingIsRememberedAfterARestart() {
        val first = store()
        for (i in 0 until 400) save(first, i)
        val log = File(root, "meta/completed.log")
        assertEquals("one line per file, no rewriting", 400, log.readLines().size)

        val second = store() // a new run of the app reads the log
        for (i in 0 until 400) {
            val again = second.open("key-$i", "f$i.bin", 10, "application/octet-stream", 1_000L + i)
            assertTrue("file $i must be known as saved", again is Opened.AlreadyStored)
        }
    }

    @Test
    fun aTornLastLineIsIgnored() {
        val first = store()
        for (i in 0 until 5) save(first, i)
        File(root, "meta/completed.log").appendText("key-torn\t10\t99")  // the app died in the middle of a write
        val second = store()
        assertTrue(second.open("key-3", "f3.bin", 10, "application/octet-stream", 1_003L) is Opened.AlreadyStored)
        assertTrue(second.open("key-torn", "t.bin", 10, "application/octet-stream", 99L) is Opened.Receiving)
    }

    @Test
    fun aFileSavedAgainUnderTheSameKeyReplacesItsLine() {
        val s = store()
        save(s, 1)
        // the user deleted the file: it is a new file under the same key
        File(File(root, "files"), "f1.bin").delete()
        val reopened = s.open("key-1", "f1.bin", 10, "application/octet-stream", 1_001L)
        assertTrue(reopened is Opened.Receiving)
        (reopened as Opened.Receiving).file.stream.write(ByteArray(10))
        reopened.file.commit()
        val again = store().open("key-1", "f1.bin", 10, "application/octet-stream", 1_001L)
        assertTrue(again is Opened.AlreadyStored)
    }
}

/** History and ledger bookkeeping must stay cheap per file. */
class BookkeepingCostTest {
    private val root: File = java.nio.file.Files.createTempDirectory("wfp2p-book").toFile()

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun entry(i: Int) = HistoryEntry(
        time = i.toLong(), outgoing = i % 2 == 0, peer = "peer", name = "f$i", size = 10L,
        state = FileState.DONE, location = "loc$i", reason = ""
    )

    @Test
    fun historyKeepsTheNewestAndStaysSmall() {
        val file = File(root, "history.log")
        val history = HistoryLog(file, capacity = 50)
        for (i in 0 until 400) history.add(entry(i))
        val list = history.list()
        assertEquals(50, list.size)
        assertEquals("f399", list.first().name)   // newest first
        assertEquals("f350", list.last().name)
        assertTrue("the file is compacted now and then (${file.readLines().size} lines)", file.readLines().size <= 50 + 100)
        // a new run of the app sees the same
        val again = HistoryLog(file, capacity = 50).list()
        assertEquals(list.map { it.name }, again.map { it.name })
    }

    @Test
    fun manyRemovalsAreWrittenInOneGo() {
        val file = File(root, "outgoing.log")
        val ledger = OutgoingLedger(file, deferRemovalWritesMs = 80)
        val entries = (0 until 300).map {
            OutgoingEntry("k$it", "content://x/$it", "f$it", 10L, 0L, FileState.INTERRUPTED, "", 0L)
        }
        ledger.putAll(entries)
        for (e in entries) ledger.remove(e.key)
        Thread.sleep(400)
        assertEquals(0, OutgoingLedger(file).all().size)
        assertEquals(0, ledger.all().size)
    }

    @Test
    fun withoutDeferralNothingChanges() {
        val file = File(root, "outgoing2.log")
        val ledger = OutgoingLedger(file)
        ledger.put(OutgoingEntry("a", "content://x/a", "a", 1L, 0L, FileState.INTERRUPTED, "", 0L))
        ledger.remove("a")
        assertEquals(0, OutgoingLedger(file).all().size) // immediately
    }
}
