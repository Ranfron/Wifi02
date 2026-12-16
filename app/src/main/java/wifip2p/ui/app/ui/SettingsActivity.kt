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

    /** The system folder picker; the answer is a "tree" Uri this app may keep using. */
    private val chooseFolder = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) {
            return@registerForActivityResult
        }
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            // prove that a file can be made (and removed) there before it is used for something real
            val parent = android.provider.DocumentsContract.buildDocumentUriUsingTree(
                uri, android.provider.DocumentsContract.getTreeDocumentId(uri)
            )
            val probe = android.provider.DocumentsContract.createDocument(contentResolver, parent, "application/octet-stream", ".wifip2p-check")
                ?: throw java.io.IOException("no file")
            android.provider.DocumentsContract.deleteDocument(contentResolver, probe)
            Settings.setSaveTree(this, uri.toString())
        } catch (_: Exception) {
            android.widget.Toast.makeText(this, R.string.msg_save_folder_bad, android.widget.Toast.LENGTH_LONG).show()
        }
        showSaveFolder()
    }

    private fun showSaveFolder() {
        val tree = Settings.saveTree(this)
        binding.tvSaveFolder.text = if (tree == null) {
            getString(R.string.save_folder_default)
        } else {
            // "primary:Download/Photos" -> "Download/Photos"
            val id = try {
                android.provider.DocumentsContract.getTreeDocumentId(android.net.Uri.parse(tree))
            } catch (_: Exception) {
                tree
            }
            id.substringAfter(':', id).ifEmpty { id }
        }
        binding.btnSaveFolderDefault.isEnabled = tree != null
    }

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

        binding.cbAutoCopyText.isChecked = Settings.autoCopyText(this)
        binding.cbAutoCopyText.setOnCheckedChangeListener { _, checked ->
            Settings.setAutoCopyText(this, checked)
        }

        // --- save folder
        showSaveFolder()
        binding.btnSaveFolder.setOnClickListener { chooseFolder.launch(null) }
        binding.btnSaveFolderDefault.setOnClickListener {
            Settings.setSaveTree(this, null)
            showSaveFolder()
        }

        // --- photos without their place
        binding.cbStripLocation.isChecked = Settings.stripLocation(this)
        binding.cbStripLocation.setOnCheckedChangeListener { _, checked -> Settings.setStripLocation(this, checked) }

        // --- diagnostics
        binding.btnShareDiag.setOnClickListener {
            val send = android.content.Intent(android.content.Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(android.content.Intent.EXTRA_SUBJECT, "WifiP2P diagnostics")
                .putExtra(android.content.Intent.EXTRA_TEXT, wifip2p.ui.app.util.Diag.report(this))
            startActivity(android.content.Intent.createChooser(send, getString(R.string.settings_diag_share)))
        }

        binding.cbRememberPhones.isChecked = Settings.rememberPhones(this)
        binding.cbRememberPhones.setOnCheckedChangeListener { _, checked ->
            Settings.setRememberPhones(this, checked)
        }
        binding.cbAutoJoin.isChecked = Settings.autoJoinNearby(this)
        binding.cbAutoJoin.setOnCheckedChangeListener { _, checked -> Settings.setAutoJoinNearby(this, checked) }
        binding.btnForgetPhones.setOnClickListener {
            wifip2p.ui.app.lan.PhoneBooks.of(this).forgetAll()
            android.widget.Toast.makeText(this, R.string.msg_phones_forgotten, android.widget.Toast.LENGTH_SHORT).show()
        }

        binding.cbSecureLan.isChecked = Settings.secureLan(this)
        binding.cbSecureLan.setOnCheckedChangeListener { _, checked ->
            Settings.setSecureLan(this, checked)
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
