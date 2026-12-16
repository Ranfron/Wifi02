package wifip2p.ui.app.transfer

import java.io.File
import java.io.IOException

/** One record per line, tab-separated. The escaping keeps names with tabs or line breaks safe. */
object TabLog {

    fun encode(fields: List<String>): String = fields.joinToString("\t") { escape(it) }

    fun decode(line: String): List<String> {
        val fields = ArrayList<String>()
        val current = StringBuilder()
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (c == '\\' && i + 1 < line.length) {
                current.append(
                    when (line[i + 1]) {
                        't' -> '\t'
                        'n' -> '\n'
                        'r' -> '\r'
                        else -> line[i + 1]
                    }
                )
                i += 2
                continue
            }
            if (c == '\t') {
                fields.add(current.toString())
                current.setLength(0)
            } else {
                current.append(c)
            }
            i++
        }
        fields.add(current.toString())
        return fields
    }

    private fun escape(value: String): String {
        val out = StringBuilder(value.length + 8)
        for (c in value) {
            when (c) {
                '\\' -> out.append("\\\\")
                '\t' -> out.append("\\t")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                else -> out.append(c)
            }
        }
        return out.toString()
    }
}

internal fun readRecordLines(file: File): List<String> =
    if (file.isFile) file.readLines(Charsets.UTF_8).filter { it.isNotEmpty() } else emptyList()

/** Replaces [file] by writing a temp file first and renaming it over the old one. */
internal fun writeAtomic(file: File, text: String) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, file.name + ".tmp")
    tmp.writeText(text, Charsets.UTF_8)
    if (file.exists() && !file.delete()) {
        throw IOException("Cannot replace ${file.name}")
    }
    if (!tmp.renameTo(file)) {
        throw IOException("Cannot save ${file.name}")
    }
}

/**
 * A file on the SENDING side that did not arrive completely. It keeps what is needed to send it
 * again from where it stopped: the content URI (permission persisted by the app) and the [key] that
 * tells the receiver which partial data belongs to it.
 */
data class OutgoingEntry(
    val key: String,
    val uri: String,
    val name: String,
    val size: Long,
    val lastModified: Long,
    val state: FileState,
    val reason: String,
    val updatedAt: Long,
    /**
     * The phone this file belongs to (see [Outbox.peerKey]); "" while it waits for the first phone that
     * connects. A file that belongs to one phone is never sent to another one by itself.
     */
    val peerKey: String = "",
    /** The name of that phone, to tell the user whose file this is. */
    val peerName: String = ""
)

class OutgoingLedger(
    private val file: File,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /**
     * > 0: the file is rewritten at most once per this many milliseconds after a REMOVAL (a finished file). Rewriting it
     * for every one of a thousand finished files was quadratic work; losing the last second in a crash only means a file
     * that already arrived is offered again (the receiver says it has it). Storing an entry is always written at once.
     */
    private val deferRemovalWritesMs: Long = 0
) {
    private val lock = Any()
    private var saveScheduled = false
    private val timer by lazy {
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "wfp2p-ledger").also { it.isDaemon = true }
        }
    }

    private fun saveLater() {
        if (deferRemovalWritesMs <= 0) {
            save()
            return
        }
        if (saveScheduled) {
            return
        }
        saveScheduled = true
        timer.schedule({
            synchronized(lock) {
                saveScheduled = false
                try {
                    save()
                } catch (_: Exception) {
                }
            }
        }, deferRemovalWritesMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }
    private var entries: LinkedHashMap<String, OutgoingEntry>? = null

    /** Newest first. */
    fun all(): List<OutgoingEntry> = synchronized(lock) { loaded().values.sortedByDescending { it.updatedAt } }

    fun get(key: String): OutgoingEntry? = synchronized(lock) { loaded()[key] }

    /** Stores or replaces the entry and stamps it with the current time. */
    fun put(entry: OutgoingEntry) {
        synchronized(lock) {
            loaded()[entry.key] = entry.copy(updatedAt = clock())
            save()
        }
    }

    /** Stores many entries with ONE write of the file (a folder can hold thousands of files). */
    fun putAll(list: List<OutgoingEntry>) {
        if (list.isEmpty()) {
            return
        }
        synchronized(lock) {
            val now = clock()
            val map = loaded()
            for (entry in list) {
                map[entry.key] = entry.copy(updatedAt = now)
            }
            save()
        }
    }

    fun remove(key: String): OutgoingEntry? = synchronized(lock) {
        val removed = loaded().remove(key)
        if (removed != null) {
            saveLater()
        }
        removed
    }

    /** Removes and returns the entries that were not touched for [maxAgeMs]. */
    fun purgeOlderThan(maxAgeMs: Long): List<OutgoingEntry> = synchronized(lock) {
        val limit = clock() - maxAgeMs
        val expired = loaded().values.filter { it.updatedAt < limit }
        if (expired.isNotEmpty()) {
            expired.forEach { loaded().remove(it.key) }
            save()
        }
        expired
    }

    private fun loaded(): LinkedHashMap<String, OutgoingEntry> {
        entries?.let { return it }
        val map = LinkedHashMap<String, OutgoingEntry>()
        for (line in readRecordLines(file)) {
            decode(line)?.let { map[it.key] = it }
        }
        entries = map
        return map
    }

    private fun save() {
        val text = loaded().values.joinToString("") { TabLog.encode(encode(it)) + "\n" }
        writeAtomic(file, text)
    }

    private fun encode(e: OutgoingEntry): List<String> = listOf(
        e.key, e.uri, e.name, e.size.toString(), e.lastModified.toString(),
        e.state.name, e.reason, e.updatedAt.toString(), e.peerKey, e.peerName
    )

    private fun decode(line: String): OutgoingEntry? {
        val f = TabLog.decode(line)
        if (f.size < 8) {
            return null
        }
        return try {
            OutgoingEntry(
                key = f[0], uri = f[1], name = f[2], size = f[3].toLong(), lastModified = f[4].toLong(),
                state = FileState.valueOf(f[5]), reason = f[6], updatedAt = f[7].toLong(),
                // lines written by older builds end after updatedAt
                peerKey = f.getOrElse(8) { "" }, peerName = f.getOrElse(9) { "" }
            )
        } catch (_: Exception) {
            null
        }
    }
}

