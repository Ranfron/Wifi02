package wifip2p.ui.app.storage

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.widget.Toast
import wifip2p.ui.app.R
import java.io.File

/** Installs a received app that came as several APKs (base.apk + split_*.apk in one folder). */
object SplitInstaller {

    /** False when [location] is not part of such a set, so the caller opens it the normal way. */
    fun install(context: Context, location: String, name: String): Boolean {
        if (!name.endsWith(".apk", ignoreCase = true)) return false
        val folder = pathOf(context, location)?.let { File(it).parentFile } ?: return false
        val apks = folder.listFiles { f -> f.name == "base.apk" || (f.name.startsWith("split_") && f.name.endsWith(".apk")) }
            ?.toList().orEmpty()
        if (apks.size < 2 || apks.none { it.name == "base.apk" }) return false
        val app = context.applicationContext
        Thread { commit(app, apks) }.start()
        return true
    }

    private fun pathOf(context: Context, location: String): String? {
        if (!location.startsWith("content:")) return location
        return try {
            context.contentResolver.query(Uri.parse(location), arrayOf("_data"), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun commit(context: Context, apks: List<File>) {
        val installer = context.packageManager.packageInstaller
        var id = -1
        try {
            id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
            installer.openSession(id).use { session ->
                for (apk in apks) {
                    session.openWrite(apk.name, 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out, 512 * 1024) }
                        session.fsync(out)
                    }
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val result = PendingIntent.getBroadcast(context, id, Intent(context, InstallReceiver::class.java), flags)
                session.commit(result.intentSender)
            }
        } catch (_: Exception) {
            if (id >= 0) runCatching { installer.abandonSession(id) }
            android.os.Handler(context.mainLooper).post {
                Toast.makeText(context, R.string.install_split_failed, Toast.LENGTH_LONG).show()
            }
        }
    }
}

/** Shows Android's own "Install?" screen and reports a failed install. */
class InstallReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> Unit
            else -> Toast.makeText(context, R.string.install_split_failed, Toast.LENGTH_LONG).show()
        }
    }
}
