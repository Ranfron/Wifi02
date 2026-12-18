package wifip2p.ui.app.transfer

import java.util.Locale

/**
 * Finds the fastest way to send over a link, while a file over 512 MB goes:
 * 1. try every pair of connections (2, 4, 1) and chunk size (128, 256, 512 KB) for 3 seconds, dropping a
 *    clearly slow one after 1.5 seconds;
 * 2. measure the two best once more and average, so that one lucky moment does not decide;
 * 3. keep watching: if the speed stays far below the winner's, start over.
 * Results are kept per phone while the app runs.
 */
class LaneTuner(private val count: Int, private val calibrate: Boolean) {

    /** Connections 0 until [active] are sending; the others rest. */
    @Volatile
    var active = count
        private set

    /** Most bytes to put into one chunk. */
    @Volatile
    var chunkLimit = Int.MAX_VALUE
        private set

    private class Memory {
        /** Bytes per millisecond of each pair in [PLAN]; 0 = not tested yet. */
        val rates = DoubleArray(PLAN.size)
        val confirmed = HashSet<Int>()

        /** Tests that were stopped early because they were clearly slow. */
        val early = HashSet<Int>()
        var logged = false
        var at = 0L
    }

    private val memory = synchronized(memories) {
        val now = System.nanoTime() / 1_000_000
        memories[link]?.takeIf { now - it.at < STALE_MS } ?: (recall(link) ?: Memory()).also { it.at = now; memories[link] = it }
    }
    private var test = -1
    private var using = -1
    private var startedAt = 0L
    private var markAt = 0L
    private var markBytes = 0L
    private var slow = 0

    init {
        next()
    }

    private fun persist() {
        saver?.invoke("tune:$link", encode(memory))
    }

    private fun tested() = PLAN.indices.filter { PLAN[it].first <= count && memory.rates[it] > 0 }

    private fun best(): Int = tested().maxByOrNull { memory.rates[it] } ?: -1

    private fun next() {
        if (off) {
            test = -1
            using = -1
            return
        }
        val untested = PLAN.indices.firstOrNull { PLAN[it].first <= count && memory.rates[it] == 0.0 }
        val again = tested().sortedByDescending { memory.rates[it] }.take(2).firstOrNull { it !in memory.confirmed }
        test = if (calibrate) untested ?: again ?: -1 else -1
        using = if (test >= 0) test else best()
        // all tests are through: write the ranking once, to the log
        if (test < 0 && calibrate && !memory.logged && tested().size == PLAN.count { it.first <= count }) {
            memory.logged = true
            ranking().forEach { sink?.invoke(it) }
        }
        startedAt = 0L
        markAt = 0L
        slow = 0
        if (using < 0) return
        val (lanes, kb) = PLAN[using]
        active = lanes
        chunkLimit = kb * 1024
        val pair = "$lanes lane · $kb KB"
        status = when {
            test < 0 -> String.format(Locale.US, "Best: %s · %.1f MB/s", pair, memory.rates[using] * 1000 / 1_048_576)
            test == untested -> "Test ${test + 1}/${PLAN.size}: $pair"
            else -> "Confirm: $pair"
        }
    }

    /** Call often while the file is still being read, with the total bytes sent so far. */
    fun sample(bytes: Long, nowMillis: Long = System.nanoTime() / 1_000_000) {
        if (!calibrate || using < 0) return
        if (startedAt == 0L) startedAt = nowMillis
        val elapsed = nowMillis - startedAt
        // the first moment is chunks of the previous setting still on their way
        if (markAt == 0L) {
            if (elapsed >= SETTLE_MS) {
                markAt = nowMillis
                markBytes = bytes
            }
            return
        }
        if (elapsed < EARLY_MS) return
        val rate = maxOf((bytes - markBytes).toDouble() / (nowMillis - markAt), 0.001)
        val top = best().let { if (it < 0) 0.0 else memory.rates[it] }
        val first = test >= 0 && memory.rates[test] == 0.0
        if (elapsed < TEST_MS && !(first && rate < top * 0.6)) return
        memory.at = nowMillis
        persist()
        if (test >= 0) {
            if (first) {
                memory.rates[test] = rate
                if (elapsed < TEST_MS) memory.early.add(test)
            } else {
                memory.rates[test] = (memory.rates[test] + rate) / 2
                memory.confirmed.add(test)
            }
            next()
            return
        }
        // watching the winner: three slow windows in a row mean the link has changed
        slow = if (rate < top * 0.7) slow + 1 else 0
        startedAt = 0L
        markAt = 0L
        if (slow >= 3) {
            memory.rates.fill(0.0)
            memory.confirmed.clear()
            memory.early.clear()
            memory.logged = false
            persist()
            next()
        }
    }

