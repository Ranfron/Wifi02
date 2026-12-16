package wifip2p.ui.app.service

import android.annotation.TargetApi
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import wifip2p.ui.app.transferHub
import wifip2p.ui.app.ui.ClipboardSendActivity

/**
 * A tile in the Quick Settings panel: "Send clipboard". Lit while a phone is connected. Tapping it opens the invisible
 * [ClipboardSendActivity] (only an app that has the focus may read the clipboard).
 */
@TargetApi(Build.VERSION_CODES.N)
class SendClipboardTile : TileService() {

    override fun onStartListening() {
        refresh()
    }

    override fun onClick() {
        val intent = Intent(this, ClipboardSendActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            val pending = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val connected = try {
            transferHub().state.value.sendReady
        } catch (_: Exception) {
            false
        }
        tile.state = if (connected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }
}
