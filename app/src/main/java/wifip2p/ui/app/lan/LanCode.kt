package wifip2p.ui.app.lan

import wifip2p.ui.app.band.Nonces
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom

/**
 * The QR code of a phone that waits on a network both phones are already on: the hotspot of one of them, the same
 * router, or a USB cable (tethering). There is no Wi-Fi Direct group to join, so the code carries only where to
 * connect and the secret that allows it:
 *
 *     wifip2p://l?v=1&a=<ip>[,<ip>[,<ip>]]&o=<port>&n=<phone name>&x=<token>
 *
 * [addresses] are all the addresses the host can be reached at (hotspot, Wi-Fi, cable), best first; the scanning phone
 * uses the one that lies in a network it is on as well.
 *
 * The token matters more than on a Wi-Fi Direct link: there, the invitation (or the group's password) keeps strangers
 * out; on a network anybody can join, the token is the ONLY thing that does. It is 16 random characters, a phone that
 * hosts this way refuses every connection without it, and it is new for every session.
 */
data class LanCode(
    val addresses: List<String>,
    val port: Int,
    val deviceName: String,
    val nonce: String
) {

    fun encode(): String =
        PREFIX + "v=" + VERSION +
                "&a=" + addresses.joinToString(",") +
                "&o=" + port +
                "&n=" + URLEncoder.encode(asciiName(deviceName), "UTF-8") +
                "&x=" + nonce

    companion object {
        const val PREFIX = "wifip2p://l?"
        private const val VERSION = 1
        private const val MAX_NAME = 24
        const val MAX_ADDRESSES = 3
        private const val NONCE_LENGTH = 16
        private const val ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
        private val random = SecureRandom()

        /** A fresh token: 16 characters of a 31-letter alphabet (about 79 bits). */
        fun newNonce(): String = String(CharArray(NONCE_LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] })

        /** Returns null for anything that is not a valid code of this kind (never throws). */
        fun parse(text: String?): LanCode? {
            val raw = text?.trim() ?: return null
            if (!raw.startsWith(PREFIX) || raw.length > 200) {
                return null
            }
            val values = HashMap<String, String>()
            try {
                for (pair in raw.substring(PREFIX.length).split('&')) {
                    val eq = pair.indexOf('=')
                    if (eq <= 0) {
                        return null
                    }
                    val key = pair.substring(0, eq)
                    if (values.containsKey(key)) {
                        return null
                    }
                    values[key] = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                }
            } catch (_: Exception) {
                return null
            }
            if (values["v"] != VERSION.toString()) {
                return null
            }
            val addresses = (values["a"] ?: return null).split(',')
            if (addresses.isEmpty() || addresses.size > MAX_ADDRESSES || addresses.distinct().size != addresses.size ||
                addresses.any { !LanNet.isLanAddress(it) }
            ) {
                return null
            }
            val port = values["o"]?.toIntOrNull() ?: return null
            if (port !in 1..65535) {
                return null
            }
            val nonce = values["x"] ?: return null
            if (nonce.length < 12 || !Nonces.isValid(nonce)) {
                return null // a code without a strong token would open the phone to everybody on the network
            }
            return LanCode(addresses, port, asciiName(values["n"] ?: ""), nonce)
        }

        private fun asciiName(name: String): String =
            name.filter { it.code in 0x20..0x7E }.trim().take(MAX_NAME)
    }
}
