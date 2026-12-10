package wifip2p.ui.app.transfer

/**
 * Who a waiting file may be sent to. A file belongs to the phone it was queued for or first sent to; only that
 * phone gets it by itself. This keeps the unfinished files of one friend from showing up on the phone of the
 * next one. Files that were picked while no phone was connected belong to nobody yet: the first phone that
 * connects gets them. The user can always send any file to the connected phone on purpose (a "resume" tap).
 *
 * Pure Kotlin, unit-tested.
 */
object Outbox {

    /** A phone's identity: its installation id, or - for builds that send none - its name. "" = unknown. */
    fun peerKey(deviceId: String, deviceName: String): String = when {
        deviceId.isNotBlank() -> "id:" + deviceId.trim()
        deviceName.isNotBlank() -> "name:" + deviceName.trim()
        else -> ""
    }

    /** Picked while no phone was connected: waits for the first phone. */
    fun isWaitingForAnyPhone(entry: OutgoingEntry): Boolean =
        entry.peerKey.isEmpty() && entry.state == FileState.QUEUED

    /** Belongs to a different phone than [peer]. */
    fun belongsToOther(entry: OutgoingEntry, peer: String): Boolean =
        entry.peerKey.isNotEmpty() && entry.peerKey != peer

    /**
     * The files that [peer] gets without the user asking, right after it connected:
     *  - files waiting for any phone,
     *  - this phone's own interrupted or queued files,
     *  - files the user asked to resume ([wanted]) while no phone was connected - unless they belong to another phone.
     * Everything else stays in the list and waits for a tap.
     */
    fun autoSend(entries: List<OutgoingEntry>, peer: String, wanted: Set<String>): List<OutgoingEntry> {
        if (peer.isEmpty()) {
            return emptyList()
        }
        return entries.filter { entry ->
            when {
                belongsToOther(entry, peer) -> false
                entry.key in wanted -> true
                isWaitingForAnyPhone(entry) -> true
                entry.peerKey == peer -> entry.state == FileState.INTERRUPTED || entry.state == FileState.QUEUED
                else -> false // no owner and not waiting: an interrupted file of an older build, only by tap
            }
        }
    }
}
