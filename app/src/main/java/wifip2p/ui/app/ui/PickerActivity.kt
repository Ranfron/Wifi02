package wifip2p.ui.app.ui

import android.Manifest
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import wifip2p.ui.app.R
import wifip2p.ui.app.databinding.ActivityPickerBinding
import wifip2p.ui.app.files.DateBucket
import wifip2p.ui.app.picker.MediaCatalog
import wifip2p.ui.app.picker.PickCategory
import wifip2p.ui.app.picker.PickItem
import wifip2p.ui.app.storage.UriSendSource
import wifip2p.ui.app.transfer.Formatters
import wifip2p.ui.app.util.Permissions
import java.util.concurrent.Executors

/**
 * "What do you want to send?": recent files, photos, videos, music, documents, installed apps, APK files and
 * archives in tabs, a whole folder, or the system file browser. Several things from several tabs can be
 * selected. The result goes back to the session screen (see the EXTRA_ constants).
 */
class PickerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPickerBinding
    private lateinit var adapter: PickAdapter
    private lateinit var layoutManager: GridLayoutManager

    private val selected = LinkedHashMap<String, PickItem>()
    private var category = PickCategory.RECENT
    private var loaded: List<PickItem> = emptyList()
    private var shown: List<PickItem> = emptyList()
    private var loading = false
    private var loadId = 0
    private var failed = false
    private var askedPermission = false
    private val loader = Executors.newSingleThreadExecutor()

    private val mediaPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { load() }

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            finishWithFolder(uri)
        }
    }

    private val browser = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            finishWithUris(uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarPadding()
        binding.toolbar.setNavigationOnClickListener { finish() }

        adapter = PickAdapter(
            isSelected = { item -> selected.containsKey(item.id) },
            onToggle = { item -> toggle(item) }
        )
        layoutManager = GridLayoutManager(this, 1)
        layoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int =
                if (adapter.isHeader(position)) layoutManager.spanCount else 1
        }
        binding.rvItems.layoutManager = layoutManager
        binding.rvItems.adapter = adapter

        val tabs = listOf(
            binding.chipRecent to PickCategory.RECENT,
            binding.chipPhotos to PickCategory.PHOTOS,
            binding.chipVideos to PickCategory.VIDEOS,
            binding.chipAudio to PickCategory.AUDIO,
            binding.chipDocs to PickCategory.DOCUMENTS,
            binding.chipApps to PickCategory.APPS,
            binding.chipApks to PickCategory.APKS,
            binding.chipArchives to PickCategory.ARCHIVES
        )
        for ((chip, tab) in tabs) {
            chip.setOnClickListener { openTab(tab) }
        }
        binding.btnFolder.setOnClickListener { folderPicker.launch(null) }
        binding.btnBrowse.setOnClickListener { browser.launch(arrayOf("*/*")) }
        binding.btnSelectAll.setOnClickListener { selectAllShown() }
        binding.btnSend.setOnClickListener { finishWithSelection() }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                render()
            }
        })
        binding.etSearch.setOnEditorActionListener { view, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.hideSoftInputFromWindow(view.windowToken, 0)
                view.clearFocus()
                true
            } else {
                false
            }
        }

        updateBottomBar()
        load()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayout(adapter.grid)
    }

    override fun onDestroy() {
        loader.shutdownNow()
        super.onDestroy()
    }

    // =============================================================================================
    // Loading
    // =============================================================================================

    private fun openTab(tab: PickCategory) {
        if (tab == category && !failed) {
            return
        }
        category = tab
        binding.etSearch.setText("")
        load()
    }

    private fun load() {
        val id = ++loadId
        val tab = category
        loading = true
        failed = false
        loaded = emptyList()
        render()
        loader.execute {
            val result = runCatching { MediaCatalog.load(applicationContext, tab) }
            runOnUiThread {
                if (id == loadId && !isFinishing) {
                    onLoaded(result)
                }
            }
        }
    }

    private fun onLoaded(result: Result<List<PickItem>>) {
        loading = false
        val list = result.getOrNull()
        failed = list == null
        loaded = list ?: emptyList()
        if ((failed || loaded.isEmpty()) && category != PickCategory.APPS && askForMediaPermission()) {
            return
        }
        render()
    }

    /**
     * Normally "All files access" (asked in the quick setup) is enough. When it was switched off in the system
     * settings, Android 13+ needs the media permissions and older versions the classic read permission.
     */
    private fun askForMediaPermission(): Boolean {
        if (askedPermission || Permissions.storageGranted(this)) {
            return false
        }
        val wanted = if (Build.VERSION.SDK_INT >= 33) {
            listOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO
            )
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = wanted.filter {
            ContextCompat.checkSelfPermission(this, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            return false
        }
        askedPermission = true
        mediaPermissions.launch(missing.toTypedArray())
        return true
    }

    // =============================================================================================
    // Showing the list
    // =============================================================================================

    private fun render() {
        val query = binding.etSearch.text?.toString()?.trim().orEmpty()
        val list = if (query.isEmpty()) loaded else loaded.filter { it.name.contains(query, ignoreCase = true) }
        shown = list
        val photos = category == PickCategory.PHOTOS || category == PickCategory.VIDEOS
        applyLayout(photos)
        adapter.submit(buildRows(list), photos)
        binding.progress.show(loading)
        binding.tvEmpty.show(!loading && list.isEmpty())
        binding.tvEmpty.setText(if (failed) R.string.pick_no_access else R.string.pick_empty)
        updateBottomBar()
    }

    private fun applyLayout(photos: Boolean) {
        val columns = maxOf(3, resources.configuration.screenWidthDp / 120)
        layoutManager.spanCount = if (photos) columns else 1
    }

    /** Section headers: by date, or "installed" / "system" for apps. */
    private fun buildRows(list: List<PickItem>): List<PickRow> {
        val rows = ArrayList<PickRow>(list.size + 8)
        val now = System.currentTimeMillis()
        var last: Any? = null
        for (item in list) {
            val section: Any = if (category == PickCategory.APPS) item.system else DateBucket.of(item.modifiedMillis, now)
            if (section != last) {
                last = section
                rows.add(PickRow.Header(headerText(section)))
            }
            rows.add(PickRow.Entry(item))
        }
        return rows
    }

    private fun headerText(section: Any): String = getString(
        when (section) {
            true -> R.string.pick_system_apps
            false -> R.string.pick_user_apps
            DateBucket.TODAY -> R.string.pick_today
            DateBucket.YESTERDAY -> R.string.pick_yesterday
            DateBucket.THIS_WEEK -> R.string.pick_this_week
            DateBucket.THIS_MONTH -> R.string.pick_this_month
            else -> R.string.pick_earlier
        }
    )

    // =============================================================================================
    // Selection
    // =============================================================================================

    private fun toggle(item: PickItem) {
        if (selected.remove(item.id) == null) {
            if (selected.size >= MAX_SELECTION) {
                Toast.makeText(this, getString(R.string.pick_limit, MAX_SELECTION), Toast.LENGTH_SHORT).show()
                return
            }
            selected[item.id] = item
        }
        updateBottomBar()
    }

    private fun selectAllShown() {
        val everything = shown.isNotEmpty() && shown.all { selected.containsKey(it.id) }
        if (everything) {
            shown.forEach { selected.remove(it.id) }
        } else {
            for (item in shown) {
                if (selected.size >= MAX_SELECTION) {
                    Toast.makeText(this, getString(R.string.pick_limit, MAX_SELECTION), Toast.LENGTH_SHORT).show()
                    break
                }
                selected[item.id] = item
            }
        }
        adapter.refreshSelection()
        updateBottomBar()
    }

    private fun updateBottomBar() {
        val count = selected.size
        binding.tvSelection.text = if (count == 0) {
            getString(R.string.pick_none_selected)
        } else {
            getString(R.string.pick_selected, count, Formatters.size(selected.values.sumOf { it.size }))
        }
        binding.btnSend.isEnabled = count > 0
        val everything = shown.isNotEmpty() && shown.all { selected.containsKey(it.id) }
        binding.btnSelectAll.setText(if (everything) R.string.pick_clear_all else R.string.pick_select_all)
        binding.btnSelectAll.isEnabled = shown.isNotEmpty()
    }

    // =============================================================================================
    // Result
    // =============================================================================================

    private fun finishWithSelection() {
        val uris = ArrayList<String>()
        val names = ArrayList<String>()
        for (item in selected.values) {
            for (part in item.parts) {
                uris.add(part.uri.toString())
                names.add(part.name ?: "")
            }
        }
        if (uris.isEmpty()) {
            return
        }
        setResult(
            RESULT_OK,
            Intent().putStringArrayListExtra(EXTRA_URIS, uris).putStringArrayListExtra(EXTRA_NAMES, names)
        )
        finish()
    }

    private fun finishWithUris(uris: List<Uri>) {
        val list = ArrayList<String>(uris.map { it.toString() })
        val names = ArrayList<String>(uris.map { "" })
        setResult(RESULT_OK, Intent().putStringArrayListExtra(EXTRA_URIS, list).putStringArrayListExtra(EXTRA_NAMES, names))
        finish()
    }

    private fun finishWithFolder(tree: Uri) {
        // keep the right to read the folder, so an interrupted transfer can be resumed later
        UriSendSource.takePersistable(this, tree)
        setResult(RESULT_OK, Intent().putExtra(EXTRA_TREE, tree.toString()))
        finish()
    }

    companion object {
        /** Result: the Uris to send (strings) and, parallel to them, the path the receiver should use ("" = own name). */
        const val EXTRA_URIS = "uris"
        const val EXTRA_NAMES = "names"

        /** Result: a folder (tree Uri) to send with everything inside it. */
        const val EXTRA_TREE = "tree"

        private const val MAX_SELECTION = 2_000
    }
}
