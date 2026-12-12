package wifip2p.ui.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import wifip2p.ui.app.R
import wifip2p.ui.app.databinding.ActivitySettingsBinding
import wifip2p.ui.app.transferHub
import wifip2p.ui.app.util.Permissions
import wifip2p.ui.app.util.Settings
import wifip2p.ui.app.util.SystemChecks
import wifip2p.ui.app.wifi.WifiReader

/** Language, connection and storage choices. Changing the language recreates the screens in the new language. */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarPadding()
        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.rgLanguage.check(
            when (Settings.language(this)) {
                Settings.LANGUAGE_HINDI -> R.id.rbHindi
                Settings.LANGUAGE_HINGLISH -> R.id.rbHinglish
                else -> R.id.rbEnglish
            }
        )
        binding.rgLanguage.setOnCheckedChangeListener { _, id ->
            val tag = when (id) {
                R.id.rbHindi -> Settings.LANGUAGE_HINDI
                R.id.rbHinglish -> Settings.LANGUAGE_HINGLISH
                else -> Settings.LANGUAGE_ENGLISH
            }
            if (tag != Settings.language(this)) {
                Settings.setLanguage(this, tag)
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
            }
        }

        binding.cbFastMode.isChecked = Settings.fastMode(this)
        binding.cbFastMode.setOnCheckedChangeListener { _, checked ->
            if (checked != Settings.fastMode(this)) {
                Settings.setFastMode(this, checked)
                transferHub().setFastMode(checked)
            }
        }

        binding.cbTurbo.isChecked = Settings.turbo(this)
        binding.cbTurbo.setOnCheckedChangeListener { _, checked ->
            if (checked != Settings.turbo(this)) {
                Settings.setTurbo(this, checked)
            }
        }

        binding.btnFastAccess.setOnClickListener { SystemChecks.openStorageSettings(this) }
        binding.btnWifiInfo.setOnClickListener { showWifiInfo() }
        binding.tvVersion.text = getString(R.string.app_version, appVersion())
    }

    override fun onResume() {
        super.onResume()
        // Storage access is compulsory (it decides the speed); if it was switched off later, it can be allowed again here.
        val granted = Permissions.storageGranted(this)
        binding.tvFastAccess.text = getString(if (granted) R.string.fast_access_on else R.string.fast_access_off)
        binding.btnFastAccess.visibility = if (granted) View.GONE else View.VISIBLE
    }

    /** Reads the Wi-Fi now (every time) and shows it; the text can be copied, for example to share it. */
    private fun showWifiInfo() {
        val text = WifiInfoText.render(this, WifiReader.read(this))
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.wifi_info_title)
            .setMessage(text)
            .setPositiveButton(R.string.copy) { _, _ ->
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("WifiP2P Wi-Fi info", text))
                Toast.makeText(this, R.string.log_copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Exception) {
        "?"
    }
}
