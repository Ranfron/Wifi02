package wifip2p.ui.app.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper

object UsbCable {

    /** The USB_STATE broadcast is sticky and protected; the constant is hidden in the SDK, the string is the real one. */
    const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"

    fun state(context: Context): UsbState = UsbStatus.decide(signals(context))

    fun signals(context: Context): UsbSignals {
        var connected = false
        var tether = false
        try {
            val usb = context.registerReceiver(null, IntentFilter(ACTION_USB_STATE))
            if (usb != null) {
                connected = usb.getBooleanExtra("connected", false)
                tether = usb.getBooleanExtra("rndis", false) || usb.getBooleanExtra("ncm", false)
            }
        } catch (_: Exception) {
        }
        val hostDevices = try {
            context.getSystemService(UsbManager::class.java)?.deviceList?.size ?: 0
        } catch (_: Exception) {
            0
        }
        return UsbSignals(
            usbConnected = connected,
            tetherFunction = tether,
            hostDevices = hostDevices,
            pluggedUsb = isPlugged(context),
            interfaces = wifip2p.ui.app.lan.LanNetwork.scan(context)
        )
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

/**
 * Tells a screen what the USB port is doing, as it changes: plug, unplug, tethering switched on, another phone
 * attached, an address appearing on the cable. The address has no broadcast of its own, so it is also looked at every
 * two seconds while the screen is open.
 */
class UsbMonitor(private val context: Context, private val onState: (UsbState) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var last: UsbState? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            refresh()
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            if (!running) return
            refresh()
            handler.postDelayed(this, POLL_MS)
        }
    }

    fun start() {
        if (running) return
        running = true
        val filter = IntentFilter().apply {
            addAction(UsbCable.ACTION_USB_STATE)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
        } catch (_: Exception) {
            // the periodic look below still works
        }
        handler.post(poll)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(poll)
        try {
            context.unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
        last = null
    }

    private fun refresh() {
        val now = try {
            UsbCable.state(context)
        } catch (_: Exception) {
            UsbState.NONE
        }
        if (now != last) {
            last = now
            onState(now)
        }
    }

    private companion object {
        const val POLL_MS = 2_000L
    }
}
