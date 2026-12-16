package wifip2p.ui.app.transfer

import java.io.IOException
import java.net.Socket
import java.util.Locale

/**
 * Performance knobs of the transfer engine.
 *
 * [socketBufferSize] = 0 keeps the kernel defaults on purpose: Linux auto-tunes TCP buffers, and
 * forcing SO_SNDBUF/SO_RCVBUF is capped by net.core.*mem_max (often only ~200 KB on Android),
 * which would actually make large transfers SLOWER than auto-tuning.
 */
data class Tuning(
    /** Size of one pipeline buffer. Big enough to keep syscalls rare, small enough for smooth progress. */
    val chunkSize: Int = 512 * 1024,
    /** Number of buffers circulating between the disk thread and the network thread. */
    val queueDepth: Int = 6,
    val socketBufferSize: Int = 0,
    val connectTimeoutMs: Int = 4_000,
    val handshakeTimeoutMs: Int = 10_000,
    /** A running transfer that moves no byte for this long is aborted. */
    val stallTimeoutMs: Int = 30_000,
    /** How long the sender waits for the receiver to confirm a file (receiver may still be flushing to disk). */
    val ackTimeoutMs: Long = 60_000,
    val progressIntervalMs: Long = 100,
    /** A second phone may only take over after the first one has been gone for this long. */
    val admissionIdleMs: Long = 10_000,
    /** After this many failed connection attempts the guest tells the user that the host cannot be reached. */
    val unreachableAfterAttempts: Int = 12,
    /** How often an idle side sends a heartbeat frame. */
    val heartbeatIntervalMs: Long = 3_000,
    /** A link without any frame from the other side for this long is considered dead. */
    val deadAfterMs: Long = 20_000,
    /** Reconnect delay: starts at [reconnectMinMs], doubles up to [reconnectMaxMs]. */
    val reconnectMinMs: Long = 400,
    val reconnectMaxMs: Long = 4_000,
    /** Most connections one file is spread over (the main one included). 1 switches striping off. */
    val maxLanes: Int = 4,
    /** A file (or its rest, when resumed) smaller than this goes over the main connection alone: lanes would cost more than they win. */
    val stripeMinBytes: Long = 16L * 1024 * 1024,
    /** How long the sender waits for one lane to connect before it goes on with the lanes it has. */
    val laneConnectTimeoutMs: Int = 2_500,
    /** How long the receiver waits for the lanes the sender announced. */
    val laneWaitMs: Long = 6_000,
    /** How many chunks the receiver may hold out of order, per file. */
    val stripeWindowChunks: Int = 16,
    /** After a lane broke, striping stays off for this long, so a bad lane cannot make every retry fail. */
    val laneCoolDownMs: Long = 120_000,
    /**
     * A file up to this size is sent without waiting for the receiver's answers ([Protocol.CAP_FAST_FILES]); bigger
     * files keep the careful way (resume, lanes). 0 switches the fast way off. Files above [stripeMinBytes] never
     * stripe anyway when this is not larger than it.
     */
    val fastFileMaxBytes: Long = 8L * 1024 * 1024,
    /** Most fast files sent but not yet confirmed. It bounds what a broken link makes the sender repeat. */
    val fastWindowFiles: Int = 64
)

class CancelledException(message: String = "Cancelled") : IOException(message)

class CancelToken {
    @Volatile
    var cancelled = false
        private set

    fun cancel() {
        cancelled = true
    }

    @Throws(CancelledException::class)
    fun throwIfCancelled() {
        if (cancelled) {
            throw CancelledException()
        }
    }
}

object SocketOptions {

    fun apply(socket: Socket, tuning: Tuning) {
        try {
            socket.tcpNoDelay = true // control frames must not wait for Nagle; bulk data is written in big blocks anyway
        } catch (_: Exception) {
        }
        try {
            socket.keepAlive = true
        } catch (_: Exception) {
        }
        if (tuning.socketBufferSize > 0) {
            try {
                socket.sendBufferSize = tuning.socketBufferSize
                socket.receiveBufferSize = tuning.socketBufferSize
            } catch (_: Exception) {
            }
        }
    }
}

