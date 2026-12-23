package wifip2p.ui.app.ui

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import wifip2p.ui.app.R
import wifip2p.ui.app.databinding.ActivityMainBinding
import wifip2p.ui.app.transferHub
import wifip2p.ui.app.hub.Role
import wifip2p.ui.app.usb.UsbCable
import wifip2p.ui.app.usb.UsbMonitor
import wifip2p.ui.app.usb.UsbState
import wifip2p.ui.app.util.PermissionFlow
import wifip2p.ui.app.util.Permissions
import wifip2p.ui.app.util.SystemChecks

/**
 * Home screen. Both phones start here: one shows a QR code, the other scans it. Files can then be
 * sent in both directions. If a file was shared from another app, this screen tells the user that
 * it waits for a connection.
 *
 * Nearby devices and storage access are compulsory: until both are allowed the two big buttons are
 * locked and a card explains why (storage access decides the transfer speed). Tapping a locked button
 * opens the quick setup screen, and the chosen action goes on right after the setup is done.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var pendingRole: Role? = null
    private var pendingSearch = false
    private var pendingLan = false
    private var pendingUsb = false
    private var usbMonitor: UsbMonitor? = null
    private var pulses: List<ObjectAnimator> = emptyList()

    private val permissionFlow = PermissionFlow(
        activity = this,
        onGranted = {
            refreshChecks()
            val role = pendingRole
            val search = pendingSearch
            val lan = pendingLan
            val usb = pendingUsb
            pendingUsb = false
            pendingRole = null
            pendingSearch = false
            pendingLan = false
            if (role != null) {
                SessionActivity.start(this, role, startSearch = search, lan = lan, usb = usb)
            }
        },
        onDenied = {
            pendingRole = null
            refreshChecks()
        }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        // The header is always dark blue, so the status bar icons are always light.
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsets()

        binding.btnShowQr.setOnClickListener { open(Role.HOST) }
        binding.btnScanQr.setOnClickListener { open(Role.JOIN) }
        binding.btnSearchPhones.setOnClickListener { open(Role.JOIN, search = true) }
        binding.btnLanQr.setOnClickListener { open(Role.HOST, lan = true) }
        binding.btnUsbQr.setOnClickListener { open(Role.HOST, lan = true, usb = true) }
        binding.tvUsbStatus.setOnClickListener {
            try {
                startActivity(UsbCable.tetherSettings())
            } catch (_: Exception) {
                // no such screen on this phone: the text still says what to do
            }
        }
        binding.btnHistory.setOnClickListener { startActivity(Intent(this, HistoryActivity::class.java)) }
        val board = HomeDashboard(this) {
            val now = transferHub().state.value
            open(now.role, lan = now.lan)
        }
        dashboard = board
        binding.tvHeroTitle.apply {
            post {
                paint.shader = android.graphics.LinearGradient(0f, 0f, width.toFloat(), height.toFloat(),
                    0xFFFFFFFF.toInt(), 0xFF66E9FF.toInt(), android.graphics.Shader.TileMode.CLAMP)
                invalidate()
            }
        }
        val panel = binding.connectPanel
        panel.slot.addView(board.view)
        fun unfold(box: View, open: Boolean) {
            android.transition.TransitionManager.beginDelayedTransition(binding.root as android.view.ViewGroup)
            box.show(open)
        }
        panel.cardDirect.setOnClickListener {
            val opening = panel.boxDirect.visibility != View.VISIBLE
            unfold(panel.boxDirect, opening)
            // the card changes shape as it opens
            val corner = (if (opening) 36 else 24) * resources.displayMetrics.density
            android.animation.ValueAnimator.ofFloat(panel.cardDirect.radius, corner).apply {
                addUpdateListener { panel.cardDirect.radius = it.animatedValue as Float }
            }.start()
            if (!opening) panel.boxQr.show(false)
            panel.chevron.animate().rotation(if (opening) 180f else 0f)
        }
        listOf(panel.cardDirect, panel.tileBt, panel.tileQr, panel.cardHotspot, panel.cardUsb, panel.cardChats)
            .forEach { it.springPress() }
        panel.tileBt.show(android.os.Build.VERSION.SDK_INT >= 29)
        panel.tileBt.setOnClickListener { useBluetooth = true; open(Role.JOIN) }
        panel.tileQr.setOnClickListener { unfold(panel.boxQr, panel.boxQr.visibility != View.VISIBLE) }
        panel.btnQrShow.setOnClickListener { useBluetooth = false; open(Role.HOST) }
        panel.btnQrScan.setOnClickListener { useBluetooth = false; open(Role.JOIN) }
        panel.cardHotspot.setOnClickListener { useBluetooth = false; open(Role.HOST, lan = true) }
        panel.cardUsb.setOnClickListener { useBluetooth = false; open(Role.HOST, lan = true, usb = true) }
        panel.cardChats.setOnClickListener { startActivity(Intent(this, ChatListActivity::class.java)) }
        binding.btnHistory.visibility = android.view.View.GONE
        // replaced by the three buttons of the dashboard
        listOf(binding.btnShowQr, binding.btnScanQr, binding.btnSearchPhones, binding.btnLanQr, binding.btnUsbQr)
            .forEach { it.visibility = android.view.View.GONE }
        binding.btnSettings.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        binding.btnSetup.setOnClickListener { permissionFlow.ensure() }

        if (savedInstanceState == null) {
            // Unfinished transfers older than five days are removed when the app is opened, not in the background.
            transferHub().purgeExpired { result ->
                val removed = result.outgoing + result.incoming
                if (removed > 0) {
                    Toast.makeText(this, getString(R.string.msg_expired_removed, removed), Toast.LENGTH_LONG).show()
                }
            }
        }
        binding.btnClearShare.setOnClickListener { transferHub().clearPendingShare(); refreshChecks() }
        binding.btnWifiSettings.setOnClickListener { SystemChecks.openWifiSettings(this) }
        binding.btnLocationSettings.setOnClickListener { SystemChecks.openLocationSettings(this) }
    }

    private var dashboard: HomeDashboard? = null

    override fun onResume() {
        super.onResume()
        dashboard?.start()
        refreshChecks()
        // what the USB cable is doing, from the moment it is plugged in (no connection needed)
        usbMonitor = UsbMonitor(this) { renderUsb(it) }.also { it.start() }
    }

    override fun onPause() {
        dashboard?.stop()
        usbMonitor?.stop()
        usbMonitor = null
        stopPulse()
        super.onPause()
    }

    private fun renderUsb(state: UsbState) {
        val text = when (state) {
            UsbState.NONE -> null
            UsbState.CABLE -> getString(R.string.usb_help_cable)
            UsbState.HOST_PEER -> getString(R.string.usb_help_host_peer)
            UsbState.TETHER_ON -> getString(R.string.usb_help_tether_on)
            UsbState.NETWORK -> getString(R.string.usb_help_network)
        }
        binding.tvUsbStatus.text = text
        binding.tvUsbStatus.visibility = if (text == null) View.GONE else View.VISIBLE
        binding.tvUsbStatus.isClickable = state != UsbState.NONE && state != UsbState.NETWORK
    }

    fun open(role: Role, search: Boolean = false, lan: Boolean = false, usb: Boolean = false) {
        pendingRole = role
        pendingSearch = search
        pendingLan = lan
        pendingUsb = usb
        // Opens the quick setup screen first while something required is still missing.
        permissionFlow.ensure()
    }

    private fun refreshChecks() {
        val pending = transferHub().state.value.pendingShare
        binding.cardShare.show(pending > 0)
        binding.tvShareInfo.text = resources.getQuantityString(R.plurals.share_waiting, pending, pending)

        val nearbyOk = Permissions.nearbyGranted(this)
        val storageOk = Permissions.storageGranted(this)
        val ready = nearbyOk && storageOk

        // The setup gate explains what is missing and why; the big buttons stay locked until it is done.
        binding.cardSetup.show(!ready)
        binding.tvSetupMessage.setText(
            when {
                !nearbyOk && !storageOk -> R.string.gate_message_both
                !storageOk -> R.string.gate_message_storage
                else -> R.string.gate_message_nearby
            }
        )
        setLocked(binding.btnShowQr, binding.ivLockShow, !ready)
        setLocked(binding.btnScanQr, binding.ivLockScan, !ready)
        binding.btnSearchPhones.alpha = if (ready) 1f else 0.6f

        showCheck(
            binding.ivPermission, binding.tvPermission, nearbyOk,
            R.string.check_permission_ok, R.string.check_permission_missing
        )
        showCheck(
            binding.ivStorage, binding.tvFastAccess, storageOk,
            R.string.fast_access_on, R.string.fast_access_off
        )

        val wifiOn = SystemChecks.isWifiEnabled(this)
        // a phone that is the hotspot is fine too, even though Android says its Wi-Fi is off
        val hotspot = !wifiOn && SystemChecks.hasLocalNetwork()
        val wifiOk = wifiOn || hotspot
        showCheck(
            binding.ivWifi, binding.tvWifi, wifiOk,
            if (hotspot) R.string.check_hotspot_ok else R.string.check_wifi_ok, R.string.check_wifi_off
        )
        binding.btnWifiSettings.show(!wifiOk)

        // Only Android 12L and older need Location for Wi-Fi Direct discovery.
        val locationRelevant = Build.VERSION.SDK_INT < 33
        binding.rowLocation.show(locationRelevant)
        if (locationRelevant) {
            val locationOff = SystemChecks.isLocationRequiredButOff(this)
            showCheck(
                binding.ivLocation, binding.tvLocation, !locationOff,
                R.string.check_location_ok, R.string.check_location_off
            )
            binding.btnLocationSettings.show(locationOff)
        }
    }

    /** A locked tile looks dimmed and shows a lock; it still reacts to a tap (that opens the setup). */
    private fun setLocked(tile: View, lock: View, locked: Boolean) {
        tile.alpha = if (locked) 0.6f else 1f
        lock.show(locked)
    }

    /**
     * The header gradient reaches behind the status bar, the content starts below it. Once the header
     * has scrolled away the status bar gets its own solid band, otherwise its white icons would vanish
     * on the light page.
     */
    private fun applyInsets() {
        val side = dp(16)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.hero.setPadding(bars.left, bars.top, bars.right, 0)
            binding.content.setPadding(bars.left + side, dp(20), bars.right + side, dp(28) + bars.bottom)
            val params = binding.statusScrim.layoutParams
            if (params.height != bars.top) {
                params.height = bars.top
                binding.statusScrim.layoutParams = params
            }
            insets
        }
        val fadeDistance = dp(56).toFloat()
        binding.scroll.setOnScrollChangeListener(
            NestedScrollView.OnScrollChangeListener { _, _, scrollY, _, _ ->
                binding.statusScrim.alpha = (scrollY / fadeDistance).coerceIn(0f, 1f)
            }
        )
    }

    /** The rings around the phone in the header swell and fade out one after another, like a radio signal. */
    private fun startPulse() {
        if (pulses.isNotEmpty()) {
            return
        }
        if (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) {
            return
        }
        val rings = listOf(binding.ivPulse1, binding.ivPulse2, binding.ivPulse3)
        pulses = rings.mapIndexed { index, ring ->
            ObjectAnimator.ofPropertyValuesHolder(
                ring,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 0.3f, 1f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.3f, 1f),
                PropertyValuesHolder.ofFloat(View.ALPHA, 0.6f, 0f)
            ).apply {
                duration = 3600L
                startDelay = index * 1200L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                start()
            }
        }
    }

    /** Stops the rings (nobody sees them while the screen is not in front) and puts back the calm look of the layout. */
    private fun stopPulse() {
        pulses.forEach { it.cancel() }
        pulses = emptyList()
        restoreRing(binding.ivPulse1, 0.42f, 0.55f)
        restoreRing(binding.ivPulse2, 0.7f, 0.32f)
        restoreRing(binding.ivPulse3, 1f, 0.18f)
    }

    private fun restoreRing(ring: View, scale: Float, alpha: Float) {
        ring.scaleX = scale
        ring.scaleY = scale
        ring.alpha = alpha
    }

    private fun showCheck(icon: ImageView, label: TextView, ok: Boolean, okText: Int, badText: Int) {
        icon.setImageResource(if (ok) R.drawable.ic_check_circle else R.drawable.ic_warning)
        icon.setColorFilter(getColor(if (ok) R.color.status_ok else R.color.warn_accent))
        label.setText(if (ok) okText else badText)
    }
}
