package wifip2p.ui.app.p2p

import java.security.MessageDigest

/** The Wi-Fi Direct group two paired phones both know: made from their pair secret, never shown or sent. */
object RejoinGroup {

    /** Network name and passphrase. */
    fun of(secretHex: String): Pair<String, String> {
        val h = MessageDigest.getInstance("SHA-256")
            .digest("wifip2p-group:$secretHex".toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "DIRECT-${h.substring(0, 2)}-WifiP2P-${h.substring(2, 6)}" to h.substring(6, 30)
    }
}