    companion object {
        private val PLAN = listOf(2, 4, 1).flatMap { lanes -> listOf(128, 256, 512).map { lanes to it } }
        private const val TEST_MS = 3_000L
        private const val EARLY_MS = 1_500L
        private const val SETTLE_MS = 500L
        private const val STALE_MS = 30 * 60_000L

        /** A resting connection still sends one chunk this often, so it is not taken for dead. */
        const val KEEP_ALIVE_MS = 4_000L
        const val BIG_FILE = 512L * 1024 * 1024

        private val memories = HashMap<String, Memory>()

        /** Keeps a text under a name, and gives it back after the app was closed. */
        @Volatile
        var saver: ((String, String) -> Unit)? = null

        @Volatile
        var loader: ((String) -> String?)? = null

        private const val REMEMBER_MS = 12 * 3_600_000L

        private fun encode(m: Memory) =
            m.rates.joinToString(",") + ";" + m.confirmed.joinToString(",") + ";" + System.currentTimeMillis()

        /** What was learned about this link earlier, if it is not older than half a day. */
        private fun recall(key: String): Memory? = runCatching {
            val parts = loader?.invoke("tune:$key")?.split(';') ?: return null
            val rates = parts[0].split(',').map { it.toDouble() }
            if (rates.size != PLAN.size || System.currentTimeMillis() - parts[2].toLong() > REMEMBER_MS) return null
            Memory().also { m ->
                rates.forEachIndexed { i, r -> m.rates[i] = r }
                parts[1].split(',').filter { it.isNotEmpty() }.forEach { m.confirmed.add(it.toInt()) }
                m.logged = true
            }
        }.getOrNull()

        /** Where the ranking also goes (the diagnostics log). */
        @Volatile
        var sink: ((String) -> Unit)? = null

        /** All nine settings of this phone's link, fastest first; what was not tested yet comes last. */
        fun ranking(): List<String> {
            val m = synchronized(memories) { memories[link] ?: recall(link)?.also { memories[link] = it } } ?: return emptyList()
            if (m.rates.none { it > 0 }) return emptyList()
            val fastest = m.rates.maxOrNull() ?: 1.0
            return PLAN.indices.sortedByDescending { m.rates[it] }.mapIndexed { n, i ->
                val (lanes, kb) = PLAN[i]
                val speed = m.rates[i] * 1000 / 1_048_576
                if (m.rates[i] <= 0) {
                    String.format(Locale.US, "-  %d lane \u00b7 %3d KB   not tested yet", lanes, kb)
                } else {
                    String.format(
                        Locale.US, "%d. %d lane \u00b7 %3d KB %5.1f MB/s %s%s%s",
                        n + 1, lanes, kb, speed, "\u2588".repeat(Math.round(m.rates[i] / fastest * 8).toInt()),
                        if (i in m.early) " (short)" else "", if (n == 0) " \u2605" else ""
                    )
                }
            }
        }

        @Volatile
        private var off = false

        /** A link dropped while tuning was at work: send the plain way until the app is restarted. */
        fun stumble() {
            if (status.isEmpty()) return
            off = true
            status = "Auto tuning off (link dropped)"
        }

        /** The phone being sent to; each one is learned on its own. */
        @Volatile
        var link = ""

        /** What is being tried, or what won; empty before the first big file. */
        @Volatile
        var status = ""
            private set
    }
}
