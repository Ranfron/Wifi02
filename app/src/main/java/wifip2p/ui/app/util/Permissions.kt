package wifip2p.ui.app.util

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import wifip2p.ui.app.ui.SetupActivity

object Permissions {

    /** Without these Wi-Fi Direct cannot find or join the other phone. */
    fun nearby(): List<String> {
        val list = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= 31) {
                list.add(Manifest.permission.ACCESS_COARSE_LOCATION)
            }
        }
        return list
    }

    /** Android 9 and 10 save the received files through the classic storage permission. */
    fun legacyStorage(): List<String> {
        return if (Build.VERSION.SDK_INT <= 29) {
            listOf(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            emptyList()
        }
    }

    /** Nice to have: the progress notification of the foreground service. */
    fun optional(): List<String> {
        return if (Build.VERSION.SDK_INT >= 33) {
            listOf(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            emptyList()
        }
    }

    fun nearbyGranted(context: Context): Boolean = granted(context, nearby())

    /**
     * Storage access is compulsory because it decides the transfer speed: with it every file is written
     * straight into Downloads, without it Android pushes each byte through the much slower MediaStore.
     * Android 11 and newer need "All files access", Android 9 and 10 the classic storage permission.
     */
    fun storageGranted(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            granted(context, legacyStorage())
        }
    }

    /** Also true where there is nothing to ask (before Android 13). */
    fun notificationsGranted(context: Context): Boolean = granted(context, optional())

    /** Everything the app needs before it connects: nearby devices and storage access. */
    fun hasAll(context: Context): Boolean = nearbyGranted(context) && storageGranted(context)

    private fun granted(context: Context, permissions: List<String>): Boolean {
        return permissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }
}

object SystemChecks {

    /**
     * True when this phone has an address on a hotspot, Wi-Fi or cable network. A phone that runs the hotspot
     * has its Wi-Fi radio busy as the access point, so Android calls its Wi-Fi "off" although it works.
     */
    fun hasLocalNetwork(): Boolean = try {
        java.net.NetworkInterface.getNetworkInterfaces().toList().any { ni ->
            ni.isUp && !ni.isLoopback && LOCAL_NAMES.any { ni.name.startsWith(it) } &&
                ni.inetAddresses.toList().any { it is java.net.Inet4Address && it.isSiteLocalAddress }
        }
    } catch (_: Exception) {
        false
    }

    private val LOCAL_NAMES = listOf("wlan", "ap", "swlan", "softap", "eth", "rndis", "usb", "ncm")

    fun isWifiEnabled(context: Context): Boolean {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return false
        return try {
            wifi.isWifiEnabled
        } catch (_: SecurityException) {
            true
        }
    }

    /** Android 12L and older only report Wi-Fi Direct peers while Location is switched on. */
    fun isLocationRequiredButOff(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33) {
            return false
        }
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return !LocationManagerCompat.isLocationEnabled(manager)
    }

    fun openWifiSettings(context: Context) = openSettings(context, Intent(Settings.ACTION_WIFI_SETTINGS))

    fun openLocationSettings(context: Context) =
        openSettings(context, Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))

    fun openAppSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", context.packageName, null))
        openSettings(context, intent)
    }

    /**
     * Android 11 and newer: the page where "Allow access to manage all files" is switched on for this app.
     * Older Android: the app's own settings page.
     */
    fun openStorageSettings(context: Context) {
        if (Build.VERSION.SDK_INT < 30) {
            openAppSettings(context)
            return
        }
        val appPage = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            .setData(Uri.parse("package:${context.packageName}"))
        try {
            context.startActivity(appPage)
        } catch (_: Exception) {
            openSettings(context, Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    private fun openSettings(context: Context, intent: Intent) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            // no settings screen available on this device
        }
    }
}

/**
 * Makes sure everything required is allowed before the app goes on. When something is missing it opens
 * the quick setup screen (nearby devices and storage access); [onGranted] runs only when all of it is
 * allowed, otherwise [onDenied]. Must be created while the activity is being constructed (before STARTED).
 */
class PermissionFlow(
    private val activity: ComponentActivity,
    private val onGranted: () -> Unit,
    private val onDenied: () -> Unit
) {
    private var setupOpen = false

    private val launcher = activity.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        setupOpen = false
        if (Permissions.hasAll(activity)) {
            onGranted()
        } else {
            onDenied()
        }
    }

    fun ensure() {
        if (Permissions.hasAll(activity)) {
            onGranted()
        } else if (!setupOpen) {
            setupOpen = true
            launcher.launch(Intent(activity, SetupActivity::class.java))
        }
    }
}
