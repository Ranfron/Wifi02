package wifip2p.ui.app.transfer

import java.util.Locale

/**
 * Files that can run something when they are opened. The app never asks about them (a connected phone sends
 * whatever it likes, with no prompt): the transfer list only marks them with a small badge, so nobody installs an
 * app from a stranger by accident. Pure Kotlin, no Android classes.
 */
object RiskyFile {

    enum class Kind { APP, PROGRAM, SCRIPT }

    private val apps = setOf("apk", "xapk", "apks", "apkm", "aab")
    private val programs = setOf("exe", "msi", "scr", "com", "pif", "dll", "jar", "lnk", "appimage", "dmg", "pkg")
    private val scripts = setOf(
        "bat", "cmd", "ps1", "psm1", "vbs", "vbe", "js", "jse", "wsf", "wsh", "hta", "reg", "sh", "bash", "py", "cpl"
    )

    /**
     * What kind of runnable file [name] is, or null for an ordinary file. Only the last extension counts
     * ("photo.jpg.apk" is an app). Windows drops trailing dots and spaces when it saves a file, so "setup.exe. " is
     * treated as "setup.exe".
     */
    fun kindOf(name: String?): Kind? {
        val clean = (name ?: return null).trim().trimEnd('.', ' ')
        val dot = clean.lastIndexOf('.')
        if (dot < 0 || dot == clean.length - 1) {
            return null
        }
        val extension = clean.substring(dot + 1).lowercase(Locale.ROOT)
        return when (extension) {
            in apps -> Kind.APP
            in programs -> Kind.PROGRAM
            in scripts -> Kind.SCRIPT
            else -> null
        }
    }

    /** A name that tries to look like a document but is a program: "invoice.pdf.exe". */
    fun hasDoubleExtension(name: String?): Boolean {
        val clean = (name ?: return false).trim().trimEnd('.', ' ')
        if (kindOf(clean) == null) {
            return false
        }
        val withoutLast = clean.substring(0, clean.lastIndexOf('.'))
        val dot = withoutLast.lastIndexOf('.')
        if (dot <= 0 || dot == withoutLast.length - 1) {
            return false
        }
        val inner = withoutLast.substring(dot + 1).lowercase(Locale.ROOT)
        return inner in decoys
    }

    private val decoys = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "jpg", "jpeg", "png", "gif", "mp4", "mp3", "zip", "rar"
    )
}
