package wifip2p.ui.app.usb

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

/** What the USB port of this phone is doing, for the hint on the screen. */
enum class UsbState {
    /** Nothing is plugged into the USB port. */
    NONE,

    /** A cable is plugged in, but it is not a network yet: USB tethering has to be switched on (on either phone). */
    CABLE,

    /** The cable is a network: big files use it too. */
    NETWORK
}

object UsbCable {

    fun state(context: Context): UsbState {
        if (UsbNet.usbInterfaces(UsbNet.scan()).isNotEmpty()) {
            return UsbState.NETWORK
        }
        return if (isPlugged(context)) UsbState.CABLE else UsbState.NONE
    }

    /** A sticky broadcast: reading it needs no permission and no receiver. */
    private fun isPlugged(context: Context): Boolean {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return plugged and BatteryManager.BATTERY_PLUGGED_USB != 0
    }

    /** The system screen where USB tethering is switched on. */
    fun tetherSettings(): Intent = Intent("android.settings.TETHER_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
