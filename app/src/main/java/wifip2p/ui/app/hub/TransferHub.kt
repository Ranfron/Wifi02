package wifip2p.ui.app.hub

import wifip2p.ui.app.transfer.SkippedSends
import wifip2p.ui.app.p2p.RejoinGroup
import wifip2p.ui.app.band.BandNote
import wifip2p.ui.app.band.GuestCheck
import wifip2p.ui.app.band.HostBandPlanner
import wifip2p.ui.app.band.HostEffect
import wifip2p.ui.app.band.HostPhase
import wifip2p.ui.app.band.HostStatus
import wifip2p.ui.app.band.JoinDecision
import wifip2p.ui.app.band.Band
import wifip2p.ui.app.band.Nonces
import wifip2p.ui.app.p2p.ConnectBand
import wifip2p.ui.app.p2p.DeviceCaps

import android.app.Application
import android.content.ClipData
import android.content.Context
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import wifip2p.ui.app.R
import wifip2p.ui.app.p2p.P2pController
import wifip2p.ui.app.p2p.P2pPeer
import wifip2p.ui.app.p2p.WifiJoiner
import wifip2p.ui.app.service.TransferService
import wifip2p.ui.app.storage.FolderWalker
import wifip2p.ui.app.storage.UriSendSource
import wifip2p.ui.app.transfer.ChannelDirection
import wifip2p.ui.app.lan.LanBeacon
import wifip2p.ui.app.lan.LanCode
import wifip2p.ui.app.lan.LanKind
import wifip2p.ui.app.lan.LanNet
import wifip2p.ui.app.lan.LanNetwork
import wifip2p.ui.app.lan.LinkQuality
import wifip2p.ui.app.lan.PhoneBook
import wifip2p.ui.app.lan.PhoneBooks
import wifip2p.ui.app.lan.PinPair
import wifip2p.ui.app.lan.BlePair
import wifip2p.ui.app.lan.TrustedAuth
import wifip2p.ui.app.transfer.ConnectCode
import wifip2p.ui.app.transfer.DuplexLink
import wifip2p.ui.app.transfer.FileIncomingStore
import wifip2p.ui.app.transfer.FileProgress
import wifip2p.ui.app.transfer.FileState
import wifip2p.ui.app.transfer.Formatters
import wifip2p.ui.app.transfer.HistoryEntry
import wifip2p.ui.app.transfer.HistoryLog
import wifip2p.ui.app.transfer.LaneKind
import wifip2p.ui.app.transfer.LaneServer
import wifip2p.ui.app.transfer.LinkSecurity
import wifip2p.ui.app.transfer.LocationPrivacy
import wifip2p.ui.app.transfer.SecureLaneDialer
import wifip2p.ui.app.transfer.LaneSupport
import wifip2p.ui.app.transfer.StripeReport
import wifip2p.ui.app.transfer.LinkListener
import wifip2p.ui.app.transfer.Outbox
import wifip2p.ui.app.transfer.OutgoingEntry
import wifip2p.ui.app.transfer.OutgoingLedger
import wifip2p.ui.app.transfer.Protocol
import wifip2p.ui.app.transfer.SendSource
import wifip2p.ui.app.transfer.TextSendSource
import wifip2p.ui.app.transfer.TextShare
import wifip2p.ui.app.transfer.SessionEvents
import wifip2p.ui.app.transfer.Tuning
import wifip2p.ui.app.transfer.describeError
import wifip2p.ui.app.usb.AndroidLaneDialer
import wifip2p.ui.app.usb.UsbCable
import wifip2p.ui.app.usb.UsbLocalEndpoints
import wifip2p.ui.app.usb.UsbState
import wifip2p.ui.app.util.DeviceIdentity
import wifip2p.ui.app.util.Diag
import wifip2p.ui.app.util.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * One instance per process (see [wifip2p.ui.app.App]). It owns the Wi-Fi Direct controller,
 * the QR join, the two-way transfer link, and the persistent records (outgoing ledger, history,
 * incoming partial files). A screen rotation or leaving the app never interrupts a transfer.
 *
 * Roles:
 *  - HOST creates the Wi-Fi Direct group (on 5 GHz when possible) and shows its QR code.
 *  - JOIN scans that QR code (or searches for the host) and connects.
 * Afterwards both phones are equal: each one sends and receives.
 *
 * Connection problems never lose data: an unfinished file is INTERRUPTED, recorded in the ledger, and
 * continues by itself when the phones meet again. A user can also resume or clean it manually.
 */
