package wifip2p.ui.app.util

import android.content.Context
import android.os.Build
import java.io.File

/** The app's one [DiagLog] (`diag.log` in the app's private files). Safe to call before [init]: the line is dropped. */
object Diag {
    @Volatile
    private var log: DiagLog? = null

    fun init(context: Context) {
        if (log != null) return
        log = DiagLog(File(context.applicationContext.filesDir, "diag.log"))
    }

    fun log(tag: String, message: String) {
        log?.log(tag, message)
    }

    fun crash(threadName: String, error: Throwable) {
        log?.crash(threadName, error)
    }

    fun clear() {
        log?.clear()
    }

    /** What to share: who is asking (version, phone, Android, settings) and the newest part of the log. */
    fun report(context: Context): String {
        val version = try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            "${info.versionName}"
        } catch (_: Exception) {
            "?"
        }
        val header = buildString {
            append("WifiP2P ").append(version).append('\n')
            append("Phone: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(", Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("Turbo: ").append(Settings.turbo(context))
                .append(", encrypt same-network: ").append(Settings.secureLan(context))
                .append(", strip location: ").append(Settings.stripLocation(context))
                .append(", remember phones: ").append(Settings.rememberPhones(context)).append('\n')
            append("----\n")
        }
        return header + (log?.tail() ?: "")
    }
}
