package wifip2p.ui.app.lan

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The phones this phone has been connected to (by QR code), and the secret it shares with each of them. With the secret a
 * phone proves it is "the same phone as last time" without a QR code: the nearby list shows it and one tap connects.
 *
 * What the secret is worth: it is made from the one-time secret of the QR code that paired the two phones
 * ([TrustedAuth.pairSecret]), so it is as private as that connection was - a Wi-Fi Direct group, or a link with
 * encryption switched on, is private; a plain same-network link can be recorded by somebody on that network. Switch
 * encryption on when the network is not yours. The phones can be forgotten at any time.
 *
 * Pure Kotlin (a small text file), so it is tested on the JVM.
 */
class PhoneBook(
    private val file: File,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    data class Phone(
        val deviceId: String,
        val name: String,
        val secretHex: String,
        val lastSeen: Long,
        /** The certificate pin of the phone when it was paired with encryption on (guest side); null otherwise. */
        val pin: String? = null
    ) {
        val secret: ByteArray get() = TrustedAuth.fromHex(secretHex)
    }

    private val lock = Any()
    private var phones: LinkedHashMap<String, Phone>? = null

    /** Newest first. */
    fun all(): List<Phone> = synchronized(lock) { loaded().values.sortedByDescending { it.lastSeen } }

    fun get(deviceId: String): Phone? = synchronized(lock) { loaded()[deviceId] }

    /** The phone whose short id (see [TrustedAuth.shortId]) is [short]; ids of different phones never share one in practice. */
    fun findByShort(short: String): List<Phone> =
        synchronized(lock) { loaded().values.filter { TrustedAuth.shortId(it.deviceId) == short } }

    /** Stores a phone (a new pairing replaces the old secret of the same phone). */
    fun remember(deviceId: String, name: String, secret: ByteArray, pin: String? = null) {
        if (deviceId.isBlank()) {
            return
        }
        synchronized(lock) {
            val map = loaded()
            map.remove(deviceId)
            map[deviceId] = Phone(deviceId, clean(name), TrustedAuth.toHex(secret), clock(), pin)
            while (map.size > MAX_PHONES) {
                map.remove(map.keys.first())
            }
            save()
        }
    }

    /** A known phone was seen again (the name may have changed). Does nothing for an unknown phone. */
    fun touch(deviceId: String, name: String) {
        synchronized(lock) {
            val old = loaded()[deviceId] ?: return
            loaded()[deviceId] = old.copy(name = clean(name).ifEmpty { old.name }, lastSeen = clock())
            save()
        }
    }

    fun forget(deviceId: String) {
        synchronized(lock) {
            if (loaded().remove(deviceId) != null) {
                save()
            }
        }
    }

    fun forgetAll() {
        synchronized(lock) {
            loaded().clear()
            file.delete()
        }
    }

    private fun loaded(): LinkedHashMap<String, Phone> {
        phones?.let { return it }
        val map = LinkedHashMap<String, Phone>()
        try {
            if (file.isFile) {
                for (line in file.readLines(Charsets.UTF_8)) {
                    val f = line.split('\t')
                    if (f.size < 4) continue
                    val last = f[3].toLongOrNull() ?: continue
                    if (!TrustedAuth.isHex(f[2])) continue
                    map[f[0]] = Phone(f[0], f[1], f[2], last, f.getOrNull(4)?.takeIf { it.isNotEmpty() })
                }
            }
        } catch (_: IOException) {
        }
        phones = map
        return map
    }

    private fun save() {
        val text = loaded().values.joinToString("") {
            listOf(it.deviceId, it.name, it.secretHex, it.lastSeen.toString(), it.pin.orEmpty()).joinToString("\t") + "\n"
        }
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        } catch (_: IOException) {
        }
    }

    private fun clean(name: String): String = name.replace('\t', ' ').replace('\n', ' ').trim().take(40)

    companion object {
        const val MAX_PHONES = 50
    }
}

/** The proof a remembered phone gives instead of a QR code's token. */
object TrustedAuth {

    /** A proof is valid for the minute it was made in and the ones next to it (clocks of two phones differ a little). */
    private const val WINDOW_MS = 60_000L
    private const val PROOF_CHARS = 14
    const val PREFIX = "t"

    /**
     * Both phones know the one-time secret ([nonce]) of the QR code they were paired with and each other's id, so both
     * can make the same secret; nothing but that has to be sent.
     */
    fun pairSecret(nonce: String, idA: String, idB: String): ByteArray {
        val (first, second) = if (idA <= idB) idA to idB else idB to idA
        return hmac(nonce.toByteArray(Charsets.UTF_8), "wifip2p-pair-v1|$first|$second")
    }

    /** 8 hex characters of the phone's id: enough to find the entry, and the real id is not put on the air. */
    fun shortId(deviceId: String): String =
        MessageDigest.getInstance("SHA-256").digest(deviceId.toByteArray(Charsets.UTF_8)).take(4)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /** What a guest sends instead of the QR token: `t` + its short id + a proof of the secret (23 characters). */
    fun token(secret: ByteArray, myDeviceId: String, nowMillis: Long): String =
        run {
            val nonce = toHex(ByteArray(4).also { java.security.SecureRandom().nextBytes(it) })
            PREFIX + shortId(myDeviceId) + nonce + proof(secret, nowMillis / WINDOW_MS, nonce)
        }

    private val used = HashMap<String, Long>()

    /** Like [verify], but every proof opens the door only once, so a recorded one is worthless. */
    @Synchronized
    fun verifyOnce(token: String, book: PhoneBook, nowMillis: Long): PhoneBook.Phone? {
        used.values.removeAll { nowMillis - it > 5 * WINDOW_MS }
        if (token in used) return null
        return verify(token, book, nowMillis)?.also { used[token] = nowMillis }
    }

    /** The remembered phone that [token] proves to be, or null. */
    fun verify(token: String, book: PhoneBook, nowMillis: Long): PhoneBook.Phone? {
        if (!token.startsWith(PREFIX) || token.length != 1 + 8 + 8 + PROOF_CHARS) {
            return null
        }
        val short = token.substring(1, 9)
        val nonce = token.substring(9, 17)
        val given = token.substring(17)
        val window = nowMillis / WINDOW_MS
        for (phone in book.findByShort(short)) {
            val secret = phone.secret
            for (w in longArrayOf(window, window - 1, window + 1)) {
                if (MessageDigest.isEqual(proof(secret, w, nonce).toByteArray(), given.toByteArray())) {
                    return phone
                }
            }
        }
        return null
    }

    private fun proof(secret: ByteArray, window: Long, nonce: String): String =
        toHex(hmac(secret, "wifip2p-auth-v2|$window|$nonce")).substring(0, PROOF_CHARS)

    private fun hmac(key: ByteArray, text: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (key.isEmpty()) ByteArray(1) else key, "HmacSHA256"))
        return mac.doFinal(text.toByteArray(Charsets.UTF_8))
    }

    fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun isHex(text: String): Boolean = text.isNotEmpty() && text.length % 2 == 0 && text.all { it in '0'..'9' || it in 'a'..'f' }

    fun fromHex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
