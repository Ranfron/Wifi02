package wifip2p.ui.app.lan

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Connect without a QR code: both phones show the same PIN, the receiver accepts, and only then gets the sender
 * the connect code, encrypted. The sender commits to its key first, so nobody in between can pick a matching PIN.
 */
object PinPair {
    const val PORT = 48396
    private const val WAIT_MS = 30_000

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun bytes(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun sha(vararg parts: ByteArray) = MessageDigest.getInstance("SHA-256").run { parts.forEach { update(it) }; digest() }
    private fun newKeys() = KeyPairGenerator.getInstance("EC").run { initialize(ECGenParameterSpec("secp256r1")); generateKeyPair() }
    private fun publicKey(b: ByteArray): PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(b))

    private fun pin(guest: ByteArray, host: ByteArray): String {
        val h = sha(guest, host)
        val n = ((h[0].toInt() and 127) shl 24) or ((h[1].toInt() and 255) shl 16) or ((h[2].toInt() and 255) shl 8) or (h[3].toInt() and 255)
        return "%06d".format(n % 1_000_000)
    }

    private fun cipher(mode: Int, mine: KeyPair, other: PublicKey, iv: ByteArray): Cipher {
        val shared = KeyAgreement.getInstance("ECDH").run { init(mine.private); doPhase(other, true); generateSecret() }
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(sha(shared), "AES"), GCMParameterSpec(128, iv)) }
    }

    /** One line of at most 1000 characters; anything longer is not from this app. */
    private fun InputStream.line(): String {
        val out = StringBuilder()
        while (out.length <= 1000) {
            val c = read()
            if (c == '\n'.code) return out.toString()
            if (c < 0) break
            out.append(c.toChar())
        }
        throw java.io.IOException("bad line")
    }

    private fun OutputStream.send(text: String) = run { write((text + "\n").toByteArray()); flush() }

    fun serve(input: InputStream, output: OutputStream, payload: () -> String, ask: (String, String, (Boolean) -> Unit) -> Unit, done: () -> Unit) {
        val (commit, hexName) = input.line().split(' ')
        val keys = newKeys()
        output.send(hex(keys.public.encoded))
        val guest = bytes(input.line())
        if (hex(sha(guest)) != commit) return
        val answers = LinkedBlockingQueue<Boolean>()
        val name = String(bytes(hexName), Charsets.UTF_8).take(40)
        ask(name, pin(guest, keys.public.encoded)) { answers.offer(it) }
        try {
            if (answers.poll(WAIT_MS.toLong(), TimeUnit.MILLISECONDS) == true) {
                val iv = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
                val sealed = cipher(Cipher.ENCRYPT_MODE, keys, publicKey(guest), iv).doFinal(payload().toByteArray())
                output.send("OK " + hex(iv) + " " + hex(sealed))
            } else {
                output.send("NO")
            }
        } finally {
            done()
        }
    }

    fun exchange(input: InputStream, output: OutputStream, name: String, onPin: (String) -> Unit): String? {
        val keys = newKeys()
        val mine = keys.public.encoded
        output.send(hex(sha(mine)) + " " + hex(name.take(40).toByteArray()))
        val host = bytes(input.line())
        output.send(hex(mine))
        onPin(pin(mine, host))
        val answer = input.line().split(' ')
        return if (answer[0] != "OK") null
        else String(cipher(Cipher.DECRYPT_MODE, keys, publicKey(host), bytes(answer[1])).doFinal(bytes(answer[2])))
    }

    /** Receiver side. Requests are served one at a time. [ask] must call its answer once. */
    class Host(
        private val payload: String,
        private val ask: (name: String, pin: String, answer: (Boolean) -> Unit) -> Unit,
        private val done: () -> Unit,
        private val port: Int = PORT
    ) : Closeable {
        private var server: ServerSocket? = null

        fun start(): Boolean = (1..5).any { open().also { ok -> if (!ok) Thread.sleep(100) } }

        private fun open(): Boolean = try {
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress(port))
            server = s
            Thread { while (!s.isClosed) runCatching { s.accept().use { serve(it) } } }.apply { isDaemon = true }.start()
            true
        } catch (_: Exception) {
            false
        }

        private fun serve(socket: Socket) {
            socket.soTimeout = 5_000
            serve(socket.getInputStream(), socket.getOutputStream(), { payload }, ask, done)
        }

        override fun close() {
            runCatching { server?.close() }
        }
    }

    /** Sender side, blocking. Closing [socket] cancels. Returns the connect code, or null when refused. */
    fun request(address: String, name: String, onPin: (String) -> Unit, socket: Socket = Socket(), port: Int = PORT): String? =
        try {
            socket.use {
                it.connect(InetSocketAddress(address, port), 5_000)
                it.soTimeout = WAIT_MS + 5_000
                exchange(it.getInputStream(), it.getOutputStream(), name, onPin)
            }
        } catch (_: Exception) {
            null
        }
}
