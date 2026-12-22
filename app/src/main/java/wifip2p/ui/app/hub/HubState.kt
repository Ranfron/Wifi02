package wifip2p.ui.app.hub

import wifip2p.ui.app.band.Band

import wifip2p.ui.app.p2p.P2pPeer
import wifip2p.ui.app.transfer.FileState
import wifip2p.ui.app.transfer.StripeInfo
import wifip2p.ui.app.lan.LinkInfo
import wifip2p.ui.app.usb.UsbState

/**
 * HOST: this phone creates the Wi-Fi Direct group and shows the QR code (or waits to be found).
 * JOIN: this phone connects to the host - by scanning its QR code or by searching for it.
 * After connecting both roles are equal: both phones send and receive.
 */
enum class Role { NONE, HOST, JOIN }

enum class JoinMethod { NONE, QR, SEARCH }

/** What the screen should tell the user right now. */
enum class Phase {
    IDLE,

    /** Wi-Fi (and therefore Wi-Fi Direct) is switched off. */
    P2P_OFF,

    /** Host: creating the group / the QR code. Join: waiting for the Wi-Fi Direct service. */
    PREPARING,

    /** Host: group is up, waiting for the other phone. Join: ready to scan or search. */
    READY,

    /** Join: joining the group / waiting for the invitation, the app connection is being established. */
    CONNECTING,

    /** Both apps talk to each other - files can flow in both directions. */
    CONNECTED,
    ERROR
}

enum class Direction { OUT, IN }

data class TransferItem(
    val id: Long,
    val name: String,
    val size: Long,
    val direction: Direction,
    val state: FileState,
    val message: String? = null,
    /** Where a received file was stored (content or file Uri string). */
    val location: String? = null,
    /** First line of a text / link that was sent as text (see TextShare); null for a normal file. */
    val preview: String? = null
)

/** Live numbers of the file (and the batch it belongs to) that is moving right now. */
data class ActiveTransfer(
    val itemId: Long,
    val name: String,
    val direction: Direction,
    val fileBytes: Long,
    val fileSize: Long,
    val fileNumber: Int,
    val fileCount: Int,
    val batchBytes: Long,
    val batchTotal: Long,
    val bytesPerSecond: Long,
    val etaSeconds: Long
)

/** One-shot message for a Snackbar. The id changes with every message so equal texts show again. */
data class UiMessage(val id: Long, val text: String)

/** The QR code of a hosting phone: [payload] is what gets encoded, [ssid] is shown below it. */
data class QrInfo(val payload: String, val ssid: String, val band: Band = Band.AUTO, val note: String? = null)

data class HubState(
    val role: Role = Role.NONE,
    val phase: Phase = Phase.IDLE,
    val detail: String? = null,
    val selfName: String = "",
    val peers: List<P2pPeer> = emptyList(),
    val discovering: Boolean = false,
    val joinMethod: JoinMethod = JoinMethod.NONE,
    val connectingTo: String? = null,
    val peerName: String? = null,
    /** This phone can send files right now / is able to receive files right now. */
    val sendReady: Boolean = false,
    val receiveReady: Boolean = false,
    val items: List<TransferItem> = emptyList(),
    val activeOut: ActiveTransfer? = null,
    val activeIn: ActiveTransfer? = null,
    val message: UiMessage? = null,
    val qr: QrInfo? = null,
    val pin: PinPrompt? = null,
    /** The group exists but this phone does not reveal its passphrase, so no QR code can be shown. */
    val qrUnavailable: Boolean = false,
    /** The user's choice: ask for a 5 GHz group (fast) instead of the default band. */
    val fastMode: Boolean = true,
    /** The group really was created on the 5 GHz band. */
    val fiveGhz: Boolean = false,
    /** What the host is doing before its QR code is ready ("Group ban raha hai..."). */
    val hostBusy: String? = null,
    /** Number of files shared from another app that wait for a connection. */
    val pendingShare: Int = 0,
    /** The big file that is moving right now uses several connections (null = one connection). */
    val lanes: StripeInfo? = null,
    /** What the USB port is doing: nothing, a cable without a network, or a cable that is a network. */
    val usb: UsbState = UsbState.NONE,
    /** Same-network mode (hotspot / same Wi-Fi / cable): no Wi-Fi Direct group, the QR code carries addresses. */
    val lan: Boolean = false,
    /** Where the bytes of the last big file went ("main 18.2 - USB 64.0 MB/s ..."), shown until the next one starts. */
    val laneReport: String? = null,
    /** The Wi-Fi connection this phone is a client of (same-network mode only): band, link rate, signal. */
    val link: LinkInfo? = null,
    /** The line about the link speed test ("Testing...", the result, or why it did not work). */
    val linkTest: String? = null,
    /** The connections of this link are encrypted (same-network mode with encryption on). */
    val secure: Boolean = false,
    /** Remembered phones that are waiting for a friend on this network right now (join side). */
    val nearby: List<NearbyPhone> = emptyList()
)

/** A remembered phone heard on the network: one tap joins it, no QR code. */
data class PinPrompt(val name: String, val code: String, val incoming: Boolean)

data class NearbyPhone(val deviceId: String, val name: String, val address: String, val port: Int, val secure: Boolean)

val TransferItem.isFinished: Boolean
    get() = state == FileState.DONE || state == FileState.FAILED || state == FileState.CANCELLED

val HubState.transferring: Boolean
    get() = activeOut != null || activeIn != null