/** Moving-window throughput meter. Not thread-safe: feed it from one thread. */
class SpeedMeter(
    private val windowMs: Long = 2_000,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private val times = ArrayDeque<Long>()
    private val totals = ArrayDeque<Long>()

    fun reset() {
        times.clear()
        totals.clear()
    }

    fun record(totalBytes: Long) {
        val now = clockMs()
        times.addLast(now)
        totals.addLast(totalBytes)
        while (times.size > 2 && now - times.first() > windowMs) {
            times.removeFirst()
            totals.removeFirst()
        }
    }

    fun bytesPerSecond(): Long {
        if (times.size < 2) {
            return 0
        }
        val elapsed = times.last() - times.first()
        if (elapsed <= 0) {
            return 0
        }
        return (totals.last() - totals.first()) * 1000 / elapsed
    }
}

object Formatters {

    fun size(bytes: Long): String {
        if (bytes < 0) {
            return "?"
        }
        if (bytes < 1024) {
            return "$bytes B"
        }
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble() / 1024
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        val pattern = when {
            value >= 100 -> "%.0f %s"
            value >= 10 -> "%.1f %s"
            else -> "%.2f %s"
        }
        return String.format(Locale.US, pattern, value, units[unit])
    }

    fun speed(bytesPerSecond: Long): String = size(bytesPerSecond) + "/s"

    fun duration(seconds: Long): String {
        if (seconds < 0) {
            return "--:--"
        }
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    /** Remaining seconds, or -1 when unknown. */
    fun etaSeconds(remainingBytes: Long, bytesPerSecond: Long): Long {
        if (bytesPerSecond <= 0 || remainingBytes < 0) {
            return -1
        }
        return (remainingBytes + bytesPerSecond - 1) / bytesPerSecond
    }
}

object FileNames {

    private const val MAX_LENGTH = 180

    /** The wire protocol carries at most 255 characters of name ([Protocol.MAX_NAME_CHARS]); stay below it. */
    private const val MAX_PATH_LENGTH = 250
    private const val MAX_DIR_PART = 60
    private const val MAX_DEPTH = 12
    private const val ILLEGAL = "<>:\"|?*\\/"

    /**
     * Makes a file name received from the network safe to store: no path components
     * (`../../x`), no control or reserved characters, bounded length, never empty.
     */
    fun sanitize(raw: String?): String {
        var name = (raw ?: "").trim()
        val cut = maxOf(name.lastIndexOf('/'), name.lastIndexOf('\\'))
        if (cut >= 0) {
            name = name.substring(cut + 1)
        }
        val builder = StringBuilder(name.length)
        var i = 0
        while (i < name.length) {
            val ch = name[i]
            i++
            when {
                // A complete surrogate pair is one character (an emoji): keep both halves together.
                Character.isHighSurrogate(ch) && i < name.length && Character.isLowSurrogate(name[i]) -> {
                    builder.append(ch).append(name[i])
                    i++
                }
                // Half of a pair on its own cannot be stored or shown.
                Character.isSurrogate(ch) -> builder.append('_')
                ch.code < 0x20 || ch.code == 0x7F || ILLEGAL.indexOf(ch) >= 0 -> builder.append('_')
                // Direction controls redraw a name: "invoice" + U+202E + "fdp.exe" reads "invoiceexe.pdf".
                isDirectionControl(ch) -> builder.append('_')
                // Other invisible characters (zero-width space, BOM, word joiner...) can hide where an extension
                // starts; they are dropped. ZWJ / ZWNJ stay: Hindi conjuncts and Persian need them.
                isInvisible(ch) -> Unit
                else -> builder.append(ch)
            }
        }
        name = builder.toString().trim().trimEnd('.', ' ')
        if (name.isEmpty()) {
            return "file"
        }
        if (name.length > MAX_LENGTH) {
            val dot = name.lastIndexOf('.')
            val extension = if (dot > 0 && name.length - dot <= 12) name.substring(dot) else ""
            var base = name.substring(0, MAX_LENGTH - extension.length)
            if (base.isNotEmpty() && Character.isHighSurrogate(base.last())) {
                base = base.dropLast(1)
            }
            name = base + extension
        }
        return name
    }

