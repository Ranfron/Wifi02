package wifip2p.ui.app.picker

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import wifip2p.ui.app.files.FileKind
import wifip2p.ui.app.hub.SendItem
import wifip2p.ui.app.storage.ApkSources
import wifip2p.ui.app.storage.ApkUri
import wifip2p.ui.app.transfer.FileNames
import java.io.File

/**
 * The installed apps that have a launcher icon (the manifest's `<queries>` entry makes them visible on
 * Android 11 and newer). Selecting one sends its APK; an app bundle sends its split APKs inside a folder.
 */
object AppCatalog {

    /** Blocking: call it from a worker thread. User apps first, then system apps, each sorted by name. */
    @Suppress("DEPRECATION")
    fun load(context: Context): List<PickItem> {
        val manager = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val seen = HashSet<String>()
        val apps = ArrayList<PickItem>()
        for (resolved in manager.queryIntentActivities(launcher, 0)) {
            val info = resolved.activityInfo?.applicationInfo ?: continue
            val packageName = info.packageName ?: continue
            if (!seen.add(packageName)) {
                continue
            }
            val files = ApkSources.filesOf(context, packageName)
            if (files.isEmpty()) {
                continue
            }
            val label = try {
                manager.getApplicationLabel(info).toString()
            } catch (_: Exception) {
                packageName
            }
            val packageInfo = try {
                manager.getPackageInfo(packageName, 0)
            } catch (_: Exception) {
                null
            }
            val version = packageInfo?.versionName
            val base = FileNames.sanitize(if (version.isNullOrBlank()) label else "${label}_$version")
            val parts = if (files.size == 1) {
                listOf(SendItem(ApkUri.build(packageName, 0), "$base.apk"))
            } else {
                // an app bundle: all of its APKs go into one folder named after the app
                files.mapIndexed { index, file: File -> SendItem(ApkUri.build(packageName, index), base + "/" + file.name) }
            }
            val updatedSystem = (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            val system = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 && !updatedSystem
            apps.add(
                PickItem(
                    id = "a:$packageName",
                    name = label,
                    size = files.sumOf { it.length() },
                    modifiedMillis = packageInfo?.lastUpdateTime ?: 0L,
                    kind = FileKind.APP,
                    thumbnail = null,
                    parts = parts,
                    detail = version,
                    packageName = packageName,
                    system = system
                )
            )
        }
        return apps.sortedWith(compareBy<PickItem> { it.system }.thenBy { it.name.lowercase() })
    }
}
