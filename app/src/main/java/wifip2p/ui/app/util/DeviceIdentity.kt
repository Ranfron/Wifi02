package wifip2p.ui.app.util

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.security.auth.x500.X500Principal
import wifip2p.ui.app.transfer.LinkSecurity

/**
 * This phone's certificate for encrypted same-network mode. The key is made once in the Android Keystore (it never
 * leaves the phone, and no one is asked anything) and the phone shows its certificate in the TLS handshake; the other
 * phone pins it through the QR code. Not used at all while encryption is switched off.
 */
class DeviceIdentity private constructor(private val keyManagers: Array<KeyManager>, val pin: String) {

    /** A new [LinkSecurity] for one link. [peerPin] is the other phone's pin when it is already known (guest side). */
    fun security(peerPin: String? = null): LinkSecurity = LinkSecurity(keyManagers, peerPin)

    companion object {
        private const val ALIAS = "wifip2p-identity"

        @Volatile
        private var cached: DeviceIdentity? = null

        /** The identity, made on first use. Returns null when this phone's Keystore cannot do it (the caller says so). */
        @Synchronized
        fun get(): DeviceIdentity? {
            cached?.let { return it }
            return try {
                var store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                if (!store.containsAlias(ALIAS)) {
                    generate()
                    store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                }
                val certificate = store.getCertificate(ALIAS) as? X509Certificate ?: return null
                val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                factory.init(store, null)
                DeviceIdentity(factory.keyManagers, LinkSecurity.pinOf(certificate)).also { cached = it }
            } catch (_: Exception) {
                null
            }
        }

        private fun generate() {
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            generator.initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    // TLS hashes the handshake itself and asks the Keystore for a raw signature: NONE is needed too
                    .setDigests(
                        KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512
                    )
                    .setCertificateSubject(X500Principal("CN=WifiP2P Device"))
                    .setCertificateSerialNumber(BigInteger(128, SecureRandom()).abs().max(BigInteger.ONE))
                    .setCertificateNotBefore(Date(System.currentTimeMillis() - 86_400_000L))
                    .setCertificateNotAfter(Date(System.currentTimeMillis() + 20L * 365 * 86_400_000L))
                    .build()
            )
            generator.generateKeyPair()
        }
    }
}
