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
    private var pulses: List<ObjectAnimator> = emptyList()

    private val permissionFlow = PermissionFlow(
        activity = this,
        onGranted = {
            refreshChecks()
            val role = pendingRole
            val search = pendingSearch
            pendingRole = null
            pendingSearch = false
            if (role != null) {
                SessionActivity.start(this, role, startSearch = search)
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
        binding.tvVersion.text = getString(R.string.app_version, appVersion())

        binding.btnShowQr.setOnClickListener { open(Role.HOST) }
        binding.btnScanQr.setOnClickListener { open(Role.JOIN) }
        binding.btnSearchPhones.setOnClickListener { open(Role.JOIN, search = true) }
        binding.btnHistory.setOnClickListener { startActivity(Intent(this, HistoryActivity::class.java)) }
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

    override fun onResume() {
        super.onResume()
        refreshChecks()
        startPulse()
    }

    override fun onPause() {
        stopPulse()
        super.onPause()
    }

    private fun open(role: Role, search: Boolean = false) {
        pendingRole = role
        pendingSearch = search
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

        val wifiOk = SystemChecks.isWifiEnabled(this)
        showCheck(binding.ivWifi, binding.tvWifi, wifiOk, R.string.check_wifi_ok, R.string.check_wifi_off)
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

    /** The installed build. Both phones must show the same version to connect. */
    @Suppress("DEPRECATION")
    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Exception) {
        "?"
    }

    private fun showCheck(icon: ImageView, label: TextView, ok: Boolean, okText: Int, badText: Int) {
        icon.setImageResource(if (ok) R.drawable.ic_check_circle else R.drawable.ic_warning)
        icon.setColorFilter(getColor(if (ok) R.color.status_ok else R.color.warn_accent))
        label.setText(if (ok) okText else badText)
    }
}
