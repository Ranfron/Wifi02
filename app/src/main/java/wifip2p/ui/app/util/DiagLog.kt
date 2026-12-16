package wifip2p.ui.app.util

import java.io.File
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A small text log for "why was it slow / why did it fail": connection events, errors, the speed of each transfer and a
 * crash, one line each with the time. It stays on the phone, is cut to the newest part when it grows ([maxBytes]) and is
 * shared by the person from Settings ("Share diagnostics"). Pure Kotlin (a file), so it is tested on the JVM.
 * Never throws: a log that cannot be written must not break a transfer.
 */
class DiagLog(
    private val file: File,
    private val maxBytes: Long = 192 * 1024,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private var size = -1L

    fun log(tag: String, message: String) {
        val line = one(tag, message)
        synchronized(lock) {
            try {
                file.parentFile?.mkdirs()
                if (size < 0) size = if (file.isFile) file.length() else 0
                val text = format.format(Date(clock())) + " " + line + "\n"
                file.appendText(text, Charsets.UTF_8)
                size += text.toByteArray(Charsets.UTF_8).size
                if (size > maxBytes) shrink()
            } catch (_: Exception) {
            }
        }
    }

    /** An uncaught exception, with the top of its stack. */
    fun crash(threadName: String, error: Throwable) {
        val writer = StringWriter()
        error.printStackTrace(PrintWriter(writer))
        val stack = writer.toString().lineSequence().take(40).joinToString(" | ")
        log("CRASH", "thread=$threadName $stack")
    }

    /** The newest [maxChars] of the log, starting at a line. */
    fun tail(maxChars: Int = 60_000): String {
        synchronized(lock) {
            return try {
                if (!file.isFile) return ""
                val text = file.readText(Charsets.UTF_8)
                if (text.length <= maxChars) text else text.substring(text.length - maxChars).substringAfter('\n')
            } catch (_: IOException) {
                ""
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            try {
                file.delete()
            } catch (_: Exception) {
            }
            size = 0
        }
    }

    private fun shrink() {
        val text = file.readText(Charsets.UTF_8)
        val keep = text.substring(text.length - (maxBytes / 2).toInt().coerceAtMost(text.length)).substringAfter('\n')
        file.writeText(keep, Charsets.UTF_8)
        size = keep.toByteArray(Charsets.UTF_8).size.toLong()
    }

    private fun one(tag: String, message: String): String =
        (tag.take(12).replace(' ', '_') + " " + message.replace('\n', ' ').replace('\r', ' ')).take(600)
}
