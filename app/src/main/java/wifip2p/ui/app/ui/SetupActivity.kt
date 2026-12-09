package wifip2p.ui.app.ui

import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.ImageViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import wifip2p.ui.app.R
import wifip2p.ui.app.databinding.ActivitySetupBinding
import wifip2p.ui.app.util.Permissions
import wifip2p.ui.app.util.SystemChecks

/**
 * Quick setup: the permissions the app needs before it can connect.
 *
 * Nearby devices (to find the other phone) and storage access are compulsory. Storage access decides
 * the transfer speed - without it Android saves every received file through a slow route - so the
 * screen says that plainly instead of leaving people wondering why the speed is low. Notifications
 * are optional. The screen closes by itself as soon as everything required is allowed.
 */
class SetupActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySetupBinding

    // The system dialog appears only twice. After that "Allow" has to lead to the app's settings page.
    private var askedNearby = false
    private var askedStorage = false
    private var askedNotifications = false

    private val nearbyLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        askedNearby = true
        refresh()
    }

    private val storageLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        askedStorage = true
        refresh()
    }

    private val notificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        askedNotifications = true
        refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The header is always dark blue, so the status bar icons are always light.
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        binding = ActivitySetupBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsets()

        // Android 11 and newer: a special settings page. Android 9 and 10: the normal storage permission.
        val allFilesPage = Build.VERSION.SDK_INT >= 30
        binding.tvStorageWhy.setText(if (allFilesPage) R.string.setup_storage_why else R.string.setup_storage_why_legacy)
        binding.cardStepNotify.show(Build.VERSION.SDK_INT >= 33)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnNearby.setOnClickListener { askNearby() }
        binding.btnStorage.setOnClickListener { askStorage() }
        binding.btnNotify.setOnClickListener {
            notificationLauncher.launch(Permissions.optional().toTypedArray())
        }
        binding.btnContinue.setOnClickListener { finishWithResult() }
    }

    override fun onResume() {
        super.onResume()
        // Also the way back from the "All files access" page of the system settings.
        refresh()
    }

    private fun askNearby() {
        if (isBlocked(Permissions.nearby(), askedNearby)) {
            SystemChecks.openAppSettings(this)
        } else {
            nearbyLauncher.launch(Permissions.nearby().toTypedArray())
        }
    }

    private fun askStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            SystemChecks.openStorageSettings(this)
        } else if (isBlocked(Permissions.legacyStorage(), askedStorage)) {
            SystemChecks.openAppSettings(this)
        } else {
            storageLauncher.launch(Permissions.legacyStorage().toTypedArray())
        }
    }

    /** True when the system will not show its dialog any more for one of these permissions. */
    private fun isBlocked(permissions: List<String>, asked: Boolean): Boolean {
        if (!asked) {
            return false
        }
        return permissions.any {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED &&
                !ActivityCompat.shouldShowRequestPermissionRationale(this, it)
        }
    }

    private fun refresh() {
        val nearby = Permissions.nearbyGranted(this)
        val storage = Permissions.storageGranted(this)
        val notifications = Permissions.notificationsGranted(this)
        val ready = nearby && storage

        bindStep(
            binding.cardStepNearby, binding.ivStepNearby, binding.tvNearbyState, binding.btnNearby,
            granted = nearby, required = true, idleIcon = R.drawable.ic_nearby
        )
        bindStep(
            binding.cardStepStorage, binding.ivStepStorage, binding.tvStorageState, binding.btnStorage,
            granted = storage, required = true, idleIcon = R.drawable.ic_storage
        )
        bindStep(
            binding.cardStepNotify, binding.ivStepNotify, binding.tvNotifyState, binding.btnNotify,
            granted = notifications, required = false, idleIcon = R.drawable.ic_notifications
        )

        binding.btnNearby.setText(
            if (isBlocked(Permissions.nearby(), askedNearby)) R.string.setup_open_app_settings else R.string.setup_allow
        )
        // The hint about the Android settings page is only useful while the switch is still off.
        binding.boxStorageHow.show(Build.VERSION.SDK_INT >= 30 && !storage)

        val done = (if (nearby) 1 else 0) + (if (storage) 1 else 0)
        binding.progressSetup.setProgressCompat(done * 50, true)
        binding.tvSetupProgress.text = getString(R.string.setup_progress, done, 2)
        binding.tvSetupSubtitle.setText(if (ready) R.string.setup_subtitle_done else R.string.setup_subtitle_todo)
        binding.btnContinue.isEnabled = ready
        binding.tvContinueHint.show(!ready)

        // Done: go back to where the user came from. Only the optional notification question may still
        // be open, and that is asked once - the screen waits for it so the answer is not skipped by accident.
        val notificationsPending = Build.VERSION.SDK_INT >= 33 && !notifications && !askedNotifications
        if (ready && !notificationsPending) {
            finishWithResult()
        }
    }

    private fun bindStep(
        card: MaterialCardView,
        icon: ImageView,
        state: TextView,
        button: MaterialButton,
        granted: Boolean,
        required: Boolean,
        idleIcon: Int
    ) {
        if (granted) {
            icon.setImageResource(R.drawable.ic_check)
            icon.setBackgroundResource(R.drawable.bg_step_ok)
            ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(getColor(R.color.status_ok)))
            state.setText(R.string.setup_allowed)
            state.setBackgroundResource(R.drawable.bg_state_ok)
            state.setTextColor(getColor(R.color.status_ok))
            card.setStrokeColor(getColor(R.color.card_stroke))
        } else {
            icon.setImageResource(idleIcon)
            icon.setBackgroundResource(R.drawable.bg_step_idle)
            ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(getColor(R.color.brand_primary)))
            state.setText(if (required) R.string.setup_required else R.string.setup_optional)
            state.setBackgroundResource(if (required) R.drawable.bg_state_required else R.drawable.bg_state_optional)
            state.setTextColor(getColor(if (required) R.color.warn_on_container else R.color.status_neutral))
            // The open required steps stand out with an amber outline.
            card.setStrokeColor(getColor(if (required) R.color.warn_stroke else R.color.card_stroke))
        }
        button.show(!granted)
    }

    private fun finishWithResult() {
        if (isFinishing) {
            return
        }
        setResult(RESULT_OK)
        finish()
    }

    /** The header reaches behind the status bar; the lists and the bottom button stay clear of the system bars. */
    private fun applyInsets() {
        val side = dp(16)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.setupHeader.setPadding(bars.left, bars.top, bars.right, 0)
            binding.stepsContainer.setPadding(bars.left + side, dp(16), bars.right + side, dp(16))
            binding.rowContinue.setPadding(bars.left + side, dp(14), bars.right + side, dp(16) + bars.bottom)
            insets
        }
    }
}
