package wifip2p.ui.app.transfer

import java.util.Locale

/**
 * Picks, while a big file is going, the best of four ways to send over this link:
 * 1 connection with 256 or 512 KB chunks, 2 connections with 256 or 128 KB chunks.
 *
 * A link's speed wanders on its own, so a lone 3-second number proves little. Instead:
 * - every round gives each candidate a 2-second turn, in a different order each round;
 * - a turn is judged against the average of its own round, which cancels the wandering;
 * - after two rounds a clearly weak candidate is dropped, and a clear winner (8 percent ahead)
 *   ends the search; otherwise at most four rounds, then the best average wins;
 * - later the runner-up is put against the winner again and takes over only if it beats it twice;
 * - if the speed stays far below what the winner gave, everything starts over.
 * What was learned is kept per phone and link type, also after the app is closed.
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
        val rel = DoubleArray(PLAN.size)
        val n = IntArray(PLAN.size)
        val rate = DoubleArray(PLAN.size)
        val dropped = BooleanArray(PLAN.size)
        var winner = -1
        var rounds = 0
        var challenger = 0
        var holdRate = 0.0
        var at = 0L
    }

    private enum class Phase { SEARCH, HOLD, CHALLENGE }

    private val memory = synchronized(memories) {
        val now = System.nanoTime() / 1_000_000
        memories[link]?.takeIf { now - it.at < STALE_MS } ?: (recall(link) ?: Memory()).also { it.at = now; memories[link] = it }
    }
    private var phase = Phase.SEARCH
    private var using = -1
    private val queue = ArrayDeque<Int>()
    private val round = DoubleArray(PLAN.size)
    private var sliceAt = 0L
    private var markAt = 0L
    private var markBytes = 0L
    private var holdSince = 0L
    private var slow = 0
    private var step = 0
    private var challengeRate = 0.0
    private var runnerUp = -1

    init {
        if (off) {
            if (memory.winner >= 0 && usable(memory.winner)) apply(memory.winner)
            using = -1
        } else if (memory.winner >= 0 && usable(memory.winner)) {
            if (calibrate) startHold() else apply(memory.winner)
        } else if (calibrate) {
            startRound()
        }
    }

    private fun usable(i: Int) = PLAN[i].first <= count

    private fun score(i: Int) = if (memory.n[i] == 0) 0.0 else memory.rel[i] / memory.n[i]

    private fun live() = PLAN.indices.filter { usable(it) && !memory.dropped[it] }.sortedByDescending { score(it) }

    private fun apply(i: Int) {
        using = i
        active = minOf(PLAN[i].first, count)
        chunkLimit = PLAN[i].second * 1024
    }

    private fun resetSlice() {
        sliceAt = 0L
        markAt = 0L
    }

    private fun startRound() {
        phase = Phase.SEARCH
        val order = live().sorted()
        queue.clear()
        // a different order each round, so no setting always follows the same neighbour
        for (k in order.indices) queue.addLast(order[(k + memory.rounds) % order.size])
        round.fill(0.0)
        nextSlice()
    }

    private fun nextSlice() {
        if (queue.isEmpty()) {
            endRound()
            return
        }
        apply(queue.removeFirst())
        resetSlice()
        status = "Test ${memory.rounds + 1}/$MAX_ROUNDS: ${name(using)}"
    }

    private fun endRound() {
        val measured = PLAN.indices.filter { round[it] > 0 }
        if (measured.size >= 2) {
            val mean = measured.sumOf { round[it] } / measured.size
            for (i in measured) {
                memory.rel[i] += round[i] / mean
                memory.n[i]++
                memory.rate[i] += round[i]
            }
        }
        memory.rounds++
        if (memory.rounds >= 2) {
            val top = score(live().first())
            for (i in live()) if (memory.n[i] >= 2 && score(i) < 0.8 * top) memory.dropped[i] = true
        }
        val ranked = live()
        val clear = ranked.size == 1 || (memory.rounds >= 2 && score(ranked[0]) >= 1.08 * score(ranked[1]))
        if (clear || memory.rounds >= MAX_ROUNDS) {
            memory.winner = ranked[0]
            persist()
            ranking().forEach { sink?.invoke(it) }
            startHold()
        } else {
            startRound()
        }
    }

    private fun startHold() {
        phase = Phase.HOLD
        apply(memory.winner)
        holdSince = 0L
        slow = 0
        resetSlice()
        val i = memory.winner
        status = String.format(Locale.US, "Best: %s \u00b7 %.1f MB/s", name(i), if (memory.n[i] > 0) memory.rate[i] / memory.n[i] * 1000 / 1_048_576 else 0.0)
    }

    private fun restart() {
        memory.rel.fill(0.0)
        memory.n.fill(0)
        memory.rate.fill(0.0)
        memory.dropped.fill(false)
        memory.winner = -1
        memory.rounds = 0
        memory.holdRate = 0.0
        persist()
        startRound()
    }

    /** Call often while the file is still being read, with the total bytes sent so far. */
    fun sample(bytes: Long, nowMillis: Long = System.nanoTime() / 1_000_000) {
        if (!calibrate || off || using < 0) return
        if (sliceAt == 0L) sliceAt = nowMillis
        val elapsed = nowMillis - sliceAt
        // the first moment is chunks of the previous setting still on their way
        if (markAt == 0L) {
            if (elapsed >= SETTLE_MS) {
                markAt = nowMillis
                markBytes = bytes
            }
            return
        }
        val rate = (bytes - markBytes).toDouble() / maxOf(1L, nowMillis - markAt)
        val best = round.maxOrNull() ?: 0.0
        val hopeless = phase == Phase.SEARCH && elapsed >= EARLY_MS && best > 0 && rate < best * 0.5
        val window = if (phase == Phase.HOLD) HOLD_MS else SLICE_MS
        if (elapsed < window && !hopeless) return
        memory.at = nowMillis
        when (phase) {
            Phase.SEARCH -> {
                round[using] = maxOf(rate, 0.001)
                nextSlice()
            }
            Phase.CHALLENGE -> challenge(rate, nowMillis)
            Phase.HOLD -> hold(rate, nowMillis)
        }
    }

    private fun hold(rate: Double, now: Long) {
        resetSlice()
        if (holdSince == 0L) holdSince = now
        // three windows far below what the winner gave: the link has changed
        slow = if (memory.holdRate > 0 && rate < memory.holdRate * 0.7) slow + 1 else 0
        if (slow >= 3) {
            restart()
            return
        }
        if (slow == 0) memory.holdRate = if (memory.holdRate == 0.0) rate else memory.holdRate * 0.9 + rate * 0.1
        val second = live().firstOrNull { it != memory.winner }
        if (second != null && now - holdSince >= CHECK_MS && score(second) >= 0.85 * score(memory.winner)) {
            runnerUp = second
            phase = Phase.CHALLENGE
            step = 0
            apply(second)
            status = "Checking: ${name(second)}"
        }
    }

    private fun challenge(rate: Double, now: Long) {
        resetSlice()
        if (step == 0) {
            challengeRate = rate
            step = 1
            apply(memory.winner)
            return
        }
        // the runner-up must beat the winner clearly, twice in a row
        memory.challenger = if (challengeRate > rate * 1.08) memory.challenger + 1 else 0
        if (memory.challenger >= 2) {
            memory.winner = runnerUp
            memory.challenger = 0
            persist()
            ranking().forEach { sink?.invoke(it) }
        }
        startHold()
        holdSince = now
    }

    private fun persist() {
        saver?.invoke("tune2:$link", encode(memory))
    }

    companion object {
        private val PLAN = listOf(1 to 256, 1 to 512, 2 to 256, 2 to 128)
        private const val MAX_ROUNDS = 4
        private const val SLICE_MS = 2_000L
        private const val EARLY_MS = 1_200L
        private const val SETTLE_MS = 500L
        private const val HOLD_MS = 3_000L
        private const val CHECK_MS = 45_000L
        private const val STALE_MS = 30 * 60_000L
        private const val REMEMBER_MS = 12 * 3_600_000L

        /** A resting connection still sends one chunk this often, so it is not taken for dead. */
        const val KEEP_ALIVE_MS = 4_000L
        const val BIG_FILE = 512L * 1024 * 1024

        private val memories = HashMap<String, Memory>()

        @Volatile
        private var off = false

        /** The phone and link type being sent over; each one is learned on its own. */
        @Volatile
        var link = ""

        /** What is being tried, or what won; empty before the first big file. */
        @Volatile
        var status = ""
            private set

        /** Where the ranking also goes (the diagnostics log). */
        @Volatile
        var sink: ((String) -> Unit)? = null

        /** Keeps a text under a name, and gives it back after the app was closed. */
        @Volatile
        var saver: ((String, String) -> Unit)? = null

        @Volatile
        var loader: ((String) -> String?)? = null

        /** A link dropped while tuning was at work: send the plain way until the app is restarted. */
        fun stumble() {
            if (status.isEmpty()) return
            off = true
            status = "Testing paused (link dropped), keeping the best so far"
        }

        private fun name(i: Int) = "${PLAN[i].first} lane \u00b7 ${PLAN[i].second} KB"

        private fun encode(m: Memory) = PLAN.indices.joinToString(";") {
            "${m.rel[it]},${m.n[it]},${m.rate[it]},${if (m.dropped[it]) 1 else 0}"
        } + "|${m.winner}|${m.rounds}|${System.currentTimeMillis()}"

        /** What was learned about this link earlier, if it is not older than half a day. */
        private fun recall(key: String): Memory? = runCatching {
            val parts = loader?.invoke("tune2:$key")?.split('|') ?: return null
            if (System.currentTimeMillis() - parts[3].toLong() > REMEMBER_MS) return null
            val cells = parts[0].split(';')
            if (cells.size != PLAN.size) return null
            Memory().also { m ->
                cells.forEachIndexed { i, cell ->
                    val f = cell.split(',')
                    m.rel[i] = f[0].toDouble()
                    m.n[i] = f[1].toInt()
                    m.rate[i] = f[2].toDouble()
                    m.dropped[i] = f[3] == "1"
                }
                m.winner = parts[1].toInt()
                m.rounds = parts[2].toInt()
            }
        }.getOrNull()

        /** The four settings of this phone's link, best first, with how they compared. */
        fun ranking(): List<String> {
            val m = synchronized(memories) { memories[link] ?: recall(link)?.also { memories[link] = it } } ?: return emptyList()
            if (m.n.all { it == 0 }) return emptyList()
            val score = { i: Int -> if (m.n[i] == 0) 0.0 else m.rel[i] / m.n[i] }
            val order = PLAN.indices.sortedByDescending { score(it) }
            val top = score(order[0])
            return order.mapIndexed { place, i ->
                if (m.n[i] == 0) {
                    String.format(Locale.US, "-  %s   not tested yet", name(i))
                } else {
                    val share = score(i) / top
                    String.format(
                        Locale.US, "%d. %s  %5.1f MB/s  %3d%% %s%s%s",
                        place + 1, name(i), m.rate[i] / m.n[i] * 1000 / 1_048_576, Math.round(share * 100),
                        "\u2588".repeat(Math.round(share * 8).toInt()),
                        if (i == m.winner) " \u2605" else "", if (m.dropped[i]) " (dropped)" else ""
                    )
                }
            }
        }
    }
}
