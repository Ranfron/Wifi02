package wifip2p.ui.app.p2p

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi

/**
 * Joins the Wi-Fi Direct group of the phone that showed the QR code (SSID + passphrase from the code).
 *
 * First choice, only while this phone is on no Wi-Fi: join as a Wi-Fi Direct client, with no system
 * dialog. A phone that is on a Wi-Fi is left to the second way, because sharing the radio between two
 * channels costs speed. Second way (and fallback): join as an ordinary Wi-Fi network; Android asks
 * once, and the process is bound to that network. [leave] undoes either.
 */
@RequiresApi(29)
class WifiJoiner(context: Context, private val listener: Listener) {

    interface Listener {
        /** Connected to the group (callbacks arrive on the main thread). */
        fun onJoined()

        /** The user said no, the network was not found or nobody answered in time. */
        fun onJoinFailed()

        /** The connection was lost after it had been established. */
        fun onLost()
    }

    private val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var joined = false
    private val app = context.applicationContext
    private var p2p: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null

    /** Goes up on every [leave], so late callbacks of an old attempt are ignored. */
    private var attempt = 0

    fun join(ssid: String, passphrase: String) {
        leave()
        if (!ssid.startsWith("DIRECT-") || onWifi() || !joinDirect(ssid, passphrase)) {
            joinWithDialog(ssid, passphrase)
        }
    }

    @Suppress("DEPRECATION")
    private fun onWifi(): Boolean = connectivity?.allNetworks?.any {
        connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    } == true

    /** Returns false if Wi-Fi Direct cannot even be asked; otherwise the result arrives later. */
    @SuppressLint("MissingPermission")
    private fun joinDirect(ssid: String, passphrase: String): Boolean {
        val manager = app.getSystemService(WifiP2pManager::class.java) ?: return false
        val opened = manager.initialize(app, Looper.getMainLooper(), null) ?: return false
        p2p = manager
        channel = opened
        val mine = attempt
        val deadline = SystemClock.elapsedRealtime() + DIRECT_TIMEOUT_MS
        var misses = 0

        fun giveUp() {
            if (mine != attempt) return
            leave()
            joinWithDialog(ssid, passphrase)
        }

        fun watch() {
            if (mine != attempt) return
            manager.requestConnectionInfo(opened) { info ->
                if (mine != attempt) return@requestConnectionInfo
                val client = info != null && info.groupFormed && !info.isGroupOwner && info.groupOwnerAddress != null
                if (client) {
                    misses = 0
                    if (!joined) {
                        joined = true
                        listener.onJoined()
                    }
                } else if (joined && ++misses >= 3) {
                    joined = false
                    listener.onLost()
                    return@requestConnectionInfo
                } else if (!joined && SystemClock.elapsedRealtime() > deadline) {
                    giveUp()
                    return@requestConnectionInfo
                }
                main.postDelayed({ watch() }, if (joined) WATCH_MS else POLL_MS)
            }
        }

        fun connect(tries: Int) {
            if (mine != attempt) return
            try {
                val config = WifiP2pConfig.Builder()
                    .setNetworkName(ssid)
                    .setPassphrase(passphrase)
                    .enablePersistentMode(false)
                    .build()
                manager.connect(opened, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = watch()

                    override fun onFailure(reason: Int) {
                        if (tries < 3) main.postDelayed({ connect(tries + 1) }, RETRY_MS) else giveUp()
                    }
                })
            } catch (_: RuntimeException) {
                // missing permission or a name this phone's Android does not accept
                main.post { giveUp() }
            }
        }

        connect(1)
        return true
    }

    private fun joinWithDialog(ssid: String, passphrase: String) {
        val manager = connectivity
        if (manager == null) {
            listener.onJoinFailed()
            return
        }
        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(ssid)
            .setWpa2Passphrase(passphrase)
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                manager.bindProcessToNetwork(network)
                if (!joined) {
                    joined = true
                    listener.onJoined()
                }
            }

            override fun onUnavailable() {
                listener.onJoinFailed()
            }

            override fun onLost(network: Network) {
                if (joined) {
                    joined = false
                    listener.onLost()
                }
            }
        }
        callback = networkCallback
        try {
            manager.requestNetwork(request, networkCallback, main, JOIN_TIMEOUT_MS)
        } catch (_: RuntimeException) {
            callback = null
            listener.onJoinFailed()
        }
    }

    /** Disconnects from the group and gives the phone's normal Wi-Fi connection back. */
    fun leave() {
        attempt++
        main.removeCallbacksAndMessages(null)
        val direct = p2p
        val opened = channel
        p2p = null
        channel = null
        if (direct != null && opened != null) {
            try {
                direct.cancelConnect(opened, null)
                direct.removeGroup(opened, null)
                if (Build.VERSION.SDK_INT >= 27) opened.close()
            } catch (_: RuntimeException) {
            }
        }
        val manager = connectivity
        val networkCallback = callback
        callback = null
        joined = false
        if (manager == null || networkCallback == null) {
            return
        }
        try {
            manager.bindProcessToNetwork(null)
        } catch (_: Exception) {
        }
        try {
            manager.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val JOIN_TIMEOUT_MS = 45_000
        const val DIRECT_TIMEOUT_MS = 8_000L
        const val POLL_MS = 300L
        const val WATCH_MS = 2_000L
        const val RETRY_MS = 700L
    }
}
