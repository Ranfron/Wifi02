package wifip2p.ui.app.ui

import wifip2p.ui.app.band.Band

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import wifip2p.ui.app.R
import wifip2p.ui.app.databinding.ActivitySessionBinding
import wifip2p.ui.app.databinding.LayoutDropCardBinding
import wifip2p.ui.app.databinding.LayoutTransferCardBinding
import wifip2p.ui.app.files.FileKind
import wifip2p.ui.app.hub.ActiveTransfer
import wifip2p.ui.app.hub.Direction
import wifip2p.ui.app.hub.HubState
import wifip2p.ui.app.hub.JoinMethod
import wifip2p.ui.app.hub.Phase
import wifip2p.ui.app.hub.Role
import wifip2p.ui.app.hub.SendItem
import wifip2p.ui.app.hub.TransferHub
import wifip2p.ui.app.hub.TransferItem
import wifip2p.ui.app.hub.transferring
import wifip2p.ui.app.lan.LinkAdvice
import wifip2p.ui.app.usb.UsbCable
import wifip2p.ui.app.usb.UsbState
import wifip2p.ui.app.p2p.P2pPeer
import wifip2p.ui.app.qr.QrBitmap
import wifip2p.ui.app.storage.FileOpener
import androidx.appcompat.widget.AppCompatEditText
import wifip2p.ui.app.transfer.TextShare
import wifip2p.ui.app.transfer.FileNames
import wifip2p.ui.app.transfer.FileState
import wifip2p.ui.app.transfer.Formatters
import wifip2p.ui.app.transferHub
import wifip2p.ui.app.util.PermissionFlow
import wifip2p.ui.app.util.SystemChecks
import kotlinx.coroutines.launch

/**
 * One screen for both roles. HOST shows the QR code; JOIN scans it (or searches). Once the two
 * phones are connected the screen is the same for both: pick files to send, see both directions
 * live, open received files. The state lives in [TransferHub], so rotation never disturbs a transfer.
 */
class SessionActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySessionBinding
    private lateinit var permissionFlow: PermissionFlow
    private lateinit var cardOut: LayoutTransferCardBinding
    private lateinit var cardIn: LayoutTransferCardBinding
    private lateinit var cardDrop: LayoutDropCardBinding

    // "just received" card
    private var lastDropId = -1L
    private var dropShownAt = 0L
    private var dropBurst = 0
    private var dropItem: TransferItem? = null
    private val hideDrop = Runnable { cardDrop.root.show(false); dropBurst = 0 }

    private val hub: TransferHub
        get() = transferHub()

    private var role: Role = Role.NONE
    private var sessionStarted = false
    private var lastMessageId = 0L
    private var lastBannerKey: Any? = null
    private var lastQrPayload: String? = null
    private var lastScrolledItem = -1L

    private val peerAdapter = PeerAdapter { peer ->
        if (peer.address.startsWith(NEARBY_PREFIX)) {
            hub.joinNearby(peer.address.removePrefix(NEARBY_PREFIX)) // a remembered phone on this network: no QR code
        } else {
            hub.connectTo(peer)
        }
    }
    private val transferAdapter = TransferAdapter { item -> open(item) }
    private val unfinishedAdapter = RecordAdapter(
        onPrimary = { row -> onUnfinishedAction(row, primary = true) },
        onSecondary = { row -> onUnfinishedAction(row, primary = false) }
    )
    /** Not connected: the files are shown instead of the connection area. Set by the user, and when a phone connects. */
    private var filesTab = false
    private var wasConnected = false
    private var switchingTab = false
    private var lastSendReady = false
    private var lastReceiveReady = false
    private var lastActive = false
    private var unfinishedOpen = false
    private var unfinishedMore = 0

    /** "What do you want to send?" - files from several tabs, or a whole folder. */
    private val sendPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            val tree = data.getStringExtra(PickerActivity.EXTRA_TREE)
            if (tree != null) {
                hub.enqueueFolder(Uri.parse(tree))
            } else {
                val uris = data.getStringArrayListExtra(PickerActivity.EXTRA_URIS).orEmpty()
                val names = data.getStringArrayListExtra(PickerActivity.EXTRA_NAMES).orEmpty()
                hub.enqueueItems(
                    uris.mapIndexed { index, uri -> SendItem(Uri.parse(uri), names.getOrNull(index)?.ifEmpty { null }) }
                )
            }
        }
    }

    private val scanner = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val payload = result.data?.getStringExtra(ScanActivity.EXTRA_PAYLOAD)
        if (result.resultCode == RESULT_OK && payload != null) {
            hub.joinWithQr(payload)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivitySessionBinding.inflate(layoutInflater)
        setContentView(binding.root)
        cardOut = LayoutTransferCardBinding.bind(binding.cardOut.root)
        cardIn = LayoutTransferCardBinding.bind(binding.cardIn.root)
        cardDrop = LayoutDropCardBinding.bind(binding.cardDrop.root)
        cardDrop.root.setOnClickListener { dropItem?.let { open(it) } }

        // Opened from the Share sheet there is no role: the sending phone joins the other one.
        val sharing = intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE
        wantedPhone = intent.getStringExtra("android.intent.extra.shortcut.ID")
        role = intent.getStringExtra(EXTRA_ROLE)
            ?.let { runCatching { Role.valueOf(it) }.getOrNull() }
            ?.takeIf { it != Role.NONE }
            ?: if (sharing) Role.JOIN else Role.NONE
        if (role == Role.NONE) {
            finish()
            return
        }

        binding.root.applySystemBarPadding()
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.toolbar.menu.add(R.string.chat_title).setOnMenuItemClickListener {
            startActivity(Intent(this, ChatActivity::class.java))
            true
        }
        binding.toolbar.menu.add(R.string.send_again).setOnMenuItemClickListener {
            hub.sendAgain()
            true
        }
        binding.toolbar.menu.add(R.string.battery_settings).setOnMenuItemClickListener {
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            true
        }
        binding.toolbar.menu.add(R.string.rejoin_paired)
            .setShowAsActionFlags(android.view.MenuItem.SHOW_AS_ACTION_IF_ROOM)
            .setOnMenuItemClickListener {
                showPaired()
                true
            }
        binding.toolbar.title = getString(if (role == Role.HOST) R.string.host_title else R.string.join_title)
        // Showing the QR code is the host's job; a phone that opened the share sheet joins.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                confirmLeave()
            }
        })

        binding.rvPeers.layoutManager = LinearLayoutManager(this)
        binding.rvPeers.adapter = peerAdapter
        listOf(binding.rvPeers, binding.rvTransfers).forEach {
            (it.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        }
        // Status, tabs, the QR code / phone search, hints and the summary are the HEADER of the list: they scroll
        // with the files, so a big font or a small screen can never squeeze the list or make blocks overlap.
        binding.rvTransfers.layoutManager = LinearLayoutManager(this)
        transferAdapter.onHold = { item ->
            val state = item.state
            if (item.direction == wifip2p.ui.app.hub.Direction.OUT && state != wifip2p.ui.app.transfer.FileState.DONE) {
                val moving = state == wifip2p.ui.app.transfer.FileState.ACTIVE || state == wifip2p.ui.app.transfer.FileState.QUEUED
                android.app.AlertDialog.Builder(this).setTitle(item.name)
                    .setPositiveButton(if (moving) R.string.cancel_transfer else R.string.item_resume) { _, _ ->
                        if (!moving) hub.resumeItem(item.id)
                        else if (state == wifip2p.ui.app.transfer.FileState.ACTIVE) hub.stopCurrent()
                        else hub.cancelQueued(item.id)
                    }
                    .setNegativeButton(R.string.item_delete) { _, _ -> hub.dropFile(item.name, item.size, true) }
                    .show()
            }
        }
        binding.rvTransfers.adapter = ConcatAdapter(StaticViewAdapter(binding.llHeader), transferAdapter)
        binding.rvUnfinished.layoutManager = LinearLayoutManager(this)
        binding.rvUnfinished.adapter = unfinishedAdapter

        binding.btnScan.setOnClickListener { scanner.launch(Intent(this, ScanActivity::class.java)) }
        binding.btnSearch.setOnClickListener { hub.discoverPeers() }
        binding.btnLinkTest.setOnClickListener {
            if (hub.state.value.activeOut == null && hub.state.value.activeIn == null) {
                hub.runLinkTest()
            } else {
                android.app.AlertDialog.Builder(this).setMessage(R.string.linktest_busy)
                    .setPositiveButton(android.R.string.ok) { _, _ -> hub.runLinkTest() }
                    .setNegativeButton(android.R.string.cancel, null).show()
            }
        }
        binding.tvTurbo.setOnClickListener {
            if (hub.state.value.usb != UsbState.NONE && hub.state.value.usb != UsbState.NETWORK) {
                try {
                    startActivity(UsbCable.tetherSettings())
                } catch (_: Exception) {
                    // some phones have no such screen: the hint text still says what to do
                }
            }
        }
        binding.btnDisconnect.setOnClickListener { hub.disconnect() }
        binding.btnSendFiles.setOnClickListener { sendPicker.launch(Intent(this, PickerActivity::class.java)) }
        binding.btnSendText.setOnClickListener { showSendText() }
        binding.btnLowBand.setOnClickListener { transferHub().requestLowBand() }
        binding.rowUnfinishedHeader.setOnClickListener {
            unfinishedOpen = !unfinishedOpen
            applyUnfinishedOpen()
        }
        binding.btnMode.setOnClickListener { hub.setFastMode(!hub.state.value.fastMode) }
        // Without a connection the user can still pick files (they wait) and look at the list.
        binding.tabGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked && !switchingTab) {
                filesTab = checkedId == R.id.tabFiles
                if (sessionStarted) {
                    render(hub.state.value)
                }
            }
        }
        binding.btnOfflineConnect.setOnClickListener {
            filesTab = false
            if (sessionStarted) {
                render(hub.state.value)
            }
        }
        cardOut.btnCancelTransfer.setOnClickListener { hub.stopCurrent() }
        cardOut.btnDeleteTransfer.setOnClickListener { hub.state.value.activeOut?.let { hub.dropFile(it.name, it.fileSize, true) } }
        cardIn.btnDeleteTransfer.setOnClickListener { hub.state.value.activeIn?.let { hub.dropFile(it.name, it.fileSize, false) } }
        cardIn.btnCancelTransfer.setOnClickListener { hub.cancelIn() }
        binding.banner.btnBannerAction.setOnClickListener { }

        // Files shared from another app arrive with the Intent that started this screen.
        addShared(intent)
        beginWhenPermitted()
    }

    /** The phone picked by name in the Share sheet; joined as soon as it shows up nearby. */
    private var wantedPhone: String? = null

    private var livePanel: android.widget.TextView? = null

    /** Redraws the live panel twice a second, whether or not anything else changes. */
    private val liveTick = object : Runnable {
        override fun run() {
            val panel = livePanel ?: return
            panel.text = liveText()
            panel.postDelayed(this, 500)
        }
    }

    private fun band(mhz: Int) = if (mhz >= 5925) "6 GHz" else if (mhz >= 4900) "5 GHz" else "2.4 GHz"

    private fun liveText(): String {
        val state = hub.state.value
        val path = when {
            state.usb == wifip2p.ui.app.usb.UsbState.NETWORK -> "USB"
            state.lan -> "Wi-Fi / Hotspot"
            else -> "Wi-Fi Direct"
        }
        val text = StringBuilder(path)
        @Suppress("DEPRECATION")
        val wifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)?.connectionInfo
        val host = state.role == wifip2p.ui.app.hub.Role.HOST
        var mhz = 0
        val link = state.link
        if (link != null) {
            mhz = link.frequencyMhz
            text.append(" \u00b7 ${band(mhz)} \u00b7 ${link.linkSpeedMbps} Mbps \u00b7 ${link.rssiDbm} dBm")
        } else if (!state.lan && !host && wifi != null && wifi.frequency > 0 && wifi.ssid.contains("DIRECT-")) {
            mhz = wifi.frequency
            text.append(" \u00b7 ${band(mhz)} \u00b7 ${wifi.linkSpeed} Mbps \u00b7 ${wifi.rssi} dBm")
        } else if (!state.lan && host && state.phase == Phase.CONNECTED) {
            mhz = if (state.fiveGhz) 5000 else 2400
            text.append(" \u00b7 ${band(mhz)}")
        }
        if (mhz in 1..2999) text.append("\n").append(getString(R.string.live_slow_band))
        var moving = false
        for ((arrow, meter) in listOf("\u2b06" to wifip2p.ui.app.transfer.LiveStats.out, "\u2b07" to wifip2p.ui.app.transfer.LiveStats.incoming)) {
            val rates = meter.rates
            if (!meter.fresh || rates.isEmpty()) continue
            moving = true
            text.append("\n").append(arrow).append(String.format(java.util.Locale.US, " %.1f MB/s", rates.sum()))
            if (meter.chunkKb > 0) {
                text.append(" \u00b7 ").append(getString(R.string.live_lanes, meter.active, rates.size)).append(" \u00b7 ${meter.chunkKb} KB")
            }
            rates.forEachIndexed { i, r ->
                text.append(if (i == 0) "\n   " else "   ").append(String.format(java.util.Locale.US, "L%d %.1f", i + 1, r))
            }
        }
        val out = wifip2p.ui.app.transfer.LiveStats.out
        if (out.fresh && out.average > 0) {
            text.append("\n").append(String.format(java.util.Locale.US, "avg %.1f \u00b7 peak %.1f MB/s", out.average, out.peak))
            val size = state.items.firstOrNull {
                it.direction == wifip2p.ui.app.hub.Direction.OUT && it.state == wifip2p.ui.app.transfer.FileState.ACTIVE
            }?.size ?: 0L
            if (size > out.done) {
                val seconds = ((size - out.done) / 1_048_576.0 / out.average).toLong()
                text.append("\n").append(getString(R.string.live_eta, android.text.format.DateUtils.formatElapsedTime(seconds)))
            }
        }
        if (!moving) text.append("\n").append(getString(R.string.live_idle))
        val recent = wifip2p.ui.app.transfer.LiveStats.recent()
        if (recent.isNotEmpty()) text.append("\n").append(getString(R.string.live_reports))
        for (line in recent) text.append("\n ").append(line)
        val tuning = wifip2p.ui.app.transfer.LaneTuner.status
        if (tuning.isNotEmpty()) text.append("\n").append(tuning)
        val ranks = wifip2p.ui.app.transfer.LaneTuner.ranking()
        if (ranks.isNotEmpty()) text.append("\n").append(getString(R.string.live_ranking))
        for (line in ranks) text.append("\n ").append(line)
        return text.toString()
    }

    override fun onPause() {
        livePanel?.removeCallbacks(liveTick)
        super.onPause()
        ShareTargets.publish(this)
    }

    private fun showPaired() {
        val paired = hub.rememberedPhones()
        val dialog = android.app.AlertDialog.Builder(this).setTitle(R.string.rejoin_paired)
        if (paired.isEmpty()) {
            dialog.setMessage(R.string.rejoin_none)
        } else {
            dialog.setItems(paired.map { it.name }.toTypedArray()) { _, i -> hub.rejoin(paired[i].deviceId) }
        }
        dialog.show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        wantedPhone = intent.getStringExtra("android.intent.extra.shortcut.ID")
        addShared(intent)
    }

    private fun beginWhenPermitted() {
        permissionFlow = PermissionFlow(
            activity = this,
            onGranted = { startSession() },
            onDenied = { finish() }
        )
        permissionFlow.ensure()
    }

    private fun startSession() {
        if (sessionStarted) {
            return
        }
        sessionStarted = true
        val running = hub.state.value
        val lanWanted = intent.getBooleanExtra(EXTRA_LAN, false)
        // a session that is already up is not started again, but the screen must still follow it
        val up = running.role != Role.NONE && running.lan == lanWanted &&
            (running.role == role || useBluetooth || (lanWanted && !intent.getBooleanExtra(EXTRA_USB, false)))
        if (!up) {
            if (role == Role.HOST && lanWanted) {
                hub.beginLanHost(cableOnly = intent.getBooleanExtra(EXTRA_USB, false))
            } else {
                hub.begin(role)
            }
        }
        if (useBluetooth) askBluetooth()
        lastMessageId = hub.state.value.message?.id ?: 0L
        if (!up && intent.getBooleanExtra(EXTRA_SEARCH, false) && role == Role.JOIN) {
            hub.discoverPeers()
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                hub.state.collect { render(it) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (sessionStarted && useBluetooth) hub.startBle()
        if (livePanel == null) {
            val panel = android.widget.TextView(this).apply {
                typeface = android.graphics.Typeface.MONOSPACE
                textSize = 13f
                val pad = (12 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad / 2, pad, pad / 2)
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 16 * resources.displayMetrics.density
                    setColor(0x18808080)
                }
            }
            val column = binding.tvTurbo.parent as android.view.ViewGroup
            val edge = (12 * resources.displayMetrics.density).toInt()
            column.addView(
                panel, column.indexOfChild(binding.tvTurbo) + 1,
                android.widget.LinearLayout.LayoutParams(-1, -2).apply { setMargins(edge, edge / 2, edge, edge / 2) }
            )
            livePanel = panel
        }
        val memory = getSharedPreferences("tuning", MODE_PRIVATE)
        wifip2p.ui.app.transfer.LaneTuner.saver = { key, value -> memory.edit().putString(key, value).apply() }
        wifip2p.ui.app.transfer.LaneTuner.loader = { key -> memory.getString(key, null) }
        wifip2p.ui.app.transfer.LaneTuner.sink = { wifip2p.ui.app.util.Diag.log("TUNE", it) }
        wifip2p.ui.app.transfer.LiveStats.sink = { wifip2p.ui.app.util.Diag.log("SPEED", it) }
        livePanel?.post(liveTick)
        refreshUnfinished()
        if (sessionStarted) {
            lastBannerKey = null
            renderBanner(hub.state.value)
        }
    }

    /** Set when the person goes back to the home screen while connected: the link stays up. */
    private var keepSession = false

    override fun onDestroy() {
        if (isFinishing && sessionStarted && !keepSession) {
            hub.end()
        }
        super.onDestroy()
    }

    private fun confirmLeave() {
        if (hub.state.value.phase == Phase.CONNECTED) {
            // connected: Back only returns to the home screen; the home screen has the way to disconnect
            keepSession = true
            finish()
            return
        }
        if (!hub.state.value.transferring) {
            leave()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.leave_title)
            .setMessage(R.string.leave_message)
            .setPositiveButton(R.string.leave_confirm) { _, _ -> leave() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun leave() {
        hub.end()
        finish()
    }

    // =============================================================================================
    // Rendering
    // =============================================================================================

    private fun askBluetooth() {
        if (Build.VERSION.SDK_INT < 29) return
        val wanted = if (Build.VERSION.SDK_INT >= 31) {
            listOf("BLUETOOTH_SCAN", "BLUETOOTH_ADVERTISE", "BLUETOOTH_CONNECT").map { "android.permission.$it" }
                .filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        } else {
            emptyList()
        }
        if (wanted.isEmpty()) bluetoothReady() else requestPermissions(wanted.toTypedArray(), 71)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 71 && grantResults.isNotEmpty() && grantResults.all { it == 0 }) bluetoothReady()
    }

    private fun bluetoothReady() {
        val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter ?: return
        if (adapter.isEnabled) hub.startBle()
        else runCatching { startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
    }

    private var pinDialog: androidx.appcompat.app.AlertDialog? = null
    private var shownPin: wifip2p.ui.app.hub.PinPrompt? = null

    private fun renderPin(prompt: wifip2p.ui.app.hub.PinPrompt?) {
        if (prompt == shownPin) return
        shownPin = prompt
        pinDialog?.dismiss()
        pinDialog = null
        if (prompt == null) return
        val number = android.widget.TextView(this).apply {
            text = prompt.code.chunked(3).joinToString(" ")
            textSize = 44f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = android.view.Gravity.CENTER
            setTextColor(getColor(R.color.brand_primary))
        }
        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this).setTitle(prompt.name)
            .setMessage(if (prompt.incoming) R.string.pin_ask else R.string.pin_wait).setView(number)
            .setCancelable(false).setNegativeButton(android.R.string.cancel) { _, _ -> hub.answerPin(false) }
        if (prompt.incoming) dialog.setPositiveButton(R.string.pin_accept) { _, _ -> hub.answerPin(true) }
        pinDialog = dialog.show()
    }

    private fun render(state: HubState) {
        if (state.role == Role.NONE) {
            // ended from outside, e.g. the "Stop" button of the notification
            if (!isFinishing) {
                finish()
            }
            return
        }
        if (shownPhase != state.phase) {
            shownPhase = state.phase
            android.transition.TransitionManager.beginDelayedTransition(
                binding.root as android.view.ViewGroup, android.transition.AutoTransition().setDuration(180)
            )
        }
        renderPin(state.pin)
        val connected = state.phase == Phase.CONNECTED
        // A phone connected: show the files. When the connection ends the screen STAYS where it is: the files,
        // the list and the "add files" button do not disappear.
        if (connected && !wasConnected) {
            filesTab = true
        }
        wasConnected = connected
        val busy = state.transferring
        if (busy) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        maybeRefreshUnfinished(state)
        renderStatus(state)
        renderBanner(state)
        renderTabs(state, connected)
        renderConnectArea(state, connected)
        renderSessionArea(state, connected)
        renderQr(state)
        renderTransfers(state)
        renderRadar(state)
        showMessage(state)
    }

    private var shownPhase: Phase? = null

    private fun renderRadar(state: HubState) {
        val searching = binding.tvEmpty.visibility == android.view.View.VISIBLE &&
            (state.discovering || (state.lan && state.role == Role.HOST) || (useBluetooth && state.role == Role.JOIN))
        binding.radar.show(searching)
        binding.tvEmpty.setCompoundDrawablesRelativeWithIntrinsicBounds(0, if (searching) 0 else R.drawable.ic_empty_signal, 0, 0)
    }


    private fun renderStatus(state: HubState) {
        val title: String
        val detail: String
        when (state.phase) {
            Phase.P2P_OFF -> {
                title = getString(R.string.status_wifi_off)
                detail = getString(R.string.detail_wifi_off)
            }

            Phase.PREPARING, Phase.IDLE -> {
                title = getString(R.string.status_preparing)
                detail = getString(
                    if (state.role == Role.HOST) R.string.detail_host_preparing else R.string.detail_join_preparing
                )
            }

            Phase.READY -> if (state.role == Role.HOST) {
                title = getString(R.string.status_host_ready)
                detail = getString(R.string.detail_host_ready)
            } else {
                title = getString(R.string.status_join_ready)
                detail = getString(
                    if (state.discovering) R.string.detail_searching else R.string.detail_join_ready
                )
            }

            Phase.CONNECTING -> {
                title = getString(R.string.status_connecting, state.connectingTo ?: "")
                detail = getString(
                    if (state.joinMethod == JoinMethod.QR) R.string.detail_joining_qr else R.string.detail_connecting
                )
            }

            Phase.CONNECTED -> {
                title = getString(R.string.status_connected_to, state.peerName ?: "")
                detail = getString(R.string.detail_connected)
            }

            Phase.ERROR -> {
                title = getString(R.string.status_error)
                detail = state.detail ?: getString(R.string.error_connection_lost)
            }
        }
        binding.tvStatusTitle.text = title
        binding.tvStatusDetail.text = detail
        renderTurbo(state)
        binding.progressBusy.show(
            state.discovering || state.phase == Phase.PREPARING || state.phase == Phase.CONNECTING
        )
        binding.toolbar.subtitle = if (state.phase == Phase.CONNECTED) {
            getString(R.string.subtitle_speed_ready)
        } else {
            null
        }
    }

    /** Under the status: how many connections the moving big file uses, or the hint to switch on USB tethering. */
    private fun renderTurbo(state: HubState) {
        val lanes = state.lanes
        // what the cable is doing is shown in every phase: it matters most BEFORE a connection exists
        val usbText = when (state.usb) {
            UsbState.NETWORK -> getString(R.string.turbo_usb_ready)
            UsbState.TETHER_ON -> getString(R.string.usb_help_tether_on)
            UsbState.HOST_PEER -> getString(R.string.usb_help_host_peer)
            UsbState.CABLE -> getString(R.string.usb_help_cable)
            UsbState.NONE -> null
        }
        val text = when {
            lanes != null && lanes.usbLanes > 0 -> getString(R.string.turbo_lanes_usb, lanes.lanes, lanes.usbLanes)
            lanes != null -> getString(R.string.turbo_lanes, wifip2p.ui.app.transfer.LiveStats.out.let { if (it.fresh) it.active else lanes.lanes })
            state.laneReport != null && state.phase == Phase.CONNECTED -> state.laneReport
            else -> usbText
        }
        binding.tvTurbo.text = text
        binding.tvTurbo.visibility = if (text == null) View.GONE else View.VISIBLE
        binding.tvTurbo.isClickable = lanes == null && state.usb != UsbState.NONE && state.usb != UsbState.NETWORK
        renderLink(state)
    }

    /** Same-network mode, guest side: which Wi-Fi band and rate the connection has, and why 2.4 GHz is slow. */
    private fun renderLink(state: HubState) {
        val lines = ArrayList<String>()
        val info = state.link
        if (state.lan && info != null) {
            val band = LinkAdvice.bandLabel(LinkAdvice.bandOf(info.frequencyMhz))
            val expected = LinkAdvice.expectedMegabytesPerSecond(info)
            lines.add(
                if (expected != null) {
                    getString(R.string.link_info, band, info.linkSpeedMbps, expected)
                } else {
                    getString(R.string.link_info_short, band)
                }
            )
            if (LinkAdvice.isSlowBand(info)) {
                lines.add(getString(R.string.link_slow_band))
            }
        }
        if (state.secure && state.phase == Phase.CONNECTED) {
            lines.add(getString(R.string.link_secure))
        }
        state.linkTest?.let { lines.add(it) }
        binding.tvLink.text = lines.joinToString("\n")
        binding.tvLink.visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE
        binding.btnLinkTest.visibility = if (state.phase == Phase.CONNECTED) View.VISIBLE else View.GONE
    }

    private fun renderBanner(state: HubState) {
        // Cheap guard: this runs for every progress tick, the system checks below are binder calls.
        val key = Triple(state.phase, state.detail, state.role)
        if (key == lastBannerKey) {
            return
        }
        lastBannerKey = key
        val banner = binding.banner
        when {
            (!SystemChecks.isWifiEnabled(this) || state.phase == Phase.P2P_OFF) && !state.lan ->
                showBanner(getString(R.string.banner_wifi_off), getString(R.string.open_settings)) {
                    SystemChecks.openWifiSettings(this)
                }

            SystemChecks.isLocationRequiredButOff(this) ->
                showBanner(getString(R.string.banner_location_off), getString(R.string.open_settings)) {
                    SystemChecks.openLocationSettings(this)
                }

            state.role == Role.HOST && state.phase == Phase.ERROR ->
                showBanner(state.detail ?: getString(R.string.error_group_failed), getString(R.string.try_again)) {
                    hub.retryHosting()
                }

            else -> banner.root.show(false)
        }
    }

    private fun showBanner(text: String, action: String, onClick: () -> Unit) {
        val banner = binding.banner
        banner.root.show(true)
        banner.tvBannerText.text = text
        banner.btnBannerAction.text = action
        banner.btnBannerAction.setOnClickListener { onClick() }
    }

    /** Before the connection: QR code (host) or scan / search buttons (join). */
    private fun renderConnectArea(state: HubState, connected: Boolean) {
        // Not connected: the connection area OR the files, as the user chooses. The files never disappear.
        val show = !connected && !filesTab
        binding.svConnect.show(show)
        // the bottom bar (add files / disconnect) is for the files; the QR code gets the whole screen
        binding.rowBottom.show(connected || filesTab)
        if (!show) {
            return
        }
        val host = state.role == Role.HOST
        binding.rowJoin.show(!host && !state.lan)
        binding.rowMode.show(host && !state.lan && Build.VERSION.SDK_INT >= 29)
        binding.tvMode.setText(
            when {
                !state.fastMode -> R.string.mode_compat
                state.fiveGhz -> R.string.mode_fast
                else -> R.string.mode_standard
            }
        )
        binding.btnMode.setText(if (state.fastMode) R.string.mode_switch_to_compat else R.string.mode_switch_to_fast)
        binding.btnSearch.isEnabled = !host && (state.phase == Phase.READY || state.phase == Phase.ERROR)
        binding.btnSearch.setText(if (state.discovering) R.string.searching else R.string.search_devices)
        binding.btnScan.isEnabled = !host && state.phase == Phase.READY

        val target = wantedPhone
        if (target != null && !host && state.phase == Phase.READY && state.nearby.any { it.deviceId == target }) {
            wantedPhone = null
            hub.joinNearby(target)
        }

        val tuning = wifip2p.ui.app.transfer.LaneTuner.status
        if (tuning.isNotEmpty()) binding.toolbar.subtitle = tuning

        val nearby = state.nearby.map { P2pPeer(it.name, NEARBY_PREFIX + it.deviceId, NEARBY_STATUS) }
        val shown = if (host && !state.lan) emptyList() else nearby + state.peers
        val peers = shown.isNotEmpty()
        binding.rvPeers.show(peers)
        peerAdapter.submitList(shown)

        binding.tvEmpty.show((!host || (state.lan && state.qr == null)) && shown.isEmpty() && state.phase != Phase.CONNECTING)
        binding.tvEmpty.setText(
            when {
                useBluetooth && !host -> R.string.ble_waiting
                state.lan && host -> R.string.lobby_waiting
                state.discovering -> R.string.empty_searching
                else -> R.string.empty_join
            }
        )
    }

    /** The two tabs (connection / files) are only needed while no phone is connected. */
    private fun renderTabs(state: HubState, connected: Boolean) {
        binding.tabGroup.show(!connected)
        binding.tabFiles.text = if (state.items.isEmpty()) {
            getString(R.string.session_tab_files)
        } else {
            getString(R.string.session_tab_files_count, state.items.size)
        }
        val wanted = if (filesTab) R.id.tabFiles else R.id.tabConnect
        if (binding.tabGroup.checkedButtonId != wanted) {
            switchingTab = true
            binding.tabGroup.check(wanted)
            switchingTab = false
        }
    }

    /** Host: shows the QR code as soon as the group is ready. Join: no QR. */
    private fun renderQr(state: HubState) {
        val qr = state.qr
        val showCard = state.role == Role.HOST && (qr != null || state.hostBusy != null) && state.phase != Phase.CONNECTED
        binding.btnLowBand.show(state.role == Role.HOST && qr?.band == Band.FIVE_GHZ)
        binding.cardQr.show(showCard)
        if (qr != null && state.role == Role.HOST) {
            if (qr.payload != lastQrPayload) {
                lastQrPayload = qr.payload
                binding.ivQr.setImageBitmap(QrBitmap.create(qr.payload, QR_SIZE_PX))
            }
            binding.tvQrCaption.setText(R.string.qr_caption)
            binding.tvQrNetwork.text = getString(R.string.qr_network, qr.ssid)
            // a Wi-Fi Direct group has a band; a hotspot / same-Wi-Fi code has only its own note
            binding.tvQrNote.text = if (state.lan) {
                qr.note.orEmpty()
            } else {
                listOfNotNull(getString(bandLabel(qr.band)), qr.note).joinToString("\n")
            }
        }
        if (qr == null && state.role == Role.HOST && state.hostBusy != null) {
            binding.tvQrCaption.text = state.hostBusy
            binding.tvQrNetwork.text = ""
            binding.tvQrNote.text = ""
        }
        if (state.role == Role.HOST && state.qrUnavailable && state.phase != Phase.CONNECTED) {
            binding.tvEmpty.show(true)
            binding.tvEmpty.setText(R.string.empty_host_no_qr)
        }
    }

    /**
     * The bottom bar and the file list. Picking files never needs a connection: without one the files wait
     * here and are sent when a phone connects. Only the transfer itself needs the connection.
     */
    private fun renderSessionArea(state: HubState, connected: Boolean) {
        binding.btnDisconnect.show(connected)
        binding.btnSendText.show(connected && state.sendReady)
        binding.btnSendFiles.isEnabled = true
        binding.btnSendFiles.setText(if (connected && state.sendReady) R.string.send_files else R.string.add_files)
        val offline = !connected && filesTab
        binding.cardOffline.show(offline)
        if (offline) {
            val waiting = state.items.count { it.direction == Direction.OUT && it.state == FileState.QUEUED } +
                state.pendingShare
            binding.tvOfflineText.text = if (waiting > 0) {
                getString(R.string.offline_waiting, waiting)
            } else {
                getString(R.string.offline_text)
            }
        }
    }

    /**
     * The file that arrived last gets a card for a few seconds: its picture assembles itself and the phone gives a short
     * tap. A folder arriving fast is not a flicker of cards: at most one change a second, and the card counts the rest.
     */
    private fun renderDrop(state: HubState) {
        val received = state.items.filter { it.direction == Direction.IN && it.state == FileState.DONE && it.location != null }
        val newest = received.maxByOrNull { it.id } ?: return
        if (lastDropId < 0) {
            lastDropId = newest.id // what was there when the screen opened is not "just received"
            return
        }
        if (newest.id <= lastDropId) {
            return
        }
        val fresh = received.count { it.id > lastDropId }
        val now = android.os.SystemClock.uptimeMillis()
        val visible = cardDrop.root.visibility == View.VISIBLE
        if (visible && now - dropShownAt < DROP_MIN_GAP_MS) {
            return // the next render shows it; nothing is lost, the id only moves on when it is shown
        }
        lastDropId = newest.id
        dropBurst = if (visible) dropBurst + fresh else fresh
        dropShownAt = now
        dropItem = newest
        val kind = FileKind.of(newest.name)
        val leaf = FileNames.leafOf(newest.name)
        val shownName = if (TextShare.isShared(newest.name)) newest.preview.orEmpty().ifEmpty { leaf } else leaf
        cardDrop.tvDropName.text = shownName
        val size = Formatters.size(newest.size)
        cardDrop.tvDropInfo.text = if (dropBurst > 1) {
            getString(R.string.drop_more, size, dropBurst - 1)
        } else {
            size
        }
        KindStyle.showIcon(cardDrop.dropBox, cardDrop.ivDropKind, cardDrop.ivDropThumb, kind)
        cardDrop.ivDropKind.show(true)
        cardDrop.ivDropPicture.clear()
        cardDrop.ivDropPicture.show(false)
        val location = newest.location
        if (location != null && (kind == FileKind.IMAGE || kind == FileKind.VIDEO)) {
            com.bumptech.glide.Glide.with(this).asBitmap().load(pictureModel(location)).override(256, 256)
                .into(object : com.bumptech.glide.request.target.CustomTarget<android.graphics.Bitmap>() {
                    override fun onResourceReady(
                        resource: android.graphics.Bitmap,
                        transition: com.bumptech.glide.request.transition.Transition<in android.graphics.Bitmap>?
                    ) {
                        if (dropItem?.id == newest.id) {
                            cardDrop.ivDropKind.show(false)
                            cardDrop.ivDropPicture.show(true)
                            cardDrop.ivDropPicture.reveal(resource)
                        }
                    }

                    override fun onLoadCleared(placeholder: android.graphics.drawable.Drawable?) = Unit
                })
        }
        if (!visible) {
            cardDrop.root.alpha = 0f
            cardDrop.root.translationY = 24f * resources.displayMetrics.density
            cardDrop.root.show(true)
            cardDrop.root.animate().alpha(1f).translationY(0f).setDuration(220).start()
        }
        Haptics.received(cardDrop.root)
        cardDrop.root.removeCallbacks(hideDrop)
        cardDrop.root.postDelayed(hideDrop, DROP_VISIBLE_MS)
    }

    private fun pictureModel(location: String): Any {
        val uri = android.net.Uri.parse(location)
        return when (uri.scheme) {
            null -> java.io.File(location)
            "file" -> java.io.File(uri.path ?: location)
            else -> uri
        }
    }

    private fun renderTransfers(state: HubState) {
        renderDrop(state)
        cardOut.root.show(state.activeOut != null)
        val out = state.activeOut
        if (out != null) showCard(cardOut, out, R.string.label_sending) else cardOut.spark.reset()
        cardIn.root.show(state.activeIn != null)
        val incoming = state.activeIn
        if (incoming != null) showCard(cardIn, incoming, R.string.label_receiving) else cardIn.spark.reset()

        val showFiles = state.phase == Phase.CONNECTED || filesTab
        transferAdapter.submitList(if (showFiles) state.items else emptyList())
        binding.tvSessionEmpty.show(showFiles && state.items.isEmpty())

        // violet = going out, green = coming in
        val outCount = state.items.count { it.direction == Direction.OUT }
        val inCount = state.items.size - outCount
        binding.rowSummary.show(showFiles && state.items.isNotEmpty())
        binding.pillOut.show(outCount > 0)
        binding.pillIn.show(inCount > 0)
        binding.tvSummaryOut.text = getString(R.string.summary_send, outCount)
        binding.tvSummaryIn.text = getString(R.string.summary_receive, inCount)

        // keep the most recent transfer in view
        val activeId = state.activeOut?.itemId ?: state.activeIn?.itemId
        if (activeId != null && activeId != lastScrolledItem) {
            lastScrolledItem = activeId
            val index = state.items.indexOfFirst { it.id == activeId }
            if (showFiles && index >= 0) {
                // +1: the header is the first row of the list
                binding.rvTransfers.scrollToPosition(index + 1)
            }
        }
    }

    private fun showCard(card: LayoutTransferCardBinding, active: ActiveTransfer, label: Int) {
        val permille = if (active.batchTotal > 0) {
            (active.batchBytes * 1000 / active.batchTotal).toInt().coerceIn(0, 1000)
        } else {
            0
        }
        val filePercent = if (active.fileSize > 0) (active.fileBytes * 100 / active.fileSize).toInt() else 100
        val sending = active.direction == Direction.OUT
        card.tvCardLabel.setText(label)
        // Blue for sending, teal for receiving. A card never changes direction, so this is applied once.
        if (card.ivDirection.tag != sending) {
            card.ivDirection.tag = sending
            val accent = getColor(if (sending) R.color.dir_send else R.color.dir_receive)
            card.tvCardLabel.setTextColor(accent)
            card.ivDirection.setImageResource(if (sending) R.drawable.ic_upload else R.drawable.ic_download)
            card.ivDirection.setBackgroundResource(if (sending) R.drawable.bg_badge_send else R.drawable.bg_badge_receive)
            card.ivDirection.setColorFilter(accent)
            card.progressBar.setIndicatorColor(accent)
            card.spark.setColor(accent)
            // a faint tint of the direction behind the whole card (violet = send, green = receive)
            card.root.setCardBackgroundColor(getColor(if (sending) R.color.dir_send_card else R.color.dir_receive_card))
        }
        card.tvFileName.text = FileNames.leafOf(active.name)
        card.progressBar.setProgressCompat(permille, true)
        card.spark.visibility = View.GONE // compact card: the graph took most of the room
        card.tvPeak.visibility = View.GONE
        card.tvSpeed.text = speedLine(Formatters.speed(active.bytesPerSecond), Formatters.duration(active.etaSeconds))
        // the little graph and the peak are drawn from the speed this screen already has
        card.spark.push(active.bytesPerSecond)
        val peak = card.spark.peak
        card.tvPeak.text = if (peak > 0) {
            getString(R.string.speed_stats, Formatters.speed(peak), Formatters.speed(card.spark.average))
        } else {
            ""
        }
        card.tvFileProgress.text = getString(
            R.string.file_progress,
            Formatters.size(active.fileBytes), Formatters.size(active.fileSize), filePercent
        )
        card.tvBatchProgress.text = getString(
            R.string.batch_progress,
            active.fileNumber, active.fileCount,
            Formatters.size(active.batchBytes), Formatters.size(active.batchTotal)
        )
    }

    /** The speed is what people watch, so it is shown big; the time left stays small next to it. */
    private fun speedLine(speed: String, eta: String): CharSequence {
        val text = getString(R.string.speed_and_eta, speed, eta)
        val start = text.indexOf(speed)
        if (speed.isEmpty() || start < 0) {
            return text
        }
        return SpannableString(text).apply {
            setSpan(RelativeSizeSpan(1.6f), start, start + speed.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun showMessage(state: HubState) {
        val message = state.message ?: return
        if (message.id == lastMessageId) {
            return
        }
        lastMessageId = message.id
        Snackbar.make(binding.root, message.text, Snackbar.LENGTH_SHORT)
            .setAnchorView(if (binding.rowBottom.visibility == View.VISIBLE) binding.rowBottom else null)
            .show()
    }

    // =============================================================================================
    // Actions
    // =============================================================================================

    /** The unfinished files are listed here too, so a resume is one tap away while connected. */
    private fun refreshUnfinished() {
        hub.loadRecords { records ->
            val now = System.currentTimeMillis()
            val shown = records.unfinished.take(UNFINISHED_ON_SCREEN)
            unfinishedAdapter.submitList(shown.map { RecordRows.unfinished(this, it, now) })
            binding.cardUnfinished.show(records.unfinished.isNotEmpty())
            binding.tvUnfinishedTitle.text = getString(R.string.tab_unfinished_count, records.unfinished.size)
            val more = records.unfinished.size - shown.size
            unfinishedMore = more
            binding.tvUnfinishedMore.text = getString(R.string.unfinished_more, more)
            applyUnfinishedOpen()
        }
    }

    /** The unfinished list is folded to one line; tapping the header opens it. */
    private fun applyUnfinishedOpen() {
        binding.rvUnfinished.show(unfinishedOpen)
        binding.tvUnfinishedMore.show(unfinishedOpen && unfinishedMore > 0)
        binding.ivUnfinishedChevron.rotation = if (unfinishedOpen) 180f else 0f
    }

    /** Read again whenever a channel or a transfer changes, so the list follows the connection. */
    private fun maybeRefreshUnfinished(state: HubState) {
        val active = state.transferring
        if (state.sendReady != lastSendReady || state.receiveReady != lastReceiveReady || (lastActive && !active)) {
            lastSendReady = state.sendReady
            lastReceiveReady = state.receiveReady
            refreshUnfinished()
        }
        lastActive = active
    }

    private fun onUnfinishedAction(row: RecordRow, primary: Boolean) {
        RecordRows.perform(this, hub, row, primary) {
            binding.root.postDelayed({ refreshUnfinished() }, 300)
        }
    }

    private fun bandLabel(band: Band): Int = when (band) {
        Band.FIVE_GHZ -> R.string.qr_band_five
        Band.TWO_POINT_FOUR_GHZ -> R.string.qr_band_two
        Band.AUTO -> R.string.qr_band_auto
    }

    /** The recent connection events, so a failure on this phone can be explained (and copied). */
    private fun addShared(intent: Intent?) {
        if (intent == null) {
            return
        }
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))

            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()

            else -> emptyList()
        }
        if (uris.isNotEmpty()) {
            hub.addPendingShare(uris)
            Toast.makeText(this, getString(R.string.msg_shared_waiting, uris.size), Toast.LENGTH_SHORT).show()
            return
        }
        // text or a link shared from a browser or a notes app: no file, only EXTRA_TEXT
        val text = if (intent.action == Intent.ACTION_SEND) intent.getStringExtra(Intent.EXTRA_TEXT) else null
        if (!text.isNullOrBlank()) {
            hub.addPendingText(text)
            Toast.makeText(this, R.string.msg_shared_text_waiting, Toast.LENGTH_SHORT).show()
        }
    }

    /** A small box for a note or a link; "Paste" fills it from the clipboard. Nothing is asked on the other phone. */
    private fun showSendText() {
        val input = AppCompatEditText(this).apply {
            hint = getString(R.string.send_text_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 3
            maxLines = 8
            gravity = Gravity.TOP or Gravity.START
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(
                input,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.send_text_title)
            .setView(box)
            .setPositiveButton(R.string.send_text_action) { _, _ ->
                val text = input.text?.toString().orEmpty()
                if (text.isNotBlank()) {
                    hub.sendText(text)
                }
            }
            .setNeutralButton(R.string.send_text_paste, null)
            .setNegativeButton(R.string.close, null)
            .create()
        dialog.setOnShowListener {
            // set after show() so that "Paste" does not close the box
            dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
                val clip = getSystemService(android.content.ClipboardManager::class.java)?.primaryClip
                val pasted = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
                if (pasted.isNotEmpty()) {
                    input.setText(pasted)
                    input.setSelection(pasted.length)
                }
            }
            input.requestFocus()
        }
        dialog.show()
    }

    private fun open(item: TransferItem) {
        val location = item.location ?: return
        if (TextShare.isShared(item.name)) {
            // a received text: tapping it puts it on the clipboard again (it is also saved as a small .txt file)
            hub.copyReceivedText(location)
            return
        }
        if (!FileOpener.open(this, location, item.name)) {
            Toast.makeText(this, R.string.no_app_to_open, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        const val EXTRA_ROLE = "role"
        private const val UNFINISHED_ON_SCREEN = 3
        const val EXTRA_SEARCH = "search"
        const val EXTRA_LAN = "lan"
        const val EXTRA_USB = "usb"
        private const val QR_SIZE_PX = 800

        fun start(context: android.content.Context, role: Role, startSearch: Boolean = false, lan: Boolean = false, usb: Boolean = false) {
            context.startActivity(
                Intent(context, SessionActivity::class.java)
                    .putExtra(EXTRA_ROLE, role.name)
                    .putExtra(EXTRA_SEARCH, startSearch)
                    .putExtra(EXTRA_LAN, lan)
                    .putExtra(EXTRA_USB, usb)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}

private const val DROP_MIN_GAP_MS = 1_000L
private const val DROP_VISIBLE_MS = 7_000L