/** One finished file, in either direction. */
data class HistoryEntry(
    val time: Long,
    val outgoing: Boolean,
    val peer: String,
    val name: String,
    val size: Long,
    val state: FileState,
    val location: String,
    val reason: String
)

/** Persistent list of finished transfers. Keeps the newest [capacity] entries. */
class HistoryLog(private val file: File, private val capacity: Int = 500) {

    private val lock = Any()

    /** Newest first. */
    fun list(): List<HistoryEntry> = synchronized(lock) { readAll().reversed() }

    /** Lines in the file, or -1 while it has not been counted yet. */
    private var lines = -1

    /**
     * One line is appended per finished file. (Reading and rewriting all [capacity] entries for every file cost a few
     * milliseconds each - a folder of a thousand photos kept the phone busy with its own bookkeeping.) The file is
     * rewritten with the newest [capacity] entries only when it has grown [SLACK] lines past that.
     */
    fun add(entry: HistoryEntry) {
        synchronized(lock) {
            if (lines < 0) {
                lines = readRecordLines(file).size
            }
            try {
                file.parentFile?.mkdirs()
                file.appendText(TabLog.encode(encode(entry)) + "\n", Charsets.UTF_8)
                lines++
            } catch (_: java.io.IOException) {
                val all = readAll() + entry
                writeAtomic(file, all.takeLast(capacity).joinToString("") { TabLog.encode(encode(it)) + "\n" })
                lines = minOf(all.size, capacity)
                return
            }
            if (lines > capacity + SLACK) {
                writeAtomic(file, readAll().takeLast(capacity).joinToString("") { TabLog.encode(encode(it)) + "\n" })
                lines = capacity
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            file.delete()
            lines = 0
        }
    }

    private fun readAll(): List<HistoryEntry> = readRecordLines(file).mapNotNull { decode(it) }.takeLast(capacity)

    private companion object {
        const val SLACK = 100
    }

    private fun encode(e: HistoryEntry): List<String> = listOf(
        e.time.toString(), if (e.outgoing) "1" else "0", e.peer, e.name,
        e.size.toString(), e.state.name, e.location, e.reason
    )

    private fun decode(line: String): HistoryEntry? {
        val f = TabLog.decode(line)
        if (f.size < 8) {
            return null
        }
        return try {
            HistoryEntry(
                time = f[0].toLong(), outgoing = f[1] == "1", peer = f[2], name = f[3],
                size = f[4].toLong(), state = FileState.valueOf(f[5]), location = f[6], reason = f[7]
            )
        } catch (_: Exception) {
            null
        }
    }
}
