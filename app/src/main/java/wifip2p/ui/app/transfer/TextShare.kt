package wifip2p.ui.app.transfer

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Text and links between two connected phones, with no new protocol: the text travels as a tiny `.txt` file that
 * goes through the normal engine (so it is resumable, counted and in the history like any file). The receiving phone
 * recognises it by its name and can put it on the clipboard by itself. Pure Kotlin, no Android classes.
 */
object TextShare {

    const val PREFIX = "WifiP2P-Text_"
    private const val EXTENSION = ".txt"

    /** The longest text that is sent as text (about 100 000 characters is far more than anyone types or pastes). */
    const val MAX_BYTES = 256 * 1024

    enum class Kind { TEXT, LINK }

    /** "WifiP2P-Text_20261214_034512.txt" - no characters that a file system dislikes. */
    fun fileName(nowMillis: Long): String =
        PREFIX + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMillis)) + EXTENSION

    /** True for a file that [fileName] made (checked on the last part of a path, so a folder cannot fake it). */
    fun isShared(name: String?): Boolean {
        val leaf = (name ?: return false).substringAfterLast('/')
        return leaf.startsWith(PREFIX) && leaf.endsWith(EXTENSION) && leaf.length > PREFIX.length + EXTENSION.length
    }

    /** The text as bytes, cut at a character boundary when it is longer than [MAX_BYTES]. Null for blank text. */
    fun encode(text: String?): ByteArray? {
        val clean = (text ?: return null).replace("\u0000", "")
        if (clean.isBlank()) {
            return null
        }
        val bytes = clean.toByteArray(Charsets.UTF_8)
        if (bytes.size <= MAX_BYTES) {
            return bytes
        }
        var end = MAX_BYTES
        // do not cut a multi-byte character in half: continuation bytes look like 10xxxxxx
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return bytes.copyOfRange(0, end)
    }

    /** Reads received bytes back as text (lenient: a broken byte becomes U+FFFD, never an exception). */
    fun decode(bytes: ByteArray, length: Int = bytes.size): String =
        String(bytes, 0, length.coerceIn(0, bytes.size), Charsets.UTF_8).replace("\u0000", "").trim('\uFEFF')

    /** A single web address on its own is a link; anything else is text. */
    fun kindOf(text: String): Kind {
        val one = text.trim()
        val lower = one.lowercase(Locale.ROOT)
        val web = lower.startsWith("http://") || lower.startsWith("https://")
        return if (web && one.length > 8 && one.none { it.isWhitespace() }) Kind.LINK else Kind.TEXT
    }

    /**
     * The start of a text for a list row that may show a few lines, like a message in a chat: non-empty lines (each
     * trimmed), at most [maxLines] of them and [maxChars] characters in all, cut with an ellipsis.
     */
    fun snippet(text: String, maxChars: Int = 240, maxLines: Int = 4): String {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) {
            return ""
        }
        val kept = lines.take(maxLines)
        var joined = kept.joinToString("\n")
        var cut = lines.size > maxLines
        if (joined.length > maxChars) {
            joined = joined.substring(0, maxChars - 1)
            if (joined.isNotEmpty() && Character.isHighSurrogate(joined.last())) {
                joined = joined.dropLast(1)
            }
            cut = true
        }
        return if (cut) joined.trimEnd() + "\u2026" else joined
    }

    /** The first non-empty line, shortened for a list row. */
    fun preview(text: String, maxChars: Int = 80): String {
        val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return ""
        if (line.length <= maxChars) {
            return line
        }
        var cut = line.substring(0, maxChars - 1)
        if (cut.isNotEmpty() && Character.isHighSurrogate(cut.last())) {
            cut = cut.dropLast(1)
        }
        return cut + "\u2026"
    }
}

/** The text as an in-memory "file" for the sender. It is never written to storage. */
class TextSendSource(text: String, nowMillis: Long) : SendSource {
    private val bytes: ByteArray = TextShare.encode(text) ?: ByteArray(0)
    override val name: String = TextShare.fileName(nowMillis)
    override val size: Long = bytes.size.toLong()
    override val mimeType: String = "text/plain"
    override val lastModified: Long = nowMillis
    override val key: String = "text-" + UUID.randomUUID().toString()

    /** What was really sent (after cutting a huge text). */
    val sentText: String = TextShare.decode(bytes)

    override fun open(): InputStream = ByteArrayInputStream(bytes)
}