class TransferHub(
    private val app: Application,
    private val ledger: OutgoingLedger,
    private val history: HistoryLog,
    private val incoming: FileIncomingStore
) {

    private enum class LinkSource { NONE, P2P, QR, LAN }

    /** Everything an outgoing file needs to be sent again. */
    private class OutgoingRef(
        val uri: Uri,
        val source: SendSource,
        /** The phone the file belongs to ([Outbox.peerKey]), "" = nobody yet. */
        val peerKey: String = "",
        val peerName: String = ""
    )

    /** One row of the "unfinished" list: a file on the sending phone (resumable) or a partial file received here. */
    data class UnfinishedRow(
        val key: String,
        val name: String,
        val size: Long,
        val stored: Long,
        val outgoing: Boolean,
        val state: FileState,
        val reason: String,
        val updatedAt: Long,
        /** The phone this outgoing file belongs to ("" = none yet). */
        val peerName: String = "",
        /** Picked while nothing was connected: goes to the first phone that connects. */
        val waitingForAnyPhone: Boolean = false,
        /** Belongs to another phone than the one connected now: it is only sent when the user asks. */
        val ownedByOtherPhone: Boolean = false
    )

    data class Records(val unfinished: List<UnfinishedRow>, val history: List<HistoryEntry>)

    data class PurgeResult(val outgoing: Int, val incoming: Int)

    private val mutableState = MutableStateFlow(HubState())
    val state: StateFlow<HubState> = mutableState.asStateFlow()

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wfp2p-hub").also { it.isDaemon = true }
    }
    private val itemIds = AtomicLong(1)
    private val messageIds = AtomicLong(1)
    private val lock = Any()

    private val tuning = Tuning()

    // ---- session facts. Derived into the UI state by publish() -----------------------------------
    private var p2p: P2pController? = null
    private var joiner: WifiJoiner? = null

    @Volatile
    private var link: DuplexLink? = null
    private var linkKey: String? = null
    private var linkSource = LinkSource.NONE

    @Volatile
    private var p2pEnabled: Boolean? = null

    @Volatile
    private var groupFormed = false

    @Volatile
    private var creatingGroup = false

    @Volatile
    private var joiningQr = false

    @Volatile
    private var joinMethod = JoinMethod.NONE

    @Volatile
    private var connectingTo: String? = null

    @Volatile
    private var sendReady = false

    @Volatile
    private var receiveReady = false

    @Volatile
    private var sessionPeer: String? = null

    /** [Outbox.peerKey] of the connected phone, "" while none is connected. */
    @Volatile
    private var sessionPeerKey: String = ""

    /** The last "files of another phone were kept" note, so it is shown once, not on every reconnect. */
    private var lastOthersNote: String = ""

    @Volatile
    private var errorText: String? = null

    @Volatile
    private var cancelOutRequested = false

    @Volatile
    private var cancelInRequested = false
    private var groupAttempts = 0
    private var connectTimeout: Runnable? = null
    private var lastInfo: WifiP2pInfo? = null
    private var lastGroup: WifiP2pGroup? = null
    private var qrTarget: ConnectCode? = null

    /**
     * Same-network mode: both phones are already on the same hotspot / Wi-Fi / cable, there is no Wi-Fi Direct group.
     * The Wi-Fi Direct facts (p2pEnabled, groupFormed ...) do not matter then and are ignored.
     */
    private var lanMode = false
    private var lanReady = false

    /** When the batch that is being sent / received started (System.nanoTime), for the average speed in its summary. */
    @Volatile private var batchStartedOutAt = 0L
    @Volatile private var batchStartedInAt = 0L

    // ---- remembered phones and "nearby" ----------------------------------------------------------------------
    private val phones: PhoneBook get() = PhoneBooks.of(app)
    private var announcer: LanBeacon.Announcer? = null
    private var pinHost: PinPair.Host? = null
    private var pinAnswer: ((Boolean) -> Unit)? = null
    private var pinSocket: java.io.Closeable? = null
    private var bleHost: java.io.Closeable? = null
    private var bleScan: java.io.Closeable? = null
    private val bleFound = HashMap<String, Pair<android.bluetooth.BluetoothDevice, Int>>()
    private var beaconListener: LanBeacon.Listener? = null
    private var multicastLock: android.net.wifi.WifiManager.MulticastLock? = null
    private val nearbySeen = java.util.concurrent.ConcurrentHashMap<String, Pair<NearbyPhone, Long>>()

    /** The one-time secret of the QR code this link started with (null: found by search, or joined as a remembered phone). */
    private var linkNonce: String? = null

    /** The certificate pin of the host this guest joined with encryption on (kept with the remembered phone). */
    private var linkPeerPin: String? = null

    /** This phone listens (host) on the current link, as opposed to dialling it. */
    private var hostSide = false
    private var lanTarget: LanCode? = null
    private var lanAddresses: List<String> = emptyList()
    private var lanCableOnly = false

    // Automatic reconnect: the last QR code, or the last device found by search.
    private var lastQrText: String? = null
    private var rejoinAttempts = 0
    private var lastPeerAddress: String? = null
    private var pendingPeerName: String? = null
    private var autoReconnectAttempts = 0

    private val ensureGroupRunnable = Runnable { ensureHostGroup() }
    private val groupWatchdog = Runnable {
        // createGroup() never answered (framework hiccup): give up this attempt and try again
        if (creatingGroup) {
            creatingGroup = false
            scheduleEnsureGroup(500)
            publish()
        }
    }

    // ---- transfer bookkeeping (guarded by lock) --------------------------------------------------
    private var pendingShare: List<Uri> = emptyList()

    /** Text shared from another app before the phones were connected (sent as soon as they are). */
    private val pendingTexts = ArrayList<String>()
    private val pendingBatches = ArrayDeque<List<Long>>()
    private var batchIdsOut: List<Long> = emptyList()
    private var batchCountOut = 0
    private val receivedIds = HashMap<Int, Long>()
    private var batchCountIn = 0
    private val refsById = HashMap<Long, OutgoingRef>()
    private val itemIdByKey = HashMap<String, Long>()
    private val inFlightKeys = HashSet<String>()
    private val waitingResume = HashSet<String>()

    // =============================================================================================
    // Public API (main thread unless noted)
    // =============================================================================================

    fun begin(newRole: Role) {
        if (newRole == Role.NONE) {
            end()
            return
        }
        if (mutableState.value.role == newRole) {
            return
        }
        if (mutableState.value.role != Role.NONE) {
            end()
        }
        resetFacts()
        mutableState.value = HubState(
            role = newRole,
            phase = Phase.PREPARING,
            selfName = Build.MODEL ?: "",
            fastMode = Settings.fastMode(app),
            pendingShare = pendingShareCount()
        )
        startService()
        if (newRole == Role.JOIN) {
            startNearbyListener()
        }
        main.removeCallbacks(usbWatch)
        main.post(usbWatch) // the cable hint is useful before any connection exists
        val controller = P2pController(app, p2pListener)
        p2p = controller
        if (!controller.isSupported) {
            errorText = app.getString(R.string.error_p2p_unsupported)
            publish()
            return
        }
        controller.start()
    }

    /** Ends the session: closes the link, leaves/destroys the Wi-Fi group, stops the service. */
    fun end() {
        main.removeCallbacksAndMessages(null)
        stopNearbyListener()
        stopBeacon()
        bleHost?.let { runCatching { it.close() } }
        bleScan?.let { runCatching { it.close() } }
        bleHost = null
        bleScan = null
        bleFound.clear()
        bleLobby = false
        pinSocket?.let { runCatching { it.close() } }
        pinSocket = null
        stopLink()
        LanNetwork.unbind(app)
        joiner?.leave()
        joiner = null
        p2p?.stop()
        p2p = null
        resetFacts()
        mutableState.value = HubState(pendingShare = pendingShareCount())
    }

    /**
     * Host on a network both phones are on already: this phone's own hotspot, the same Wi-Fi, or a USB cable. No
     * Wi-Fi Direct group is created (that could even drop the hotspot connection). The QR code carries this phone's
     * addresses and a one-time token; a guest without that token is refused.
     */
    fun beginLanHost(cableOnly: Boolean = false) {
        if (mutableState.value.role != Role.NONE) {
            end()
        }
        resetFacts()
        lanMode = true
        lanCableOnly = cableOnly
        mutableState.value = HubState(
            role = Role.HOST,
            phase = Phase.PREPARING,
            selfName = Build.MODEL ?: "",
            fastMode = Settings.fastMode(app),
            pendingShare = pendingShareCount(),
            lan = true
        )
        startService()
        startLanHost()
        main.postDelayed(lanWatch, LAN_WATCH_MS)
        main.removeCallbacks(usbWatch)
        main.post(usbWatch)
    }

    /** (Re)builds the code from the addresses this phone has right now. */
    private fun startLanHost() {
        val found = LanNet.hostAddresses(LanNetwork.scan(app))
        // "USB cable" mode offers the cable only, so that the other phone cannot pick Wi-Fi by mistake
        val addresses = if (lanCableOnly) found.filter { it.kind == LanKind.CABLE } else found
        if (addresses.isEmpty()) {
            lanReady = false
            lanAddresses = emptyList()
            errorText = if (lanCableOnly) usbHelp(UsbCable.state(app)) else app.getString(R.string.lan_no_network)
            mutableState.update { it.copy(qr = null, qrUnavailable = false) }
            publish()
            return
        }
        val nonce = LanCode.newNonce()
        val ips = addresses.map { it.ip }
        // Encryption is the host's choice; the guest simply follows the code. If this phone cannot make its key, the
        // link stays plain and the person is told (the QR code then has no pin, so nobody is surprised).
        var security: LinkSecurity? = null
        var pin: String? = null
        if (Settings.secureLan(app)) {
            val identity = DeviceIdentity.get()
            if (identity != null) {
                security = identity.security(null)
                pin = identity.pin
            } else {
                postMessage(app.getString(R.string.msg_secure_unavailable))
            }
        }
        val payload = LanCode(ips, Protocol.PORT, mutableState.value.selfName, nonce, pin).encode()
        if (LanCode.parse(payload) == null) {
            lanReady = false
            errorText = app.getString(R.string.lan_no_network)
            publish()
            return
        }
        errorText = null
        lanAddresses = ips
        startLink(host = true, address = null, key = "lan-host", source = LinkSource.LAN, lanNonce = nonce, security = security)
        lanReady = true
        startBeacon(addresses, secure = pin != null, payload = payload)
        startNearbyListener() // hotspot: every phone announces and listens
        mutableState.update {
            it.copy(
                qr = null, // hotspot and cable: tap a name
                qrUnavailable = false,
                hostBusy = null
            )
        }
        publish()
    }

    /** While the code is shown: notices a hotspot that was switched on, or an address that changed, and shows a new code. */
    private val lanWatch = object : Runnable {
        override fun run() {
            val s = mutableState.value
            if (!lanMode || s.role != Role.HOST) {
                return // another mode, or the session ended
            }
            if (sessionPeer != null) {
                main.postDelayed(this, LAN_WATCH_MS) // connected: nothing to refresh now, but keep watching for later
                return
            }
            worker.execute {
                val now = LanNet.hostAddresses(LanNetwork.scan(app)).map { it.ip }
                main.post {
                    if (lanMode && mutableState.value.role == Role.HOST && sessionPeer == null && now != lanAddresses) {
                        stopLink()
                        startLanHost()
                    }
                }
            }
            main.postDelayed(this, LAN_WATCH_MS)
        }
    }

    /** Files shared from another app: they are sent as soon as the send channel is ready. */
    fun addPendingShare(uris: List<Uri>) {
        if (uris.isEmpty()) {
            return
        }
        synchronized(lock) { pendingShare = (pendingShare + uris).distinct() }
        mutableState.update { it.copy(pendingShare = pendingShareCount()) }
        if (sendReady) {
            flushPendingShare()
        }
    }

    fun clearPendingShare() {
        synchronized(lock) { pendingShare = emptyList() }
        mutableState.update { it.copy(pendingShare = 0) }
    }

    // ---- join: search -----------------------------------------------------------------------------

    fun discoverPeers() {
        val controller = p2p ?: return
        if (connectingTo != null) return // a search now would break the connect in progress
        restartLinkAfterError()
        errorText = null
        mutableState.update { it.copy(discovering = true) }
        publish()
        controller.discover { ok, reason ->
            if (!ok) {
                mutableState.update { it.copy(discovering = false) }
                postMessage(app.getString(R.string.msg_search_failed, reasonText(reason)))
            }
        }
    }

    fun connectTo(peer: P2pPeer) {
        val controller = p2p ?: return
        if (mutableState.value.role != Role.JOIN || connectingTo != null) {
            return
        }
        lastPeerAddress = peer.address
        joinMethod = JoinMethod.SEARCH
        connectingTo = peer.name
        errorText = null
        publish()
        controller.stopDiscovery()
        // A group or half-finished attempt of this phone itself would make Wi-Fi Direct refuse the request.
        controller.removeGroup { removed ->
            main.postDelayed({ attemptConnect(peer, 0) }, if (removed) 800L else 300L)
        }
    }

    /**
     * One try of the Wi-Fi Direct invitation. Wi-Fi Direct sometimes refuses at once (busy, device not in its list yet,
     * group on another band), so a refused request is repeated up to [CONNECT_BAND_HINTS] times with a fresh search in
     * between and a different place to look for the other phone's group.
     */
    private fun attemptConnect(peer: P2pPeer, attempt: Int) {
        val controller = p2p ?: return
        // the user may have left, cancelled or switched to the QR code while this try was waiting
        if (connectingTo == null || joinMethod != JoinMethod.SEARCH || mutableState.value.role != Role.JOIN) {
            return
        }
        val hint = CONNECT_BAND_HINTS[attempt]
        controller.connect(peer.address, hint) { ok, reason ->
            if (connectingTo == null || joinMethod != JoinMethod.SEARCH) {
                return@connect
            }
            if (ok) {
                scheduleConnectTimeout()
                return@connect
            }
            val retryable = reason == WifiP2pManager.ERROR || reason == WifiP2pManager.BUSY
            if (retryable && attempt + 1 < CONNECT_BAND_HINTS.size) {
                controller.discover { _, _ -> }
                main.postDelayed({ attemptConnect(peer, attempt + 1) }, RETRY_DELAY_MS)
            } else {
                connectingTo = null
                joinMethod = JoinMethod.NONE
                postMessage(
                    app.getString(R.string.msg_connect_failed, reasonText(reason)) + " " +
                            app.getString(R.string.msg_try_qr_instead)
                )
                publish()
            }
        }
    }

    // ---- join: QR code ----------------------------------------------------------------------------

    /** [text] is the content of a scanned QR code. */
    private var rejoinPhone: PhoneBook.Phone? = null

    /** Phones that can be connected again without a QR code and without any network. */
    fun rememberedPhones(): List<PhoneBook.Phone> =
        if (Build.VERSION.SDK_INT >= 29 && Settings.rememberPhones(app)) phones.all() else emptyList()

    /** Both people pick each other: the host makes the pair's own group, the guest joins it. */
    fun rejoin(deviceId: String) {
        val phone = rememberedPhones().firstOrNull { it.deviceId == deviceId } ?: return
        if (mutableState.value.phase == Phase.CONNECTED) return
        val (ssid, passphrase) = RejoinGroup.of(phone.secretHex)
        if (mutableState.value.role == Role.HOST) {
            val controller = p2p ?: return
            if (lanMode) return
            controller.fixedNetwork = ssid to passphrase
            main.removeCallbacks(groupWatchdog)
            main.postDelayed(groupWatchdog, GROUP_TIMEOUT_MS)
            runHostEffects(bandPlanner.start(hostFiveGhz = DeviceCaps.supportsFiveGhz(app), wantFive = mutableState.value.fastMode))
        } else {
            rejoinPhone = phone
            joinWithQr(ConnectCode(ssid, passphrase, "192.168.49.1", Protocol.PORT, phone.name).encode())
        }
    }

    fun joinWithQr(text: String) {
        if (mutableState.value.role != Role.JOIN) {
            return
        }
        val lan = LanCode.parse(text)
        if (lan != null) {
            joinLan(lan)
            return
        }
        val code = ConnectCode.parse(text)
        if (code == null) {
            postMessage(app.getString(R.string.msg_qr_invalid))
            return
        }
        // a 5 GHz group can never be joined by a phone without 5 GHz: say so here, before any join attempt
        if (GuestCheck.beforeJoin(code.band, DeviceCaps.supportsFiveGhz(app)) == JoinDecision.RefuseNoFive) {
            errorText = app.getString(R.string.guest_no_five)
            publish()
            return
        }
        if (Build.VERSION.SDK_INT < 29) {
            // Android 9 and older cannot join a network from a QR code: connect to the phone named in it instead.
            pendingPeerName = code.deviceName.takeIf { it.isNotBlank() }
            postMessage(app.getString(R.string.msg_qr_search_instead))
            discoverPeers()
            return
        }
        if (p2pEnabled == false) {
            postMessage(app.getString(R.string.banner_wifi_off))
            return
        }
        lastQrText = text
        cancelConnectTimeout()
        if (linkKey != "qr:" + code.address) {
            stopLink()
        }
        joiner?.leave()
        errorText = null
        joinMethod = JoinMethod.QR
        joiningQr = true
        qrTarget = code
        connectingTo = code.deviceName.ifBlank { app.getString(R.string.unknown_device) }
        publish()
        val newJoiner = WifiJoiner(app, joinerListener)
        joiner = newJoiner
        newJoiner.join(code.ssid, code.passphrase)
    }

    /** The code of a phone that waits on a network this phone must be on too: connect to the address that lies in it. */
    private fun joinLan(code: LanCode, trusted: PhoneBook.Phone? = null) {
        val target = LanNet.chooseTarget(code.addresses, LanNetwork.scan(app))
        if (target == null) {
            postMessage(app.getString(R.string.lan_not_same_network))
            return
        }
        // A code with a pin means "encrypted": this phone shows its own certificate and talks only to that host.
        var security: LinkSecurity? = null
        if (code.pin != null) {
            val identity = DeviceIdentity.get()
            if (identity == null) {
                postMessage(app.getString(R.string.msg_secure_unavailable_join))
                return
            }
            security = identity.security(code.pin)
        }
        cancelConnectTimeout()
        stopLink()
        joiner?.leave()
        joiner = null
        lanMode = true
        lanTarget = code
        errorText = null
        joinMethod = JoinMethod.QR
        joiningQr = false
        qrTarget = null
        connectingTo = code.deviceName.ifBlank { app.getString(R.string.unknown_device) }
        // Android may prefer mobile data when this network has no internet: send our traffic through this network
        LanNetwork.bindTo(app, target)
        mutableState.update { it.copy(lan = true) }
        startLink(
            host = false, address = target, key = "lan:$target", source = LinkSource.LAN, lanNonce = code.nonce,
            security = security, trusted = trusted, peerPin = code.pin
        )
        publish()
    }

    // ---- nearby: remembered phones on this network ------------------------------------------------------------

    /** Join side: listens for phones that wait for a friend on this network and shows the ones that were paired before. */
    private fun startNearbyListener() {
        if (beaconListener != null) {
            return
        }
        try {
            val wifi = app.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            multicastLock = wifi?.createMulticastLock("WifiP2P:beacon")?.also {
                it.setReferenceCounted(false)
                it.acquire()
            }
        } catch (_: Exception) {
            // some phones only receive broadcasts with this lock; the list simply stays empty without it
        }
        val listener = LanBeacon.Listener { beacon, from ->
            if (beacon.shortId == TrustedAuth.shortId(Settings.deviceId(app))) return@Listener // this phone itself
            val phone = if (Settings.rememberPhones(app)) phones.findByShort(beacon.shortId).firstOrNull() else null
            val id = phone?.deviceId ?: ("new:" + beacon.shortId)
            val entry = NearbyPhone(id, beacon.name.ifBlank { phone?.name.orEmpty() }, from, beacon.port, beacon.secure)
            val isNew = nearbySeen.put(id, entry to System.currentTimeMillis())?.first != entry
            if (isNew) {
                main.post {
                    publishNearby()
                    scheduleAutoJoin()
                }
            }
        }
        if (listener.start()) {
            beaconListener = listener
            main.postDelayed(nearbyPrune, NEARBY_PRUNE_MS)
        } else {
            releaseMulticast()
        }
    }

    private val nearbyPrune = object : Runnable {
        override fun run() {
            if (beaconListener == null) {
                return
            }
            val limit = System.currentTimeMillis() - NEARBY_TTL_MS
            var removed = false
            val iterator = nearbySeen.entries.iterator() // removeIf() needs Android 7
            while (iterator.hasNext()) {
                if (iterator.next().value.second < limit) {
                    iterator.remove()
                    removed = true
                }
            }
            if (removed) {
                publishNearby()
            }
            main.postDelayed(this, NEARBY_PRUNE_MS)
        }
    }

    /** With "connect automatically": a single remembered phone that is waiting nearby is joined after a short look around. */
    private fun scheduleAutoJoin() {
        if (!Settings.autoJoinNearby(app)) {
            return
        }
        main.removeCallbacks(autoJoin)
        main.postDelayed(autoJoin, AUTO_JOIN_DELAY_MS)
    }

    private val autoJoin = Runnable {
        val s = mutableState.value
        if (s.role == Role.JOIN && s.phase == Phase.READY && s.nearby.size == 1 && ':' !in s.nearby[0].deviceId) {
            Diag.log("NEARBY", "auto-join ${s.nearby[0].name}")
            joinNearby(s.nearby[0].deviceId)
        }
    }

    private fun publishNearby() {
        val list = nearbySeen.values.map { it.first }.sortedBy { it.name.lowercase() }
        mutableState.update { if (it.nearby == list) it else it.copy(nearby = list) }
        autoJoin(list)
    }

    /** Phones already tried by themselves in this search, so that a refusal is not tried again and again. */
    private val autoTried = HashSet<String>()

    /**
     * A paired phone shows up on the same hotspot or Wi-Fi and it is the only one: connect to it without
     * anyone tapping. With two or more the person chooses.
     */
    private fun autoJoin(list: List<NearbyPhone>) {
        val state = mutableState.value
        if (state.role != Role.JOIN || state.phase == Phase.CONNECTED || joiningQr || list.size != 1 || ':' in list[0].deviceId) return
        val only = list[0]
        if (!autoTried.add(only.deviceId)) return
        main.postDelayed({
            val now = mutableState.value
            if (now.role == Role.JOIN && now.phase != Phase.CONNECTED && !joiningQr) joinNearby(only.deviceId)
        }, 800)
    }

    private fun stopNearbyListener() {
        autoTried.clear()
        beaconListener?.close()
        beaconListener = null
        nearbySeen.clear()
        main.removeCallbacks(nearbyPrune)
        releaseMulticast()
        mutableState.update { if (it.nearby.isEmpty()) it else it.copy(nearby = emptyList()) }
    }

    private fun releaseMulticast() {
        try {
            multicastLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    /** One tap on a nearby phone: joins it with the proof of the earlier pairing instead of a QR code. */
    fun joinNearby(deviceId: String) {
        val lobby = lanMode && mutableState.value.role == Role.HOST
        if (mutableState.value.role != Role.JOIN && !lobby) return
        val nearby = nearbySeen[deviceId]?.first ?: return
        val phone = if (':' in deviceId) null else phones.get(deviceId)
        // new phone, or the direct way failed last time (old pairing): ask with the PIN
        if (phone == null || (nearby.secure && phone.pin == null) || !directTried.add(deviceId)) {
            pinJoin(nearby)
            return
        }
        val code = LanCode(listOf(nearby.address), nearby.port, nearby.name, nonce = "", pin = if (nearby.secure) phone.pin else null)
        becomeGuest()
        joinLan(code, trusted = phone)
    }

    private val directTried = HashSet<String>()
    private val lobbyReturn = Runnable {
        if (lanMode && sessionPeer == null && mutableState.value.role != Role.NONE) restartLobby()
    }

    /** This phone tapped the other one: it stops waiting and dials. */
    private fun becomeGuest() {
        if (mutableState.value.role != Role.HOST) return
        main.removeCallbacks(lanWatch)
        stopBeacon()
        stopLink()
        lanReady = false
        mutableState.update { it.copy(role = Role.JOIN, qr = null) }
        main.removeCallbacks(lobbyReturn)
        main.postDelayed(lobbyReturn, 20_000)
    }

    /** Hotspot: back to the list of phones, without leaving the screen. */
    private fun restartLobby() {
        main.removeCallbacks(lobbyReturn)
        main.removeCallbacks(lanWatch)
        cancelConnectTimeout()
        pinSocket?.let { runCatching { it.close() } }
        pinSocket = null
        stopNearbyListener()
        stopBeacon()
        stopLink()
        LanNetwork.unbind(app)
        abortAll(null)
        resetJoinFacts()
        errorText = null
        lanReady = false
        mutableState.update { it.copy(role = Role.HOST, lan = true, qr = null, pin = null) }
        startLanHost()
        main.postDelayed(lanWatch, LAN_WATCH_MS)
        publish()
    }

    private fun askPin(name: String, code: String, answer: (Boolean) -> Unit) {
        main.post {
            if (sessionPeer != null || pinSocket != null) {
                answer(false)
            } else {
                pinAnswer = answer
                mutableState.update { it.copy(pin = PinPrompt(name, code, true)) }
            }
        }
    }

    private fun pinDone() {
        main.post { mutableState.update { if (it.pin?.incoming == true) it.copy(pin = null) else it } }
    }

    private var bleLobby = false

    /**
     * Bluetooth only carries the connect code (behind the PIN); files still go over Wi-Fi Direct.
     * A phone that has not tapped anyone yet is visible and searching at the same time.
     */
    fun startBle() {
        if (Build.VERSION.SDK_INT < 29 || lanMode || sessionPeer != null || connectingTo != null) return
        val role = mutableState.value.role
        if (role == Role.NONE) return
        runCatching {
            if (bleHost == null) {
                bleHost = BlePair.host(app, mutableState.value.selfName.ifBlank { Build.MODEL ?: "Phone" }) { input, output ->
                    PinPair.serve(input, output, ::codeForBle, ::askPin, ::pinDone)
                }
            }
            if (role == Role.JOIN && bleScan == null) {
                bleLobby = true
                bleScan = BlePair.scan(app) { device, name, psm ->
                    val id = "ble:" + device.address
                    bleFound[id] = device to psm
                    val entry = NearbyPhone(id, name, device.address, 0, false)
                    if (nearbySeen.put(id, entry to System.currentTimeMillis())?.first != entry) publishNearby()
                }
            }
            Unit
        }
    }

    /** Runs on the Bluetooth thread after "Accept": this phone becomes the receiver and hands out its code. */
    private fun codeForBle(): String {
        main.post { becomeHost() }
        repeat(60) {
            Thread.sleep(250)
            mutableState.value.qr?.payload?.let { return it }
        }
        error("no code")
    }

    private fun becomeHost() {
        if (mutableState.value.role != Role.JOIN) return
        bleScan?.let { runCatching { it.close() } }
        bleScan = null
        stopNearbyListener()
        mutableState.update { it.copy(role = Role.HOST) }
        groupAttempts = 0
        ensureHostGroup()
        publish()
    }

    /** Searching and announcing use the same radio as Wi-Fi: once connected, all of it stops. */
    private fun quietRadios() {
        closeBle()
        stopNearbyListener()
        stopBeacon()
        if (p2pEnabled == true) p2p?.stopDiscovery()
    }

    private fun closeBle() {
        bleScan?.let { runCatching { it.close() } }
        bleHost?.let { runCatching { it.close() } }
        bleScan = null
        bleHost = null
    }

    /** A phone this one does not know yet: show the PIN, and join once the other side accepts. */
    private fun pinJoin(phone: NearbyPhone) {
        if (pinSocket != null || connectingTo != null) return
        val myName = Build.MODEL ?: "Android"
        val socket: java.io.Closeable
        val talk: ((String) -> Unit) -> String?
        val found = bleFound[phone.deviceId]
        if (found != null && Build.VERSION.SDK_INT >= 29) {
            val ble = runCatching { found.first.createInsecureL2capChannel(found.second) }.getOrNull() ?: return
            socket = ble
            talk = { onPin ->
                runCatching {
                    ble.connect()
                    PinPair.exchange(ble.inputStream, ble.outputStream, myName, onPin)
                }.also { runCatching { ble.close() } }.getOrNull()
            }
            main.postDelayed({ if (pinSocket === ble) runCatching { ble.close() } }, 60_000)
        } else {
            val tcp = java.net.Socket()
            LanNetwork.bindTo(app, phone.address)
            socket = tcp
            talk = { onPin -> PinPair.request(phone.address, myName, onPin, tcp) }
        }
        pinSocket = socket
        Thread {
            val code = talk { pin ->
                main.post { if (pinSocket === socket) mutableState.update { it.copy(pin = PinPrompt(phone.name, pin, false)) } }
            }
            main.post {
                if (pinSocket !== socket) return@post
                pinSocket = null
                mutableState.update { it.copy(pin = null) }
                if (code != null) {
                    becomeGuest()
                    if (phone.deviceId.startsWith("ble:")) closeBle() // no searching while files move
                    joinWithQr(code)
                } else {
                    LanNetwork.unbind(app)
                    postMessage("Connect nahi hua: doosre phone ne accept nahi kiya ya jawab nahi mila")
                }
            }
        }.start()
    }

    fun answerPin(yes: Boolean) {
        val prompt = mutableState.value.pin ?: return
        mutableState.update { it.copy(pin = null) }
        if (prompt.incoming) {
            pinAnswer?.invoke(yes)
        } else if (!yes) {
            runCatching { pinSocket?.close() }
            pinSocket = null
            LanNetwork.unbind(app)
        }
    }

    /** Host side: tells the network "a phone is waiting here" - remembered phones list it, nobody else learns anything. */
    private fun startBeacon(addresses: List<wifip2p.ui.app.lan.LanAddress>, secure: Boolean, payload: String) {
        stopBeacon()
        pinHost = PinPair.Host(payload, ::askPin, ::pinDone).also { it.start() }
        val targets = (addresses.mapNotNull { LanBeacon.broadcastOf(it.ip, it.prefix) } + "255.255.255.255").distinct()
        val beacon = LanBeacon.Beacon(
            TrustedAuth.shortId(Settings.deviceId(app)), mutableState.value.selfName.ifBlank { Build.MODEL ?: "Android" },
            Protocol.PORT, secure
        )
        announcer = LanBeacon.Announcer(beacon, { targets }).start()
    }

    private fun stopBeacon() {
        announcer?.close()
        pinHost?.close()
        pinHost = null
        announcer = null
    }

    /** Called once a phone is connected: a QR pairing is remembered, a repeat visit only refreshes the name. */
    private fun rememberPeer(peerId: String, name: String, presentedToken: String?) {
        if (peerId.isBlank() || !Settings.rememberPhones(app)) {
            return
        }
        val nonce = linkNonce
        val pin = linkPeerPin
        val myId = Settings.deviceId(app)
        worker.execute {
            // paired only when this link really was made with the QR code's secret (the host sees what the guest sent)
            val paired = nonce != null && nonce.isNotEmpty() && (presentedToken == null || presentedToken == nonce)
            if (paired) {
                phones.remember(peerId, name, TrustedAuth.pairSecret(nonce!!, myId, peerId), pin)
            } else {
                phones.touch(peerId, name)
            }
        }
    }

    private val joinerListener = object : WifiJoiner.Listener {
        override fun onJoined() {
            val code = qrTarget ?: return
            val paired = rejoinPhone?.takeIf { RejoinGroup.of(it.secretHex).first == code.ssid }
            startLink(host = false, address = code.address, key = "qr:" + code.address, source = LinkSource.QR, trusted = paired)
            publish()
        }

        override fun onJoinFailed() {
            val onFive = qrTarget?.band == Band.FIVE_GHZ
            joiner?.leave()
            resetJoinFacts()
            postMessage(app.getString(if (onFive) R.string.join_five_failed else R.string.msg_join_failed))
            publish()
        }

        override fun onLost() {
            // The link keeps retrying by itself when the network comes back. Only the join is repeated.
            resetJoinFacts()
            postMessage(app.getString(R.string.msg_wifi_lost))
            scheduleRejoin()
            publish()
        }
    }

    /** The network was lost after it worked: join it again by itself, with growing pauses. */
    private fun scheduleRejoin() {
        val text = lastQrText ?: return
        if (rejoinAttempts >= MAX_REJOIN_ATTEMPTS) {
            postMessage(app.getString(R.string.msg_rejoin_failed))
            return
        }
        rejoinAttempts++
        val delay = minOf(1_000L shl (rejoinAttempts - 1), 15_000L)
        postMessage(app.getString(R.string.msg_reconnecting))
        main.postDelayed({
            if (mutableState.value.role == Role.JOIN && sessionPeer == null && !joiningQr) {
                joinWithQr(text)
            }
        }, delay)
    }

    private fun resetJoinFacts() {
        joiningQr = false
        joinMethod = JoinMethod.NONE
        connectingTo = null
        qrTarget = null
    }

    // ---- both roles -------------------------------------------------------------------------------

    /**
     * Drops the other phone / the connection attempt. A host builds a fresh group (and QR code),
     * a joining phone goes back to "scan or search". Nothing is lost: unfinished files stay resumable.
     */
    fun disconnect() {
        if (bleLobby) main.postDelayed({ startBle() }, 1_500)
        if (lanMode) {
            restartLobby()
            return
        }
        cancelConnectTimeout()
        stopLink()
        joiner?.leave()
        joiner = null
        resetJoinFacts()
        abortAll(null)
        groupFormed = false
        lastInfo = null
        lastGroup = null
        lastQrText = null
        rejoinAttempts = 0
        val role = mutableState.value.role
        if (role == Role.HOST) {
            mutableState.update { it.copy(qr = null, qrUnavailable = false) }
            p2p?.disconnect { scheduleEnsureGroup(500) }
        } else {
            lastPeerAddress = null
            p2p?.disconnect()
        }
        publish()
    }

    /** Host: try to create the group again after an error. */
    fun retryHosting() {
        groupAttempts = 0
        restartLinkAfterError()
        errorText = null
        publish()
        p2p?.refresh()
        ensureHostGroup()
    }

    /**
     * Host: switch between the fast 5 GHz group and the compatibility group (default band, works
     * with phones that only support 2.4 GHz). The group is rebuilt right away.
     */
    fun setFastMode(enabled: Boolean) {
        Settings.setFastMode(app, enabled)
        mutableState.update { it.copy(fastMode = enabled, fiveGhz = false) }
        if (mutableState.value.role != Role.HOST) {
            return
        }
        stopLink()
        groupFormed = false
        creatingGroup = false
        groupAttempts = 0
        errorText = null
        lastInfo = null
        lastGroup = null
        abortAll(null)
        mutableState.update { it.copy(qr = null, qrUnavailable = false) }
        main.removeCallbacks(ensureGroupRunnable)
        main.removeCallbacks(groupWatchdog)
        publish()
        p2p?.disconnect { scheduleEnsureGroup(500) }
    }

    /** A link that died with an error is started again from the current group information. */
    private fun restartLinkAfterError() {
        if (errorText != null && link != null) {
            stopLink()
            p2p?.refresh()
        }
    }

    /** Queue files for sending. Their size/name are read on a worker thread, then they are sent in order. */
    fun enqueue(uris: List<Uri>) = enqueueItems(uris.map { SendItem(it) })

    /** Like [enqueue], but every file may carry the path the receiver should use (a folder, an app's APKs). */
    fun enqueueItems(items: List<SendItem>) {
        if (mutableState.value.role == Role.NONE || items.isEmpty()) {
            return
        }
        lastPicked = items.distinct()
        worker.execute { queueNow(lastPicked) }
    }

    private var lastPicked: List<SendItem> = emptyList()

    /** The files picked last, once more: for handing the same files to the next phone. */
    fun sendAgain() {
        if (lastPicked.isEmpty()) {
            postMessage(app.getString(R.string.nothing_to_resend))
        } else {
            enqueueItems(lastPicked)
        }
    }

    /**
     * Sends a whole folder (a tree Uri from the system folder picker). The folder is listed on the worker
     * thread; the receiver gets the same folders and files under Downloads/WifiP2P.
     */
    fun enqueueFolder(tree: Uri) {
        if (mutableState.value.role == Role.NONE) {
            return
        }
        postMessage(app.getString(R.string.msg_folder_reading))
        worker.execute {
            val scan = try {
                FolderWalker.scan(app, tree)
            } catch (e: Exception) {
                postMessage(app.getString(R.string.msg_folder_failed, describeError(e)))
                return@execute
            }
            if (scan.items.isEmpty()) {
                postMessage(app.getString(R.string.msg_folder_empty, scan.rootName))
                return@execute
            }
            postMessage(
                if (scan.truncated) {
                    app.getString(R.string.msg_folder_truncated, scan.items.size)
                } else {
                    app.getString(R.string.msg_folder_queued, scan.rootName, scan.items.size)
                }
            )
            queueNow(scan.items)
        }
    }

    /** Runs on the worker thread. */
    private fun queueNow(unique: List<SendItem>) {
        val sources = ArrayList<SendSource>()
        val ids = ArrayList<Long>()
        val items = ArrayList<TransferItem>()
        val entries = ArrayList<OutgoingEntry>()
        // Connected: the files belong to this phone from now on. Not connected: they belong to nobody yet and
        // wait for the first phone that connects (the user can pick files at any time).
        val connected = link != null && sendReady && sessionPeerKey.isNotEmpty()
        val ownerKey = if (connected) sessionPeerKey else ""
        val ownerName = if (connected) sessionPeer.orEmpty() else ""
        // Each file costs a few calls to the content provider (name, size, a fingerprint of its two ends). One after the
        // other they kept a folder of a thousand photos waiting for seconds before the first byte; four at a time, in the
        // same order, they do not.
        val stripLocation = Settings.stripLocation(app)
        val prepared: List<java.util.concurrent.Future<SendSource>>? = if (unique.size >= PARALLEL_PREPARE_FROM) {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(PREPARE_THREADS)
            try {
                unique.map { item ->
                    pool.submit<SendSource> {
                        UriSendSource.takePersistable(app, item.uri)
                        UriSendSource.create(app, item.uri, null, item.name)
                    }
                }
            } finally {
                pool.shutdown() // the tasks already submitted still run
            }
        } else {
            null
        }
        for ((position, item) in unique.withIndex()) {
            val uri = item.uri
            try {
                val raw = if (prepared != null) {
                    try {
                        prepared[position].get()
                    } catch (e: java.util.concurrent.ExecutionException) {
                        throw e.cause ?: e
                    }
                } else {
                    UriSendSource.takePersistable(app, uri)
                    UriSendSource.create(app, uri, null, item.name)
                }
                // "do not send where it was taken": a JPEG goes with its GPS bytes zeroed, same size, nothing copied
                val source = LocationPrivacy.wrap(raw, stripLocation)
                val id = itemIds.getAndIncrement()
                synchronized(lock) {
                    refsById[id] = OutgoingRef(uri, source, ownerKey, ownerName)
                    itemIdByKey[source.key] = id
                    if (connected) {
                        inFlightKeys.add(source.key)
                    }
                }
                sources.add(source)
                ids.add(id)
                items.add(
                    TransferItem(
                        id, source.name, source.size, Direction.OUT, FileState.QUEUED,
                        if (connected) null else app.getString(R.string.msg_waiting_connection)
                    )
                )
                entries.add(
                    OutgoingEntry(
                        source.key, uri.toString(), source.name, source.size, source.lastModified,
                        FileState.QUEUED, "", 0, ownerKey, ownerName
                    )
                )
            } catch (e: Exception) {
                items.add(
                    TransferItem(
                        itemIds.getAndIncrement(), item.name ?: uri.lastPathSegment ?: "?", 0,
                        Direction.OUT, FileState.FAILED, describeError(e)
                    )
                )
            }
        }
        if (items.isEmpty()) {
            return
        }
        // recorded (with one write, a folder can hold thousands of files) before anything is sent:
        // a file that is not finished survives an app restart
        ledger.putAll(entries)
        addItems(items)
        if (sources.isEmpty() || !connected) {
            return // they stay QUEUED and are sent when a phone connects
        }
        val runner = link
        synchronized(lock) { pendingBatches.addLast(ids) }
        if (runner == null || !runner.send(sources)) {
            synchronized(lock) {
                pendingBatches.remove(ids)
                sources.forEach { inFlightKeys.remove(it.key) }
            }
            // the channel went down in the meantime: still queued, sent when it is back
            ids.forEach { id ->
                updateItem(id) { it.copy(state = FileState.QUEUED, message = app.getString(R.string.msg_waiting_connection)) }
            }
        }
    }

    /**
     * Sends [text] (a note, a link, a copied paragraph) to the connected phone as a tiny file: no question is asked on
     * either side, and the other phone can put it on its clipboard by itself. Only while connected - text has no
     * "waiting" list, an old note arriving later would only confuse.
     */
    /** The connected phone, as chat messages are filed; "" while nobody is connected. */
    val chatPeer: String
        get() = if (sendReady) sessionPeerKey else ""

    /** A file keeps the chat place it got when it was first sent: the finished file replaces its row. */
    private fun chatFile(out: Boolean, id: String, name: String, location: String, size: Long) {
        val pending = ChatStore.fileText(name, "pending:$size")
        ChatStore.edit(app) { list ->
            val done = ChatStore.Msg(id, sessionPeerKey, out, ChatStore.fileText(name, location), System.currentTimeMillis(), true)
            val i = list.indexOfLast { it.peer == sessionPeerKey && it.out == out && it.text == pending }
            if (i >= 0) list[i] = done.copy(time = list[i].time) else list.add(done)
        }
    }

    fun sendText(text: String) {
        if (mutableState.value.role == Role.NONE || TextShare.encode(text) == null) {
            return
        }
        worker.execute { queueTextNow(text) }
    }

    private fun queueTextNow(text: String) {
        val runner = link
        if (runner == null || !sendReady || sessionPeerKey.isEmpty()) {
            postMessage(app.getString(R.string.msg_text_needs_connection))
            return
        }
        val source = TextSendSource(text, System.currentTimeMillis())
        // while files are going out, a text would wait behind them: send it on the note connection
        // (any file still waiting or moving, also in the gap between two files)
        val filesGoing = mutableState.value.items.any {
            it.direction == Direction.OUT && it.preview == null && (it.state == FileState.QUEUED || it.state == FileState.ACTIVE)
        }
        if ((filesGoing || text == stopCommand) && runner.sendNote("M${source.key}\n$text")) {
            if (!text.startsWith("::wfp-")) {
                ChatStore.add(app, ChatStore.Msg(source.key, sessionPeerKey, true, source.sentText, System.currentTimeMillis(), false))
            }
            return
        }
        val id = itemIds.getAndIncrement()
        synchronized(lock) {
            refsById[id] = OutgoingRef(TEXT_URI, source, sessionPeerKey, sessionPeer.orEmpty())
            itemIdByKey[source.key] = id
            inFlightKeys.add(source.key)
            pendingBatches.addLast(listOf(id))
        }
        addItems(
            listOf(
                TransferItem(
                    id, source.name, source.size, Direction.OUT, FileState.QUEUED,
                    preview = TextShare.snippet(source.sentText)
                )
            )
        )
        if (!source.sentText.startsWith("::wfp-")) {
            ChatStore.add(app, ChatStore.Msg(source.key, sessionPeerKey, true, source.sentText, System.currentTimeMillis(), false))
        }
        if (!runner.send(listOf<SendSource>(source))) {
            synchronized(lock) {
                pendingBatches.remove(listOf(id))
                inFlightKeys.remove(source.key)
            }
            updateItem(id) { it.copy(state = FileState.FAILED, message = app.getString(R.string.msg_text_needs_connection)) }
            ChatStore.retag(app, source.key)
        }
    }

    /** Settings: forget every remembered phone (they need a QR code again). */
    fun forgetPhones() {
        worker.execute { phones.forgetAll() }
        nearbySeen.clear()
        main.post { publishNearby() }
    }

    /** Puts a received text back on the clipboard (tap on its row). */
    fun copyReceivedText(location: String) {
        worker.execute {
            val text = readSmall(location)?.let { TextShare.decode(it) }
            if (text.isNullOrBlank()) {
                return@execute
            }
            main.post { copyToClipboard(text) }
            postMessage(
                app.getString(
                    if (TextShare.kindOf(text) == TextShare.Kind.LINK) R.string.msg_link_copied else R.string.msg_text_copied
                )
            )
        }
    }

    private fun copyToClipboard(text: String) {
        try {
            app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("WifiP2P", text))
        } catch (_: Exception) {
            // a clipboard that refuses (some vendor builds) is not worth an error: the file is saved anyway
        }
    }

    /** At most [TextShare.MAX_BYTES] of a stored file; null when it cannot be read. */
    private fun readSmall(location: String): ByteArray? {
        return try {
            val uri = Uri.parse(location)
            val stream = when (uri.scheme) {
                null -> java.io.FileInputStream(java.io.File(location))
                "file" -> java.io.FileInputStream(java.io.File(uri.path ?: return null))
                else -> app.contentResolver.openInputStream(uri) ?: return null
            }
            stream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                while (out.size() < TextShare.MAX_BYTES) {
                    val n = input.read(buffer, 0, minOf(buffer.size, TextShare.MAX_BYTES - out.size()))
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            }
        } catch (_: Exception) {
            null
        }
    }

    /** A text that was just received: show its first line in the list and, when the user wants, copy it. */
    private fun handleReceivedText(id: Long, location: String) {
        val text = readSmall(location)?.let { TextShare.decode(it) }
        if (text.isNullOrBlank()) {
            return
        }
        if (text.startsWith("::wfp-drop:") || text.startsWith("::wfp-go:")) {
            mutableState.update { s -> s.copy(items = s.items.filter { it.id != id }) }
            main.post { fileCommand(text) }
            return
        }
        if (text.startsWith(stopCommand)) { // the receiver pressed cancel
            mutableState.update { s -> s.copy(items = s.items.filter { it.id != id }) }
            main.post { stopCurrent() }
            return
        }
        if (ChatStore.obey(app, sessionPeerKey, text)) {
            mutableState.update { s -> s.copy(items = s.items.filter { it.id != id }) }
            return
        }
        ChatStore.add(app, ChatStore.Msg("in$id-${System.currentTimeMillis()}", sessionPeerKey, false, text, System.currentTimeMillis(), true))
        mutableState.update { s -> s.copy(items = s.items.filter { it.id != id }) }
        postMessage(app.getString(R.string.chat_new, sessionPeer?.toString().orEmpty()))
    }

    /** Stops what this phone is sending. Unfinished files stay resumable on both phones. */
    private val stopCommand = "::wfp-stop:"
    private val carryOn = HashSet<String>()

    /** Stops only the file on its way: the ones behind it continue as soon as the channel is back. */
    fun stopCurrent() {
        if (mutableState.value.activeOut == null) return
        val rest = mutableState.value.items.filter { it.direction == Direction.OUT && it.state == FileState.QUEUED }
        synchronized(lock) { rest.forEach { item -> refsById[item.id]?.let { carryOn.add(it.source.key) } } }
        cancelOut()
    }

    /** "M<key>\n<text>" is a message, "A<key>" says it arrived. */
    private fun handleNote(note: String) {
        if (note.startsWith("A")) {
            ChatStore.markSent(app, note.drop(1))
            return
        }
        val key = note.drop(1).substringBefore('\n')
        val text = note.substringAfter('\n')
        if (text == stopCommand) {
            stopCurrent()
        } else if (!fileCommand(text) && !ChatStore.obey(app, sessionPeerKey, text)) {
            ChatStore.add(app, ChatStore.Msg("note$key", sessionPeerKey, false, text, System.currentTimeMillis(), true))
        }
        worker.execute { link?.sendNote("A$key") }
    }

    fun cancelOut() {
        cancelOutRequested = true
        link?.cancelSending()
    }

    /** Stops what this phone is receiving. The partial data is kept until it is resumed or cleaned. */
    fun cancelIn() {
        cancelInRequested = true
        // tell the sender first: a bare disconnect looks like a broken link, and it sends the file again
        val stopping = mutableState.value.activeIn?.itemId
        sendText(stopCommand)
        main.postDelayed({ if (cancelInRequested && mutableState.value.activeIn?.itemId == stopping) link?.cancelReceiving() }, 3_000)
    }

    /** Takes one file that has not started yet out of the queue. */
    fun cancelQueued(id: Long) {
        val item = mutableState.value.items.firstOrNull { it.id == id } ?: return
        if (item.direction != Direction.OUT || item.state != FileState.QUEUED) return
        val ref = synchronized(lock) { refsById[id] } ?: return
        SkippedSends.add(ref.source)
        updateItem(id) { it.copy(state = FileState.CANCELLED, message = app.getString(R.string.msg_cancelled)) }
    }

    /** Sends the messages that were typed while this phone was away. */
    private val chatFlush = Runnable {
        val peer = chatPeer
        if (peer.isNotEmpty()) {
            val waiting = ChatStore.all(app).filter { it.peer == peer && it.out && !it.sent && it.id.startsWith("wait") }
            if (waiting.isNotEmpty()) {
                ChatStore.edit(app) { it.removeAll(waiting.toSet()) }
                waiting.forEach { sendText(it.text) }
            }
        }
    }

    /** Sends the messages that wait for this phone, right now. */
    fun flushChat() {
        main.post(chatFlush)
    }

    fun resumeItem(id: Long) {
        val ref = synchronized(lock) { refsById[id] } ?: return
        resume(ref.source.key)
    }

    /** Gives up on a file: it will not be sent again by itself. */
    fun cancelItem(id: Long) {
        val item = mutableState.value.items.firstOrNull { it.id == id } ?: return
        val ref = synchronized(lock) { refsById[id] } ?: return
        if (item.state == FileState.ACTIVE) cancelOut()
        clean(ref.source.key)
        updateItem(id) { it.copy(state = FileState.CANCELLED, message = app.getString(R.string.msg_cancelled)) }
    }

    fun clearFinished() {
        mutableState.update { s -> s.copy(items = s.items.filter { !it.isFinished }) }
    }

    /** Sends an unfinished outgoing file again, from where it stopped. Waits for the connection if needed. */
    fun resume(key: String) {
        worker.execute {
            val entry = ledger.get(key) ?: return@execute
            startResume(listOf(entry))
        }
    }

    /** Forgets an unfinished outgoing file (and releases the access it was given). */
    fun clean(key: String) {
        worker.execute {
            val removed = ledger.remove(key)
            removed?.let { UriSendSource.releasePersistable(app, Uri.parse(it.uri)) }
            synchronized(lock) {
                waitingResume.remove(key)
            }
        }
    }

    /** Deletes the partial data of a file received here. */
    fun cleanIncoming(key: String) {
        worker.execute {
            incoming.discard(key)
        }
    }

    fun clearHistory() {
        worker.execute {
            history.clear()
        }
    }

    /** Loads the unfinished files and the history. [onLoaded] runs on the main thread. */
    fun loadRecords(onLoaded: (Records) -> Unit) {
        worker.execute {
            val rows = ArrayList<UnfinishedRow>()
            val currentPeer = sessionPeerKey
            for (e in ledger.all()) {
                rows.add(
                    UnfinishedRow(
                        e.key, e.name, e.size, 0, true, e.state, e.reason, e.updatedAt,
                        peerName = e.peerName,
                        waitingForAnyPhone = Outbox.isWaitingForAnyPhone(e),
                        ownedByOtherPhone = currentPeer.isNotEmpty() && Outbox.belongsToOther(e, currentPeer)
                    )
                )
            }
            for (p in incoming.partials()) {
                rows.add(UnfinishedRow(p.key, p.name, p.size, p.stored, false, FileState.INTERRUPTED, "", p.updatedAt))
            }
            val records = Records(rows.sortedByDescending { it.updatedAt }, history.list())
            main.post { onLoaded(records) }
        }
    }

    /**
     * Removes unfinished transfers that were not touched for five days. This runs when the app is opened
     * (not in the background). [onDone] runs on the main thread.
     */
    fun purgeExpired(onDone: (PurgeResult) -> Unit) {
        worker.execute {
            val expiredOutgoing = ledger.purgeOlderThan(EXPIRY_MS)
            expiredOutgoing.forEach { UriSendSource.releasePersistable(app, Uri.parse(it.uri)) }
            val expiredIncoming = incoming.purgeOlderThan(EXPIRY_MS)
            main.post { onDone(PurgeResult(expiredOutgoing.size, expiredIncoming)) }
        }
    }

    private fun pendingShareCount(): Int = synchronized(lock) { pendingShare.size }

    /** A text or link from the Share sheet: waits for the connection (at most a few), then goes like "Send text". */
    fun addPendingText(text: String) {
        if (TextShare.encode(text) == null) {
            return
        }
        synchronized(lock) {
            if (pendingTexts.size >= MAX_PENDING_TEXTS) pendingTexts.removeAt(0)
            pendingTexts.add(text)
        }
        if (sendReady) {
            flushPendingShare()
        }
    }

    private fun flushPendingShare() {
        val texts = synchronized(lock) {
            val copy = ArrayList(pendingTexts)
            pendingTexts.clear()
            copy
        }
        texts.forEach { sendText(it) }
        val files = synchronized(lock) {
            val copy = pendingShare
            pendingShare = emptyList()
            copy
        }
        mutableState.update { it.copy(pendingShare = 0) }
        if (files.isNotEmpty()) {
            enqueue(files)
        }
    }

    // =============================================================================================
    // Resumable outgoing files
    // =============================================================================================

    /** Sends the given unfinished files again. Runs on the worker thread. */
    private fun startResume(entries: List<OutgoingEntry>) {
        val runner = link
        if (runner == null || !sendReady) {
            synchronized(lock) { entries.forEach { waitingResume.add(it.key) } }
            postMessage(app.getString(R.string.msg_resume_waiting))
            return
        }
        val sources = ArrayList<SendSource>()
        val ids = ArrayList<Long>()
        val newItems = ArrayList<TransferItem>()
        val bound = ArrayList<OutgoingEntry>()
        val ownerKey = sessionPeerKey
        val ownerName = sessionPeer.orEmpty()
        for (entry in entries) {
            val alreadyGoing = synchronized(lock) { !inFlightKeys.add(entry.key) }
            if (alreadyGoing) {
                continue
            }
            try {
                val uri = Uri.parse(entry.uri)
                val source = UriSendSource.create(app, uri, entry.key, entry.name)
                val existing = synchronized(lock) { itemIdByKey[entry.key] }
                val id = existing ?: itemIds.getAndIncrement()
                synchronized(lock) {
                    refsById[id] = OutgoingRef(uri, source, ownerKey, ownerName)
                    itemIdByKey[entry.key] = id
                    waitingResume.remove(entry.key)
                }
                sources.add(source)
                ids.add(id)
                bound.add(entry.copy(peerKey = ownerKey, peerName = ownerName, state = FileState.QUEUED))
                if (existing != null) {
                    updateItem(id) { it.copy(state = FileState.QUEUED, message = null) }
                } else {
                    newItems.add(TransferItem(id, entry.name, entry.size, Direction.OUT, FileState.QUEUED))
                }
            } catch (e: Exception) {
                synchronized(lock) { inFlightKeys.remove(entry.key) }
                ledger.put(
                    entry.copy(
                        state = FileState.FAILED,
                        reason = app.getString(R.string.msg_source_gone, describeError(e))
                    )
                )
            }
        }
        if (sources.isEmpty()) {
            return
        }
        // from now on the files belong to the phone they are sent to
        ledger.putAll(bound)
        addItems(newItems)
        synchronized(lock) { pendingBatches.addLast(ids) }
        if (!runner.send(sources)) {
            synchronized(lock) {
                pendingBatches.remove(ids)
                sources.forEach {
                    inFlightKeys.remove(it.key)
                    waitingResume.add(it.key)
                }
            }
            ids.forEach { id -> updateItem(id) { it.copy(state = FileState.INTERRUPTED) } }
        }
    }

    /**
     * Called when the send channel is (again) ready. Sends what belongs to the connected phone and what was
     * picked while nothing was connected. Files of ANOTHER phone are left alone: they wait for that phone, or
     * for a tap on "Send to this phone".
     */
    private fun resumeAfterReconnect() {
        worker.execute {
            val peer = sessionPeerKey
            val wanted = synchronized(lock) { waitingResume.toSet() }
            val all = ledger.all()
            val carry = synchronized(lock) { carryOn.toSet().also { carryOn.clear() } }
            val entries = (Outbox.autoSend(all, peer, wanted) + all.filter { it.key in carry }).distinctBy { it.key }
                .filter { it.state != FileState.INTERRUPTED || it.key in wanted || it.key in carry }
            val others = all.filter {
                Outbox.belongsToOther(it, peer) && (it.state == FileState.INTERRUPTED || it.state == FileState.QUEUED)
            }
            if (others.isNotEmpty()) {
                val note = peer + ":" + others.size
                if (note != lastOthersNote) {
                    lastOthersNote = note
                    val owner = others.first().peerName.ifBlank { app.getString(R.string.unknown_device) }
                    postMessage(app.getString(R.string.msg_other_phone_files, others.size, owner))
                }
            }
            startResume(entries)
        }
    }

    /** Records a finished outgoing file: DONE clears it, anything else keeps it resumable, and history gets it. */
    private fun onOutgoingFinished(id: Long, name: String, state: FileState, message: String?, location: String?) {
        val ref = synchronized(lock) { refsById[id] } ?: return
        if (ref.uri != TEXT_URI && state == FileState.DONE && '/' !in name) {
            chatFile(out = true, id = "out$id-${System.currentTimeMillis()}", name = name, location = ref.uri.toString(), size = mutableState.value.items.firstOrNull { it.id == id }?.size ?: -1L)
        }
        if (ref.uri == TEXT_URI && (state == FileState.FAILED || state == FileState.INTERRUPTED)) {
            // a message that did not get through goes back to waiting and is tried again
            ChatStore.retag(app, ref.source.key)
            main.postDelayed(chatFlush, 3_000)
        }
        if (ref.uri == TEXT_URI && state == FileState.DONE) {
            ChatStore.markSent(app, ref.source.key)
            mutableState.update { s -> s.copy(items = s.items.filterNot { it.id == id }) }
        }
        val peer = sessionPeer ?: ""
        worker.execute {
            val key = ref.source.key
            val isText = ref.uri == TEXT_URI
            synchronized(lock) { inFlightKeys.remove(key) }
            when (state) {
                FileState.DONE -> {
                    ledger.remove(key)
                    if (!isText) UriSendSource.releasePersistable(app, ref.uri)
                    synchronized(lock) { waitingResume.remove(key) }
                }

                FileState.QUEUED, FileState.ACTIVE -> Unit
                else -> if (!isText && "${ref.source.size}:${ref.source.name}" !in dropped) ledger.put(
                    OutgoingEntry(
                        key = key,
                        uri = ref.uri.toString(),
                        name = ref.source.name,
                        size = ref.source.size,
                        lastModified = ref.source.lastModified,
                        state = state,
                        reason = message.orEmpty(),
                        updatedAt = 0,
                        peerKey = ref.peerKey,
                        peerName = ref.peerName
                    )
                )
            }
            if (state == FileState.DONE) history.add(
                HistoryEntry(
                    time = System.currentTimeMillis(), outgoing = true, peer = peer, name = name,
                    size = ref.source.size, state = state, location = location ?: if (isText) "" else ref.uri.toString(),
                    reason = message.orEmpty()
                )
            )
        }
    }

    // =============================================================================================
    // Wi-Fi Direct
    // =============================================================================================

    private val p2pListener = object : P2pController.Listener {

        override fun onP2pStateChanged(enabled: Boolean) {
            p2pEnabled = enabled
            if (!enabled) {
                cancelConnectTimeout()
                stopLink()
                joiner?.leave()
                joiner = null
                resetJoinFacts()
                groupFormed = false
                creatingGroup = false
                lastInfo = null
                lastGroup = null
                abortAll(null)
                mutableState.update {
                    it.copy(peers = emptyList(), discovering = false, qr = null, qrUnavailable = false)
                }
            } else {
                errorText = null
                groupAttempts = 0 // Wi-Fi was switched off/on: a fresh start, as the error text suggests
                p2p?.refresh()
                if (mutableState.value.role == Role.HOST) {
                    ensureHostGroup()
                }
            }
            publish()
        }

        override fun onThisDevice(name: String, address: String) {
            if (name.isNotBlank()) {
                mutableState.update { it.copy(selfName = name) }
                updateQr()
            }
        }

        override fun onPeers(peers: List<P2pPeer>) {
            val sorted = peers.sortedWith(
                compareBy<P2pPeer>({ it.status != WifiP2pDevice.AVAILABLE }, { it.name.lowercase() })
            )
            mutableState.update { it.copy(peers = sorted) }
            // Android 9 and older: the phone named in the QR code is connected to automatically.
            val wantedName = pendingPeerName
            if (wantedName != null && connectingTo == null && sessionPeer == null) {
                sorted.firstOrNull { it.name == wantedName && it.status == WifiP2pDevice.AVAILABLE }?.let {
                    pendingPeerName = null
                    connectTo(it)
                }
            }
            // Join side, the connection was lost: reconnect to the same device by itself.
            val wanted = lastPeerAddress
            if (mutableState.value.role == Role.JOIN && wanted != null && !groupFormed && connectingTo == null &&
                sessionPeer == null && autoReconnectAttempts < MAX_AUTO_RECONNECTS
            ) {
                sorted.firstOrNull { it.address == wanted && it.status == WifiP2pDevice.AVAILABLE }?.let {
                    autoReconnectAttempts++
                    connectTo(it)
                }
            }
        }

        override fun onDiscovery(active: Boolean) {
            mutableState.update { it.copy(discovering = active) }
        }

        override fun onConnectionInfo(info: WifiP2pInfo?) {
            handleConnectionInfo(info)
        }

        override fun onGroupInfo(group: WifiP2pGroup?) {
            lastGroup = group
            updateQr()
        }

        override fun onChannelLost() {
            publish()
        }
    }

    private fun handleConnectionInfo(info: WifiP2pInfo?) {
        val role = mutableState.value.role
        if (role == Role.NONE) {
            return
        }
        if (lanMode) {
            return // same-network mode: a Wi-Fi Direct group must not start a second link
        }
        lastInfo = info
        if (info == null) {
            groupFormed = false
            // Android reports "no group" for moments that do not mean the phones are apart. Tearing the link down
            // here made a working connection drop, and rebuilding the group changed the QR code. The group is
            // only rebuilt when it stays gone.
            updateQr()
            if (role == Role.HOST && !creatingGroup) {
                scheduleEnsureGroup(GROUP_GONE_DELAY_MS)
            }
            if (role == Role.JOIN && lastPeerAddress != null && linkSource != LinkSource.QR && sessionPeer == null) {
                // the group went away: search again, the previous device is reconnected when it shows up
                main.postDelayed({ if (!groupFormed && sessionPeer == null) discoverPeers() }, 2_000)
            }
            publish()
            return
        }
        groupFormed = true
        groupAttempts = 0
        cancelConnectTimeout()
        errorText = null
        if (linkSource != LinkSource.QR && !joiningQr) {
            connectingTo = null
            startLinkFor(info)
        }
        updateQr()
        publish()
    }

    /** Host: build the QR code as soon as group and connection details are known. */
    /** The host's group state, as decided by the band planner. */
    private val bandPlanner = HostBandPlanner { Nonces.create() }

    /** Called by the "Low band QR" button: a 2.4 GHz group with a new QR code. */
    fun requestLowBand() {
        if (mutableState.value.role != Role.HOST) {
            return
        }
        runHostEffects(bandPlanner.onLowBandRequested())
    }

    private fun updateQr() {
        if (mutableState.value.role != Role.HOST || lanMode) {
            return
        }
        val info = lastInfo
        val group = lastGroup
        val ready = bandPlanner.phase as? HostPhase.Ready
        if (info == null || !info.isGroupOwner || group == null || ready == null || p2p?.fixedNetwork != null) {
            mutableState.update { it.copy(qr = null, qrUnavailable = false) }
            return
        }
        val ssid = group.networkName
        val passphrase = group.passphrase
        val address = info.groupOwnerAddress?.hostAddress
        if (ssid.isNullOrBlank() || passphrase.isNullOrBlank() || address.isNullOrBlank()) {
            mutableState.update { it.copy(qr = null, qrUnavailable = true) }
            return
        }
        val payload = ConnectCode(
            ssid,
            passphrase,
            address,
            Protocol.PORT,
            mutableState.value.selfName,
            band = ready.band,
            hostFiveGhz = DeviceCaps.supportsFiveGhz(app),
            nonce = ready.nonce
        ).encode()
        if (ConnectCode.parse(payload) == null) {
            // e.g. an unusual group address: the scanner would reject it, so do not show a useless code
            mutableState.update { it.copy(qr = null, qrUnavailable = true) }
            return
        }
        // from now on only a code of the current nonce is accepted
        link?.accessToken = ready.nonce
        mutableState.update {
            it.copy(
                qr = QrInfo(payload, ssid, ready.band, noteText(ready.note)),
                qrUnavailable = false,
                fiveGhz = ready.band == Band.FIVE_GHZ,
                hostBusy = null
            )
        }
    }

    private fun ensureHostGroup() {
        if (p2p == null || mutableState.value.role != Role.HOST || p2pEnabled != true || groupFormed || creatingGroup ||
            lastGroup != null) {
            return
        }
        if (groupAttempts >= MAX_GROUP_ATTEMPTS) {
            errorText = app.getString(R.string.error_group_failed)
            publish()
            return
        }
        groupAttempts++
        errorText = null
        main.removeCallbacks(groupWatchdog)
        main.postDelayed(groupWatchdog, GROUP_TIMEOUT_MS)
        runHostEffects(bandPlanner.start(hostFiveGhz = DeviceCaps.supportsFiveGhz(app), wantFive = mutableState.value.fastMode))
    }

    /** Carries out what the band planner decided. Every answer of the Wi-Fi Direct system goes back to the planner. */
    private fun runHostEffects(effects: List<HostEffect>) {
        val controller = p2p
        if (controller != null) {
            for (effect in effects) {
                when (effect) {
                    is HostEffect.CreateGroup -> controller.createGroup(effect.band) { result ->
                        runHostEffects(bandPlanner.onGroupCreated(effect.epoch, result.ok, result.band, result.reason))
                    }

                    is HostEffect.RemoveGroup -> controller.removeGroup {
                        runHostEffects(bandPlanner.onGroupRemoved(effect.epoch))
                    }

                    HostEffect.ShowQr -> updateQr()

                    is HostEffect.ShowStatus -> {
                        mutableState.update { it.copy(hostBusy = statusText(effect.status)) }
                        if (effect.status == HostStatus.FAILED) {
                            scheduleEnsureGroup(1_500)
                        }
                    }
                }
            }
        }
        creatingGroup = bandPlanner.busy
        publish()
    }

    private fun statusText(status: HostStatus): String = app.getString(
        when (status) {
            HostStatus.CREATING -> R.string.host_creating
            HostStatus.REMOVING -> R.string.host_removing
            HostStatus.FIVE_FAILED_USING_TWO -> R.string.host_note_five_failed
            HostStatus.FAILED -> R.string.error_group_failed
        }
    )

    private fun noteText(note: BandNote): String? = when (note) {
        BandNote.NONE -> null
        BandNote.HOST_NO_FIVE -> app.getString(R.string.host_note_no_five)
        BandNote.FIVE_FAILED -> app.getString(R.string.host_note_five_failed)
        BandNote.LOW_BAND_BY_HOST -> app.getString(R.string.host_note_low_band)
    }

    private fun scheduleEnsureGroup(delayMs: Long) {
        main.removeCallbacks(ensureGroupRunnable)
        main.postDelayed(ensureGroupRunnable, delayMs)
    }

    private fun scheduleConnectTimeout() {
        cancelConnectTimeout()
        val runnable = Runnable {
            if (!groupFormed && connectingTo != null) {
                connectingTo = null
                joinMethod = JoinMethod.NONE
                p2p?.disconnect()
                postMessage(app.getString(R.string.msg_connect_timeout) + " " + app.getString(R.string.msg_try_qr_instead))
                publish()
            }
        }
        connectTimeout = runnable
        main.postDelayed(runnable, CONNECT_TIMEOUT_MS)
    }

    private fun cancelConnectTimeout() {
        connectTimeout?.let { main.removeCallbacks(it) }
        connectTimeout = null
    }

    private fun reasonText(reason: Int): String {
        return app.getString(
            when (reason) {
                WifiP2pManager.P2P_UNSUPPORTED -> R.string.p2p_error_unsupported
                WifiP2pManager.BUSY -> R.string.p2p_error_busy
                else -> R.string.p2p_error_generic
            }
        )
    }

    // =============================================================================================
    // Link (two TCP connections on top of the Wi-Fi connection)
    // =============================================================================================

    private fun startLinkFor(info: WifiP2pInfo) {
        val owner = info.isGroupOwner
        val host = info.groupOwnerAddress?.hostAddress
        if (!owner && host == null) {
            return
        }
        startLink(
            host = owner, address = host, key = if (owner) "host" else "guest:$host", source = LinkSource.P2P
        )
    }

    private fun startLink(
        host: Boolean, address: String?, key: String, source: LinkSource, lanNonce: String? = null,
        security: LinkSecurity? = null, trusted: PhoneBook.Phone? = null, peerPin: String? = null
    ) {
        if (link != null && key == linkKey) {
            return
        }
        stopLink()
        linkPeerPin = peerPin
        val name = mutableState.value.selfName.ifBlank { Build.MODEL ?: "Android" }
        // Turbo: big files over several connections, and over a USB cable when it is a network. A phone with turbo
        // off tells the other one so in its HELLO, and both stay on one connection.
        val turbo = Settings.turbo(app)
        val linkTuning = tuning.copy(maxLanes = if (turbo) 4 else 1)
        val lanes = if (turbo) {
            val dialer = AndroidLaneDialer(app)
            LaneSupport(
                LaneServer(linkTuning, security),
                if (security != null) SecureLaneDialer(dialer, security) else dialer,
                UsbLocalEndpoints()
            ).also { support ->
                support.onStripe = { info -> mutableState.update { it.copy(lanes = info, laneReport = if (info != null) null else it.laneReport) } }
                support.onReport = { report ->
                    val text = formatReport(report)
                    Diag.log("LANES", text)
                    mutableState.update { it.copy(laneReport = text) }
                }
            }
        } else {
            null
        }
        val runner = DuplexLink(name, linkTuning, incoming, outEvents, inEvents, linkListener, Settings.deviceId(app), lanes)
        runner.onNote = { note -> main.post { handleNote(note) } }
        runner.security = security
        Diag.log("LINK", "start host=$host source=$source secure=${security != null} trusted=${trusted != null} turbo=${lanes != null}")
        mutableState.update { it.copy(secure = security != null) }
        link = runner
        linkKey = key
        linkSource = source
        main.removeCallbacks(usbWatch)
        main.post(usbWatch)
        if (host || address == null) {
            // On a network anybody can join, the token is the only protection: it must be set BEFORE listening, and
            // a guest without it is refused (strict). In a Wi-Fi Direct group the invitation already vouched for the guest.
            runner.accessToken = lanNonce ?: (bandPlanner.phase as? HostPhase.Ready)?.nonce
            runner.strictToken = lanNonce != null
            hostSide = true
            linkNonce = runner.accessToken?.takeIf { it.isNotEmpty() }
            if (Settings.rememberPhones(app)) {
                // a remembered phone may come without the QR code, with a proof made from the secret of its first visit
                runner.trustedCheck = { token -> TrustedAuth.verifyOnce(token, phones, System.currentTimeMillis()) != null }
            }
            runner.startHost(Protocol.PORT)
        } else {
            hostSide = false
            if (trusted != null) {
                val secret = trusted.secret
                val myId = Settings.deviceId(app)
                runner.guestTokenSource = { TrustedAuth.token(secret, myId, System.currentTimeMillis()) }
                linkNonce = null
            } else {
                runner.guestToken = lanNonce ?: if (source == LinkSource.QR) qrTarget?.nonce.orEmpty() else ""
                linkNonce = runner.guestToken.takeIf { it.isNotEmpty() }
            }
            runner.startGuest(address, Protocol.PORT)
        }
    }

    /** "main 18.2 - lane 1 21.0 - USB 64.3": the speed each connection of the last big file averaged, in MB/s. */
    private fun formatReport(report: StripeReport): String {
        val speeds = report.megabytesPerSecond()
        val parts = report.lanes.mapIndexed { i, lane ->
            val label = when {
                i == 0 -> app.getString(R.string.turbo_lane_main)
                lane.kind == LaneKind.USB -> app.getString(R.string.turbo_lane_usb)
                else -> app.getString(R.string.turbo_lane_n, i)
            }
            String.format(java.util.Locale.US, "%s %.1f", label, speeds[i])
        }
        return app.getString(R.string.turbo_report, parts.joinToString(" \u00b7 "))
    }

    /** While a link exists, looks every few seconds at what the USB port is doing (for the hint on the screen). */
    private val usbWatch = object : Runnable {
        override fun run() {
            if (mutableState.value.role == Role.NONE) {
                return
            }
            val lan = lanMode
            worker.execute {
                val usb = try {
                    UsbCable.state(app)
                } catch (_: Exception) {
                    UsbState.NONE
                }
                // in same-network mode: the band and link rate of the Wi-Fi this phone is a client of
                val quality = if (lan) LinkQuality.read(app) else null
                mutableState.update {
                    if (it.usb == usb && it.link == quality) it else it.copy(usb = usb, link = quality)
                }
            }
            main.postDelayed(this, USB_WATCH_MS)
        }
    }

    /**
     * Link speed test: sends throw-away data over the connection and shows the speed, with no disk and no checksum in
     * the way. If a real file is much slower than this, the app is the limit; if it is about the same, the network is.
     */
    fun runLinkTest() {
        val l = link ?: return
        if (mutableState.value.linkTest == app.getString(R.string.linktest_running)) {
            return
        }
        mutableState.update { it.copy(linkTest = app.getString(R.string.linktest_running)) }
        val started = l.probe(LINK_TEST_BYTES) { result ->
            val text = if (result == null) {
                app.getString(R.string.linktest_failed)
            } else {
                app.getString(R.string.linktest_result, String.format(java.util.Locale.US, "%.1f", result.megabytesPerSecond))
            }
            Diag.log("LINKTEST", text)
            mutableState.update { it.copy(linkTest = text) }
        }
        if (!started) {
            mutableState.update { it.copy(linkTest = app.getString(R.string.linktest_unsupported)) }
        }
    }

    /** What to do next, for the state of the cable: the text for the screen when the cable cannot be used yet. */
    private fun usbHelp(state: UsbState): String = app.getString(
        when (state) {
            UsbState.NONE -> R.string.usb_help_none
            UsbState.CABLE -> R.string.usb_help_cable
            UsbState.HOST_PEER -> R.string.usb_help_host_peer
            UsbState.TETHER_ON -> R.string.usb_help_tether_on
            UsbState.NETWORK -> R.string.usb_help_network
        }
    )

    private fun stopLink() {
        stopBeacon()
        mutableState.update {
            if (it.lanes == null && it.usb == UsbState.NONE && it.laneReport == null && it.link == null && it.linkTest == null && !it.secure) it
            else it.copy(lanes = null, usb = UsbState.NONE, laneReport = null, link = null, linkTest = null, secure = false)
        }
        link?.stop()
        link = null
        linkKey = null
        linkSource = LinkSource.NONE
        sendReady = false
        receiveReady = false
        sessionPeer = null
        sessionPeerKey = ""
        wifip2p.ui.app.transfer.LaneTuner.link = sessionPeerKey + (if (lanMode) "/lan" else "/p2p")
    }

    private val linkListener = object : LinkListener {

        override fun onListening() {}

        override fun onStaleCode() {
            errorText = app.getString(R.string.msg_qr_expired)
            publish()
        }

        override fun onInternalError(error: Throwable) {
            android.util.Log.e("WifiP2P", "Recovered from an internal error, the connection was kept", error)
            Diag.crash("link", error)
        }

        override fun onChannel(direction: ChannelDirection, ready: Boolean, peerName: String?, peerId: String, detail: String?) {
            Diag.log("LINK", "$direction ${if (ready) "ready" else "closed"} peer=${peerName.orEmpty()} ${detail.orEmpty()}" +
                " secure=${mutableState.value.secure} lan=$lanMode")
            if (direction == ChannelDirection.SEND) {
                sendReady = ready
                if (ready) {
                    // this direction came back (maybe alone): messages that waited for it go now
                    main.removeCallbacks(chatFlush)
                    main.postDelayed(chatFlush, 800)
                }
            } else {
                receiveReady = ready
            }
            if (ready) {
                if (direction == ChannelDirection.SEND) {
                    cancelOutRequested = false
                } else {
                    cancelInRequested = false
                }
                if (sessionPeer == null) {
                    val peer = peerName?.takeIf { it.isNotBlank() } ?: app.getString(R.string.unknown_device)
                    sessionPeer = peer
                    sessionPeerKey = Outbox.peerKey(peerId, peer)
                    ChatStore.setName(app, sessionPeerKey, peer.toString())
                    main.removeCallbacks(chatFlush)
                    main.postDelayed(chatFlush, 1_500)
                    wifip2p.ui.app.transfer.LaneTuner.link = sessionPeerKey + (if (lanMode) "/lan" else "/p2p")
                    // on the host the link says which token the guest used; on the guest side it is the one it sent
                    rememberPeer(peerId, peer, link?.takeIf { hostSide }?.lastAcceptedToken)
                    errorText = null
                    joiningQr = false
                    connectingTo = null
                    joinMethod = JoinMethod.NONE
                    rejoinAttempts = 0
                    autoReconnectAttempts = 0
                    cancelConnectTimeout()
                    directTried.clear()
                    main.removeCallbacks(lobbyReturn)
                    quietRadios()
                    postMessage(app.getString(R.string.msg_connected_to, peer))
                }
                if (direction == ChannelDirection.SEND) {
                    flushPendingShare()
                    resumeAfterReconnect()
                }
            } else {
                if (direction == ChannelDirection.SEND) {
                    abortOut(detail)
                } else {
                    abortIn(detail)
                }
                if (!sendReady && !receiveReady) {
                    val wasConnected = sessionPeer != null
                    sessionPeer = null
                    sessionPeerKey = ""
                    wifip2p.ui.app.transfer.LaneTuner.link = sessionPeerKey + (if (lanMode) "/lan" else "/p2p")
                    if (wasConnected && lanMode) {
                        main.removeCallbacks(lobbyReturn)
                        main.postDelayed(lobbyReturn, 5_000) // the other phone left
                    }
                    if (wasConnected && !cancelOutRequested && !cancelInRequested) {
                        wifip2p.ui.app.transfer.LaneTuner.stumble()
                        postMessage(app.getString(R.string.msg_connection_ended))
                    }
                }
            }
            publish()
        }

        override fun onIncompatible() {
            errorText = app.getString(R.string.error_version_mismatch)
            publish()
        }

        override fun onHostUnreachable() {
            Diag.log("LINK", "host unreachable lan=$lanMode")
            postMessage(app.getString(if (lanMode) R.string.lan_unreachable else R.string.msg_unreachable))
        }

        override fun onFailed(detail: String) {
            Diag.log("FAIL", detail)
            sessionPeer = null
            sessionPeerKey = ""
            wifip2p.ui.app.transfer.LaneTuner.link = sessionPeerKey + (if (lanMode) "/lan" else "/p2p")
            sendReady = false
            receiveReady = false
            errorText = detail
            abortAll(detail)
            publish()
        }
    }

    // ---- events of the files this phone sends ----------------------------------------------------

    private val outEvents = object : SessionEvents {

        override fun onBatchStarted(fileCount: Int, totalBytes: Long) {
            batchStartedOutAt = System.nanoTime()
            synchronized(lock) {
                batchCountOut = fileCount
                batchIdsOut = pendingBatches.removeFirstOrNull() ?: emptyList()
            }
        }

        override fun onFileStarted(index: Int, name: String, size: Long) {
            val id = idOut(index) ?: return
            updateItem(id) { it.copy(state = FileState.ACTIVE, message = null) }
        }

        override fun onProgress(progress: FileProgress) {
            val id = idOut(progress.index) ?: return
            val count = synchronized(lock) { batchCountOut }
            val active = activeOf(id, Direction.OUT, progress, count)
            mutableState.update { it.copy(activeOut = active) }
        }

        override fun onFileFinished(index: Int, name: String, state: FileState, message: String?, location: String?) {
            val id = idOut(index) ?: return
            updateItem(id) { it.copy(state = state, message = message, location = location) }
            onOutgoingFinished(id, name, state, message, location)
        }

        override fun onBatchFinished() {
            val ids = synchronized(lock) { batchIdsOut.toSet() }
            val batchItems = mutableState.value.items.filter { it.id in ids }
            val done = batchItems.count { it.state == FileState.DONE }
            val interrupted = batchItems.count { it.state == FileState.INTERRUPTED }
            mutableState.update { it.copy(activeOut = null) }
            if (interrupted > 0) {
                postMessage(app.getString(R.string.msg_interrupted_continues, interrupted))
            } else if (batchItems.isNotEmpty() && !cancelOutRequested) {
                val bytes = batchItems.filter { it.state == FileState.DONE }.sumOf { it.size }
                val seconds = (System.nanoTime() - batchStartedOutAt) / 1e9
                if (seconds >= SUMMARY_MIN_SECONDS && bytes >= SUMMARY_MIN_BYTES) {
                    val speed = Formatters.speed((bytes / seconds).toLong())
                    Diag.log("BATCH", "sent $done/${batchItems.size} files, $bytes bytes in ${"%.1f".format(seconds)} s = $speed")
                    if (bytes >= 4096) postMessage(app.getString(R.string.msg_sent_summary_speed, done, batchItems.size, Formatters.size(bytes), speed))
                } else {
                    if (bytes >= 4096) postMessage(app.getString(R.string.msg_sent_summary, done, batchItems.size))
                }
            }
        }
    }

    // ---- events of the files this phone receives -------------------------------------------------

    private val inEvents = object : SessionEvents {

        override fun onBatchStarted(fileCount: Int, totalBytes: Long) {
            batchStartedInAt = System.nanoTime()
            synchronized(lock) {
                batchCountIn = fileCount
                receivedIds.clear()
            }
        }

        override fun onFileStarted(index: Int, name: String, size: Long) {
            val id = itemIds.getAndIncrement()
            synchronized(lock) { receivedIds[index] = id }
            addItems(listOf(TransferItem(id, name, size, Direction.IN, FileState.ACTIVE)))
        }

        override fun onProgress(progress: FileProgress) {
            val id = idIn(progress.index) ?: return
            val count = synchronized(lock) { batchCountIn }
            val active = activeOf(id, Direction.IN, progress, count)
            mutableState.update { it.copy(activeIn = active) }
        }

        override fun onFileFinished(index: Int, name: String, state: FileState, message: String?, location: String?) {
            val id = idIn(index) ?: return
            updateItem(id) { it.copy(state = state, message = message, location = location) }
            if (state == FileState.DONE && location != null && TextShare.isShared(name)) {
                worker.execute { handleReceivedText(id, location) }
            } else if (state == FileState.DONE && location != null && '/' !in name) {
                chatFile(out = false, id = "in$id-${System.currentTimeMillis()}", name = name, location = location, size = mutableState.value.items.firstOrNull { it.id == id }?.size ?: -1L)
            }
            val peer = sessionPeer ?: ""
            val size = mutableState.value.items.firstOrNull { it.id == id }?.size ?: 0L
            worker.execute {
                if (state == FileState.DONE) history.add(
                    HistoryEntry(
                        time = System.currentTimeMillis(), outgoing = false, peer = peer, name = name,
                        size = size, state = state, location = location ?: "", reason = message.orEmpty()
                    )
                )
            }
        }

        override fun onBatchFinished() {
            val ids = synchronized(lock) { receivedIds.values.toSet() }
            val batchItems = mutableState.value.items.filter { it.id in ids }
            val done = batchItems.count { it.state == FileState.DONE }
            val interrupted = batchItems.count { it.state == FileState.INTERRUPTED }
            mutableState.update { it.copy(activeIn = null) }
            if (interrupted > 0) {
                postMessage(app.getString(R.string.msg_interrupted_partial, interrupted))
            } else if (batchItems.isNotEmpty() && !cancelInRequested) {
                val bytes = batchItems.filter { it.state == FileState.DONE }.sumOf { it.size }
                val seconds = (System.nanoTime() - batchStartedInAt) / 1e9
                if (seconds >= SUMMARY_MIN_SECONDS && bytes >= SUMMARY_MIN_BYTES) {
                    val speed = Formatters.speed((bytes / seconds).toLong())
                    Diag.log("BATCH", "received $done/${batchItems.size} files, $bytes bytes in ${"%.1f".format(seconds)} s = $speed")
                    if (bytes >= 4096) postMessage(app.getString(R.string.msg_received_summary_speed, done, Formatters.size(bytes), speed))
                } else {
                    if (bytes >= 4096) postMessage(app.getString(R.string.msg_received_summary, done, batchItems.size))
                }
            }
        }
    }

    // =============================================================================================
    // Helpers
    // =============================================================================================

    private fun idOut(index: Int): Long? = synchronized(lock) { batchIdsOut.getOrNull(index) }

    private fun idIn(index: Int): Long? = synchronized(lock) { receivedIds[index] }

    private fun activeOf(id: Long, direction: Direction, progress: FileProgress, fileCount: Int): ActiveTransfer {
        return ActiveTransfer(
            itemId = id,
            name = progress.name,
            direction = direction,
            fileBytes = progress.fileBytes,
            fileSize = progress.fileSize,
            fileNumber = progress.index + 1,
            fileCount = fileCount,
            batchBytes = progress.batchBytes,
            batchTotal = progress.batchTotal,
            bytesPerSecond = progress.bytesPerSecond,
            etaSeconds = Formatters.etaSeconds(progress.batchTotal - progress.batchBytes, progress.bytesPerSecond)
        )
    }

    private fun addItems(items: List<TransferItem>) {
        // a file that comes again replaces its stopped row instead of adding one more
        val again = items.map { it.direction to it.name }.toHashSet()
        mutableState.update { s ->
            val kept = s.items.filterNot {
                it.state != FileState.DONE && it.state != FileState.ACTIVE && it.state != FileState.QUEUED &&
                    (it.direction to it.name) in again
            }
            s.copy(items = (kept + items).takeLast(MAX_ITEMS))
        }
        val files = items.filter { it.preview == null && '/' !in it.name && !TextShare.isShared(it.name) }.take(50)
        if (files.isEmpty() || sessionPeerKey.isEmpty()) return
        files.forEach { dropped.remove("${it.size}:${it.name}") }
        ChatStore.edit(app) { list ->
            for (f in files) {
                val out = f.direction == Direction.OUT
                val text = ChatStore.fileText(f.name, "pending:${f.size}")
                if (list.none { it.peer == sessionPeerKey && it.out == out && it.text == text }) {
                    list.add(ChatStore.Msg("file" + System.nanoTime(), sessionPeerKey, out, text, System.currentTimeMillis(), true))
                }
            }
        }
    }

    /** Names deleted by the person: a stopping transfer must not put them back on the resume list. */
    private val dropped: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet<String>())

    fun resumeFile(name: String, size: Long, out: Boolean) {
        dropped.remove("$size:$name")
        if (!out) {
            sendText("::wfp-go:$size:$name") // only the sender can start it again
            return
        }
        worker.execute { ledger.all().firstOrNull { it.name == name && it.size == size }?.let { resume(it.key) } }
    }

    /** Removes an unfinished file, and with [tell] on the other phone too. [out] null: either direction. */
    fun dropFile(name: String, size: Long, out: Boolean?, tell: Boolean = true) {
        if (tell && sendReady) sendText("::wfp-drop:$size:$name")
        dropped.add("$size:$name")
        val state = mutableState.value
        if (out != false) {
            state.items.filter { it.direction == Direction.OUT && it.name == name && it.state == FileState.QUEUED }
                .forEach { cancelQueued(it.id) }
            if (state.activeOut?.name == name) stopCurrent()
        }
        if (out != true && state.activeIn?.name == name) cancelIn()
        ChatStore.edit(app) { list -> list.removeAll { it.text == ChatStore.fileText(name, "pending:$size") && (out == null || it.out == out) } }
        main.postDelayed({
            mutableState.update { s ->
                s.copy(items = s.items.filterNot { it.name == name && it.size == size && (out == null || (it.direction == Direction.OUT) == out) })
            }
            worker.execute {
                if (out != false) ledger.all().filter { it.name == name && it.size == size }.forEach { clean(it.key) }
                if (out != true) incoming.partials().filter { it.name == name && it.size == size }.forEach { incoming.discard(it.key) }
            }
        }, 1_500) // after the transfer has let go of the file
    }

    private fun fileCommand(text: String): Boolean {
        val drop = text.startsWith("::wfp-drop:")
        if (!drop && !text.startsWith("::wfp-go:")) return false
        val rest = text.removePrefix(if (drop) "::wfp-drop:" else "::wfp-go:")
        val size = rest.substringBefore(':').toLongOrNull() ?: return true
        val name = rest.substringAfter(':')
        if (drop) dropFile(name, size, null, tell = false) else resumeFile(name, size, true)
        return true
    }

    private fun updateItem(id: Long, change: (TransferItem) -> TransferItem) {
        mutableState.update { s ->
            s.copy(items = s.items.map { if (it.id == id) change(it) else it })
        }
    }

    private fun markFailed(ids: Set<Long>, message: String) {
        mutableState.update { s ->
            s.copy(items = s.items.map {
                if (it.id in ids) it.copy(state = FileState.FAILED, message = message) else it
            })
        }
    }

    /**
     * The send channel went down: files that were still waiting for their turn are recorded as
     * interrupted (they continue on the next connection). The file being sent is reported by the
     * engine itself.
     */
    private fun abortOut(reason: String?) {
        val cancelled = cancelOutRequested
        val leftovers = synchronized(lock) {
            val ids = pendingBatches.flatten()
            pendingBatches.clear()
            batchIdsOut = emptyList()
            ids
        }
        val state = if (cancelled) FileState.CANCELLED else FileState.INTERRUPTED
        val message = if (cancelled) {
            app.getString(R.string.msg_cancelled)
        } else {
            reason?.takeIf { it.isNotBlank() } ?: app.getString(R.string.msg_interrupted_will_continue)
        }
        mutableState.update { s ->
            s.copy(
                activeOut = null,
                items = s.items.map {
                    if (it.id in leftovers && (it.state == FileState.QUEUED || it.state == FileState.ACTIVE)) {
                        it.copy(state = state, message = message)
                    } else {
                        it
                    }
                }
            )
        }
        worker.execute {
            for (id in leftovers) {
                val ref = synchronized(lock) { refsById[id] } ?: continue
                val key = ref.source.key
                synchronized(lock) { inFlightKeys.remove(key) }
                ledger.put(
                    OutgoingEntry(
                        key, ref.uri.toString(), ref.source.name, ref.source.size, ref.source.lastModified,
                        state, message, 0, ref.peerKey, ref.peerName
                    )
                )
            }
            // the channel is down: nothing is in flight any more, so every unfinished file can be sent again
            synchronized(lock) { inFlightKeys.clear() }
        }
    }

    /** The receive channel went down: whatever was arriving is kept as a partial file. */
    private fun abortIn(reason: String?) {
        val cancelled = cancelInRequested
        synchronized(lock) { receivedIds.clear() }
        val message = if (cancelled) {
            app.getString(R.string.msg_cancelled)
        } else {
            reason?.takeIf { it.isNotBlank() } ?: app.getString(R.string.msg_interrupted_will_continue)
        }
        mutableState.update { s ->
            s.copy(
                activeIn = null,
                items = s.items.map {
                    if (it.direction == Direction.IN && (it.state == FileState.QUEUED || it.state == FileState.ACTIVE)) {
                        it.copy(state = if (cancelled) FileState.CANCELLED else FileState.INTERRUPTED, message = message)
                    } else {
                        it
                    }
                }
            )
        }
    }

    private fun abortAll(reason: String?) {
        abortOut(reason)
        abortIn(reason)
    }

    private fun postMessage(text: String) {
        Diag.log("MSG", text)
        mutableState.update { it.copy(message = UiMessage(messageIds.getAndIncrement(), text)) }
    }

    private fun resetFacts() {
        p2pEnabled = null
        groupFormed = false
        creatingGroup = false
        joiningQr = false
        joinMethod = JoinMethod.NONE
        connectingTo = null
        sessionPeer = null
        sessionPeerKey = ""
        wifip2p.ui.app.transfer.LaneTuner.link = sessionPeerKey + (if (lanMode) "/lan" else "/p2p")
        sendReady = false
        receiveReady = false
        errorText = null
        cancelOutRequested = false
        cancelInRequested = false
        groupAttempts = 0
        connectTimeout = null
        linkKey = null
        linkSource = LinkSource.NONE
        lastInfo = null
        lastGroup = null
        qrTarget = null
        lastQrText = null
        lanMode = false
        lanReady = false
        lanTarget = null
        lanAddresses = emptyList()
        lanCableOnly = false
        rejoinAttempts = 0
        autoReconnectAttempts = 0
        synchronized(lock) {
            pendingBatches.clear()
            batchIdsOut = emptyList()
            receivedIds.clear()
            batchCountOut = 0
            batchCountIn = 0
        }
    }

    /** Turns the facts above into the state the screens render. */
    private fun publish() {
        mutableState.update { s ->
            if (s.role == Role.NONE) {
                return@update s
            }
            val phase = when {
                sessionPeer != null -> Phase.CONNECTED
                !lanMode && p2pEnabled == false -> Phase.P2P_OFF
                errorText != null -> Phase.ERROR
                !lanMode && p2pEnabled == null -> Phase.PREPARING
                s.role == Role.HOST -> if (groupFormed || lanReady) Phase.READY else Phase.PREPARING
                else -> if (joiningQr || groupFormed || connectingTo != null || link != null) {
                    Phase.CONNECTING
                } else {
                    Phase.READY
                }
            }
            s.copy(
                phase = phase,
                detail = errorText,
                peerName = sessionPeer,
                connectingTo = connectingTo,
                joinMethod = joinMethod,
                sendReady = sendReady,
                receiveReady = receiveReady
            )
        }
    }

    private fun startService() {
        try {
            ContextCompat.startForegroundService(app, Intent(app, TransferService::class.java))
        } catch (_: Exception) {
            // The transfer still works while the app is visible; only surviving in the background is lost.
        }
    }

    private companion object {
        /** Marks an outgoing text: it has no real file behind it, so it is never kept for a later resume. */
        val TEXT_URI: Uri = Uri.parse("wifip2p-text://local")

        /** From this many picked files on, their details are read in [PREPARE_THREADS] parallel tasks. */
        const val MAX_PENDING_TEXTS = 5
        const val AUTO_JOIN_DELAY_MS = 1_500L

        /** A summary shows the average speed only for a batch that lasted this long and was this big (else it is noise). */
        const val SUMMARY_MIN_SECONDS = 1.5
        const val SUMMARY_MIN_BYTES = 2L * 1024 * 1024
        const val NEARBY_TTL_MS = 6_000L
        const val NEARBY_PRUNE_MS = 2_000L
        const val PARALLEL_PREPARE_FROM = 8
        const val PREPARE_THREADS = 4
        const val MAX_ITEMS = 5_000
        const val MAX_GROUP_ATTEMPTS = 4
        const val MAX_REJOIN_ATTEMPTS = 8
        const val MAX_AUTO_RECONNECTS = 8
        const val CONNECT_TIMEOUT_MS = 60_000L
        const val RETRY_DELAY_MS = 2_500L
        const val USB_WATCH_MS = 3_000L
        const val LAN_WATCH_MS = 3_000L
        const val LINK_TEST_BYTES = 32L * 1024 * 1024

        /** Where each try looks for the other phone's group: anywhere first, then only 5 GHz, then only 2.4 GHz. */
        val CONNECT_BAND_HINTS = intArrayOf(ConnectBand.AUTO, ConnectBand.FIVE_GHZ, ConnectBand.TWO_GHZ)
        const val GROUP_TIMEOUT_MS = 25_000L
        const val EXPIRY_MS = 5L * 24 * 60 * 60 * 1000
        const val GROUP_GONE_DELAY_MS = 8_000L
    }
}
