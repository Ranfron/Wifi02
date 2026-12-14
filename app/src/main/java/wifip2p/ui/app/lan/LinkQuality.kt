package wifip2p.ui.app.lan

import android.content.Context
import android.net.wifi.WifiManager

/** Reads the Wi-Fi connection this phone is a client of (a hotspot or a router). Null when there is none. */
object LinkQuality {

    @Suppress("DEPRECATION")
    fun read(context: Context): LinkInfo? = try {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val info = wifi.connectionInfo
        if (info == null || info.frequency <= 0) {
            null // not connected as a client (the phone that IS the hotspot has no such connection)
        } else {
            val speed = if (info.linkSpeed > 0) info.linkSpeed else 0
            LinkInfo(info.frequency, speed, info.rssi)
        }
    } catch (_: Exception) {
        null
    }
}
