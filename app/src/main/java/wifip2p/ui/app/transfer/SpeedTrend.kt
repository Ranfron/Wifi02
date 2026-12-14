package wifip2p.ui.app.transfer

/**
 * The shape of the live speed: the last few seconds as a fixed number of samples (for the little graph on the
 * progress card), the peak, and an average that ignores the idle start. Pure Kotlin so it is unit-tested; it does
 * no work on the transfer threads - the screen feeds it the speed it already has, at most a few times a second.
 */
class SpeedTrend(
    private val capacity: Int = 48,
    /** Two samples closer than this are one sample (the card is refreshed far more often than the graph moves). */
    private val minGapMillis: Long = 250
) {
    init {
        require(capacity >= 2) { "capacity must be at least 2" }
    }

    private val ring = DoubleArray(capacity)
    private var count = 0
    private var next = 0
    private var lastAt = Long.MIN_VALUE
    private var sum = 0.0
    private var active = 0

    /** Highest speed seen since [reset], bytes per second. */
    var peak: Long = 0
        private set

    val size: Int get() = count

    /** Adds the speed at time [nowMillis]. Returns true when it was kept as a new sample. */
    fun push(bytesPerSecond: Long, nowMillis: Long): Boolean {
        if (bytesPerSecond < 0) {
            return false
        }
        if (lastAt != Long.MIN_VALUE && nowMillis - lastAt < minGapMillis) {
            // same instant: keep the newest value of the slot so the end of the line is current
            if (count > 0) {
                val last = (next - 1 + capacity) % capacity
                ring[last] = bytesPerSecond.toDouble()
                if (bytesPerSecond > peak) {
                    peak = bytesPerSecond
                }
            }
            return false
        }
        lastAt = nowMillis
        ring[next] = bytesPerSecond.toDouble()
        next = (next + 1) % capacity
        if (count < capacity) {
            count++
        }
        if (bytesPerSecond > peak) {
            peak = bytesPerSecond
        }
        if (bytesPerSecond > 0) {
            sum += bytesPerSecond
            active++
        }
        return true
    }

    /** The samples, oldest first. */
    fun samples(): DoubleArray {
        val out = DoubleArray(count)
        val start = if (count < capacity) 0 else next
        for (i in 0 until count) {
            out[i] = ring[(start + i) % capacity]
        }
        return out
    }

    /** Average over the moments something moved (zero-speed samples at the start do not drag it down). */
    fun averageActive(): Long = if (active == 0) 0 else (sum / active).toLong()

    fun reset() {
        count = 0
        next = 0
        lastAt = Long.MIN_VALUE
        sum = 0.0
        active = 0
        peak = 0
    }
}
