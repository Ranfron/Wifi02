package wifip2p.ui.app.transfer

import java.util.concurrent.atomic.AtomicLongArray

/** What each connection of the moving big file is doing right now, for the live panel. */
object LiveStats {

    class Meter {
        private var last = LongArray(0)
        private var lastAt = 0L

        /** MB/s of each connection over the last half second or so. */
        @Volatile
        var rates = DoubleArray(0)
            private set

        @Volatile
        var active = 0
            private set

        @Volatile
        var chunkKb = 0
            private set

        @Volatile
        private var updatedAt = 0L

        /** Fastest half second of this file, MB/s. */
        @Volatile
        var peak = 0.0
            private set

        /** Bytes of this file sent so far. */
        @Volatile
        var done = 0L
            private set

        private var startedAt = 0L

        /** Average of this file so far, MB/s. */
        val average: Double
            get() = if (startedAt == 0L) 0.0 else done * 1000.0 / maxOf(1, System.nanoTime() / 1_000_000 - startedAt) / 1_048_576

        @Synchronized
        fun begin() {
            startedAt = System.nanoTime() / 1_000_000
            peak = 0.0
            done = 0
            last = LongArray(0)
            lastAt = 0
        }

        /** The file is through: keeps one line about it. */
        @Synchronized
        fun finish(bytes: Long) {
            done = bytes
            val line = String.format(
                java.util.Locale.US, "%d MB · avg %.1f · peak %.1f MB/s · %d lane · %d KB",
                bytes / 1_048_576, average, maxOf(peak, average), active, chunkKb
            )
            synchronized(reports) {
                reports.add(0, line)
                while (reports.size > 5) reports.removeAt(reports.size - 1)
            }
            sink?.invoke(line)
        }

        /** False once nothing has been reported for two seconds. */
        val fresh: Boolean get() = System.nanoTime() / 1_000_000 - updatedAt < 2_000

        @Synchronized
        fun report(carried: AtomicLongArray, activeLanes: Int, chunkBytes: Int) {
            val now = System.nanoTime() / 1_000_000
            if (now - lastAt < 500) return
            val bytes = LongArray(carried.length()) { carried.get(it) }
            // a new file starts its counters again from zero
            if (bytes.size == last.size && now - lastAt < 3_000 && bytes.sum() >= last.sum()) {
                rates = DoubleArray(bytes.size) { (bytes[it] - last[it]) * 1000.0 / (now - lastAt) / 1_048_576 }
                updatedAt = now
                peak = maxOf(peak, rates.sum())
            }
            last = bytes
            done = bytes.sum()
            lastAt = now
            // the receiver is not told how many are in use, so it counts the busy ones
            val busiest = rates.maxOrNull() ?: 0.0
            active = if (activeLanes >= 0) activeLanes else rates.count { it > busiest * 0.1 }
            chunkKb = chunkBytes / 1024
        }
    }

    private val reports = ArrayList<String>()

    /** The last five big files, newest first. */
    fun recent(): List<String> = synchronized(reports) { ArrayList(reports) }

    /** Where each report also goes (the diagnostics log). */
    @Volatile
    var sink: ((String) -> Unit)? = null

    val out = Meter()
    val incoming = Meter()
}
