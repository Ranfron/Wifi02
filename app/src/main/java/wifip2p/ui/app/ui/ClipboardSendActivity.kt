package wifip2p.ui.app.ui

import android.app.Activity
import android.content.ClipboardManager
import android.os.Bundle
import android.widget.Toast
import wifip2p.ui.app.R
import wifip2p.ui.app.transferHub

/**
 * "Send clipboard": opened from the Quick Settings tile or the launcher shortcut. It has no screen: Android only lets
 * an app read the clipboard while it has the focus, so this invisible activity takes the focus for an instant, sends the
 * text to the connected phone (no question on either side) and closes.
 */
class ClipboardSendActivity : Activity() {

    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) {
            return
        }
        handled = true
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        val hub = transferHub()
        when {
            text.isBlank() -> toast(R.string.clip_empty)
            !hub.state.value.sendReady -> toast(R.string.clip_not_connected)
            else -> {
                hub.sendText(text)
                toast(R.string.clip_sent)
            }
        }
        finish()
        overridePendingTransition(0, 0)
    }

    private fun toast(message: Int) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }
}