    /** Left-to-right / right-to-left marks, embeddings, overrides and isolates (they reorder what is shown). */
    private fun isDirectionControl(ch: Char): Boolean {
        val c = ch.code
        return c == 0x061C || c == 0x200E || c == 0x200F || c in 0x202A..0x202E || c in 0x2066..0x2069
    }

    /** Characters with no width (Unicode "format" characters, line / paragraph separators) except ZWJ and ZWNJ. */
    private fun isInvisible(ch: Char): Boolean {
        val c = ch.code
        if (c == 0x200C || c == 0x200D) {
            return false
        }
        return Character.getType(ch) == Character.FORMAT.toInt() ||
            c == 0x2028 || c == 0x2029 || c == 0x180E
    }

    /** True when [raw] holds characters [sanitize] had to change or drop to make the name safe to show. */
    fun looksSpoofed(raw: String?): Boolean {
        val text = raw ?: return false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            i++
            if (Character.isHighSurrogate(ch) && i < text.length && Character.isLowSurrogate(text[i])) {
                i++
                continue
            }
            if (Character.isSurrogate(ch) || isDirectionControl(ch) || isInvisible(ch)) {
                return true
            }
        }
        return false
    }

    /**
     * "photo.jpg" -> "photo (1).jpg" -> "photo (2).jpg" ... until [exists] says the name is free.
     * A relative path ("Trip/a.jpg") keeps its folders: only the file name part is numbered.
     */
    fun unique(name: String, exists: (String) -> Boolean): String {
        if (!exists(name)) {
            return name
        }
        val slash = name.lastIndexOf('/')
        val dir = if (slash >= 0) name.substring(0, slash + 1) else ""
        val leaf = name.substring(slash + 1)
        val dot = leaf.lastIndexOf('.')
        val base = if (dot > 0) leaf.substring(0, dot) else leaf
        val extension = if (dot > 0) leaf.substring(dot) else ""
        var counter = 1
        while (true) {
            val candidate = "$dir$base ($counter)$extension"
            if (!exists(candidate)) {
                return candidate
            }
            counter++
        }
    }

    /** The file name of a relative path: "Trip/day1/a.jpg" -> "a.jpg". */
    fun leafOf(path: String): String = path.substring(path.lastIndexOf('/') + 1)

    /** The folders of a relative path: "Trip/day1/a.jpg" -> "Trip/day1" (empty for a plain file name). */
    fun dirOf(path: String): String {
        val slash = path.lastIndexOf('/')
        return if (slash > 0) path.substring(0, slash) else ""
    }

    /**
     * Makes a RELATIVE PATH received from the network safe ("Trip/day1/a.jpg"): every part goes through
     * [sanitize], "." and ".." parts are dropped (so the path can never leave the receiving folder), the depth
     * and the total length are bounded. A phone with an older build only sends plain names, which pass
     * through unchanged. The result is never empty and never absolute.
     */
    fun sanitizePath(raw: String?): String {
        val parts = (raw ?: "").replace('\\', '/').split('/')
        val leaf = sanitize(parts.last())
        val dirs = ArrayList<String>()
        var used = leaf.length
        for (i in 0 until parts.size - 1) {
            val part = parts[i].trim()
            if (part.isEmpty() || part == "." || part == "..") {
                continue
            }
            val clean = clip(sanitize(part), MAX_DIR_PART)
            if (dirs.size >= MAX_DEPTH || used + clean.length + 1 > MAX_PATH_LENGTH) {
                break
            }
            dirs.add(clean)
            used += clean.length + 1
        }
        return if (dirs.isEmpty()) leaf else dirs.joinToString("/") + "/" + leaf
    }

    private fun clip(text: String, max: Int): String {
        if (text.length <= max) {
            return text
        }
        var cut = text.substring(0, max)
        if (cut.isNotEmpty() && Character.isHighSurrogate(cut.last())) {
            cut = cut.dropLast(1)
        }
        cut = cut.trimEnd('.', ' ')
        return if (cut.isEmpty()) "folder" else cut
    }

    fun extensionOf(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0 && dot < name.length - 1) name.substring(dot + 1).lowercase(Locale.ROOT) else ""
    }
}
