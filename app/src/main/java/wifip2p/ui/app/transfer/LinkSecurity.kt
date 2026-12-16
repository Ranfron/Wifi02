package wifip2p.ui.app.transfer

import java.io.IOException
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Optional encryption of all connections of one link (TLS 1.3, or 1.2 on older phones), meant for same-network mode
 * (hotspot / same Wi-Fi / cable), where anybody on the network could listen. A Wi-Fi Direct group is already encrypted
 * by WPA2, so there it stays off and costs nothing.
 *
 * Nobody is asked anything:
 *  - the host shows a QR code anyway, and the code carries a PIN of its certificate ([pinOf]); the scanning phone only
 *    talks to a host whose certificate matches it, so a stranger on the network cannot stand in the middle;
 *  - both phones show a certificate (mutual TLS). Either phone can be the one that opens the extra lanes of a big file,
 *    so each must know the other's certificate: the guest knows the host's from the QR code, the host learns the
 *    guest's ([learnPeer]) only after the guest has proved the secret token - a stranger cannot poison it.
 *
 * This class wraps a socket that is already connected. Every connection of the link (the two main ones, and the lanes)
 * goes through it; the engine above does not know the difference: an [SSLSocket] is a [Socket]. Pure JVM, no Android
 * classes - the Android key lives in [wifip2p.ui.app.util.DeviceIdentity].
 */
class LinkSecurity(
    keyManagers: Array<KeyManager>,
    /** The pin of the other phone's certificate when it is already known (the guest reads it from the QR code). */
    expectedPeerPin: String? = null
) {

    @Volatile
    private var peerPin: String? = expectedPeerPin?.trim()?.lowercase()?.also {
        require(isValidPin(it)) { "Bad certificate pin" }
    }

    private val random = SecureRandom()

    /** The server side asks for a certificate but accepts any chain: who it is is decided by the pin check. */
    private val anyClient = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("Not used by the host")
        }
    }

    /** The client side accepts one certificate only: the pinned one. */
    private val pinned = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("Not used by the guest")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("The other phone sent no certificate")
            val wanted = peerPin ?: throw CertificateException("The other phone is not known yet")
            if (!pinMatches(leaf, wanted)) {
                throw CertificateException("This is not the phone in the QR code")
            }
            // The pin already proves it is the right phone. Dates are not checked: a phone with a wrong clock must
            // not be refused for that.
        }
    }

    private val serverContext: SSLContext = SSLContext.getInstance("TLS").also {
        it.init(keyManagers, arrayOf<TrustManager>(anyClient), random)
    }
    private val clientContext: SSLContext = SSLContext.getInstance("TLS").also {
        it.init(keyManagers, arrayOf<TrustManager>(pinned), random)
    }

    /** The pin of the other phone, once known. */
    val knownPeerPin: String? get() = peerPin

    /** Host side: the accepted [socket] becomes an encrypted one. Closes [socket] and throws when it fails. */
    @Throws(IOException::class)
    fun wrapAccepted(socket: Socket, handshakeTimeoutMs: Int): Socket {
        return wrap(socket, handshakeTimeoutMs) {
            val ssl = serverContext.socketFactory.createSocket(socket, socket.inetAddress?.hostAddress, socket.port, true) as SSLSocket
            ssl.useClientMode = false
            ssl.wantClientAuth = true // ask for a certificate, but let the pin check below decide
            ssl
        }.also { ssl ->
            // When the other phone is already known, only it may connect (lanes of a link that is up).
            val known = peerPin
            if (known != null) {
                val actual = peerPinOf(ssl)
                if (actual == null || actual != known) {
                    try {
                        ssl.close()
                    } catch (_: IOException) {
                    }
                    throw IOException("This is not the phone this link belongs to")
                }
            }
        }
    }

    /** Guest side: the connected [socket] becomes an encrypted one, if the host's certificate is the pinned one. */
    @Throws(IOException::class)
    fun wrapConnected(socket: Socket, host: String, port: Int, handshakeTimeoutMs: Int): Socket {
        return wrap(socket, handshakeTimeoutMs) {
            val ssl = clientContext.socketFactory.createSocket(socket, host, port, true) as SSLSocket
            ssl.useClientMode = true
            ssl
        }
    }

    /**
     * Call after the other phone proved the secret token on [socket] (an encrypted socket of this class). The first
     * phone to prove it is the one this link belongs to: its certificate becomes the known one. Returns false (and the
     * caller must drop the connection) when it shows no certificate or another one than the known.
     */
    fun learnPeer(socket: Socket): Boolean {
        val actual = (socket as? SSLSocket)?.let { peerPinOf(it) } ?: return false
        synchronized(this) {
            val known = peerPin
            if (known == null) {
                peerPin = actual
                return true
            }
            return known == actual
        }
    }

    private fun wrap(socket: Socket, timeoutMs: Int, make: () -> SSLSocket): SSLSocket {
        try {
            val ssl = make()
            val supported = ssl.supportedProtocols.toSet()
            val wanted = listOf("TLSv1.3", "TLSv1.2").filter { it in supported }
            if (wanted.isEmpty()) {
                throw IOException("No TLS version available")
            }
            ssl.enabledProtocols = wanted.toTypedArray()
            val before = socket.soTimeout
            ssl.soTimeout = timeoutMs
            ssl.startHandshake()
            ssl.soTimeout = before
            return ssl
        } catch (t: Throwable) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
            throw if (t is IOException) t else IOException(t.message, t)
        }
    }

    companion object {

        /** The part of the certificate's SHA-256 (hex) that travels in the QR code: 128 bits, plenty to pin a phone. */
        const val PIN_LENGTH = 32

        /** From a key store that holds one private key (the tests; the phone uses its Android Keystore key). */
        fun fromKeyStore(store: KeyStore, password: CharArray?, expectedPeerPin: String? = null): LinkSecurity {
            val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            factory.init(store, password)
            return LinkSecurity(factory.keyManagers, expectedPeerPin)
        }

        fun isValidPin(pin: String): Boolean =
            pin.length in 16..64 && pin.all { it in '0'..'9' || it in 'a'..'f' }

        /** SHA-256 of the certificate, lower-case hex (64 characters). */
        fun fingerprintHex(certificate: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) }

        /** What a phone puts in its QR code. */
        fun pinOf(certificate: X509Certificate): String = fingerprintHex(certificate).substring(0, PIN_LENGTH)

        private fun pinMatches(certificate: X509Certificate, pin: String): Boolean {
            val actual = fingerprintHex(certificate).substring(0, minOf(pin.length, 64))
            return MessageDigest.isEqual(actual.toByteArray(), pin.toByteArray())
        }

        /** The pin of the certificate the other end showed in the handshake, or null when it showed none. */
        fun peerPinOf(socket: SSLSocket): String? = try {
            val leaf = socket.session.peerCertificates.firstOrNull() as? X509Certificate
            leaf?.let { pinOf(it) }
        } catch (_: Exception) {
            null
        }
    }
}
