package wifip2p.ui.app.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboxTest {

    private fun entry(
        key: String,
        state: FileState,
        peer: String = ""
    ) = OutgoingEntry(
        key = key, uri = "content://media/$key", name = "$key.bin", size = 10, lastModified = 1,
        state = state, reason = "", updatedAt = 0, peerKey = peer, peerName = peer
    )

    private fun keys(list: List<OutgoingEntry>) = list.map { it.key }.toSet()

    @Test
    fun peerKeyPrefersTheInstallationId() {
        assertEquals("id:abc", Outbox.peerKey("abc", "Pixel"))
        assertEquals("name:Pixel", Outbox.peerKey("", "Pixel"))
        assertEquals("name:Pixel", Outbox.peerKey("  ", " Pixel "))
        assertEquals("", Outbox.peerKey("", ""))
        // two phones with the same name are two phones
        assertFalse(Outbox.peerKey("one", "Redmi") == Outbox.peerKey("two", "Redmi"))
    }

    @Test
    fun filesOfAnotherPhoneAreNotSentByThemselves() {
        val list = listOf(
            entry("forA-interrupted", FileState.INTERRUPTED, "id:A"),
            entry("forA-queued", FileState.QUEUED, "id:A"),
            entry("forB-interrupted", FileState.INTERRUPTED, "id:B")
        )
        assertEquals(setOf("forA-interrupted", "forA-queued"), keys(Outbox.autoSend(list, "id:A", emptySet())))
        assertEquals(setOf("forB-interrupted"), keys(Outbox.autoSend(list, "id:B", emptySet())))
        assertEquals(emptySet<String>(), keys(Outbox.autoSend(list, "id:C", emptySet())))
    }

    @Test
    fun filesPickedWithoutAConnectionGoToTheFirstPhone() {
        val list = listOf(
            entry("waiting", FileState.QUEUED, ""),
            entry("mine", FileState.INTERRUPTED, "id:C"),
            entry("theirs", FileState.INTERRUPTED, "id:A")
        )
        assertEquals(setOf("waiting", "mine"), keys(Outbox.autoSend(list, "id:C", emptySet())))
        assertTrue(Outbox.isWaitingForAnyPhone(list[0]))
        assertFalse(Outbox.isWaitingForAnyPhone(list[1]))
    }

    @Test
    fun failedAndOwnerlessInterruptedFilesNeedATap() {
        val list = listOf(
            entry("failed", FileState.FAILED, "id:A"),
            entry("legacy", FileState.INTERRUPTED, ""),
            entry("cancelled", FileState.CANCELLED, "id:A")
        )
        assertEquals(emptySet<String>(), keys(Outbox.autoSend(list, "id:A", emptySet())))
    }

    @Test
    fun aTapWhileOfflineIsHonouredForTheRightPhoneOnly() {
        val list = listOf(
            entry("legacy", FileState.INTERRUPTED, ""),
            entry("failedA", FileState.FAILED, "id:A"),
            entry("failedB", FileState.FAILED, "id:B")
        )
        val wanted = setOf("legacy", "failedA", "failedB")
        assertEquals(setOf("legacy", "failedA"), keys(Outbox.autoSend(list, "id:A", wanted)))
    }

    @Test
    fun nothingIsSentWhenThePhoneIsUnknown() {
        val list = listOf(entry("waiting", FileState.QUEUED, ""))
        assertEquals(emptySet<String>(), keys(Outbox.autoSend(list, "", emptySet())))
    }
}
