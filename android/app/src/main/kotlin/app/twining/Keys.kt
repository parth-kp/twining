package app.twining

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.twining.core.fingerprint
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

/** This phone's TLS identity. The private key never leaves the Android keystore. */
object Keys {
    private const val ALIAS = "twining"

    // Made once for everyone: on a new phone, two at the same time would each create a key and the later one kills the earlier.
    private val managers by lazy {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(ALIAS)) generate()
        val key = store.getKey(ALIAS, null) as PrivateKey
        val cert = store.getCertificate(ALIAS) as X509Certificate
        arrayOf<KeyManager>(Single(key, cert))
    }

    fun managers() = managers

    /** What other devices know this phone by. */
    val id by lazy { managers.let { fingerprint((it[0] as X509ExtendedKeyManager).getCertificateChain(ALIAS)[0]) } }

    private fun generate() {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // Conscrypt hashes the handshake itself and asks the keystore for a raw signature.
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
            .setCertificateSubject(X500Principal("CN=Twining"))
            .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
            .setCertificateNotBefore(Date(1_735_689_600_000))
            .setCertificateNotAfter(Date(2_524_607_999_000))
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run { initialize(spec); generateKeyPair() }
    }

    private class Single(private val key: PrivateKey, private val cert: X509Certificate) : X509ExtendedKeyManager() {
        override fun chooseClientAlias(types: Array<String>?, issuers: Array<Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineClientAlias(types: Array<String>?, issuers: Array<Principal>?, engine: SSLEngine?) = ALIAS
        override fun getClientAliases(type: String?, issuers: Array<Principal>?) = arrayOf(ALIAS)
        override fun getServerAliases(type: String?, issuers: Array<Principal>?) = arrayOf(ALIAS)
        override fun chooseServerAlias(type: String?, issuers: Array<Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineServerAlias(type: String?, issuers: Array<Principal>?, engine: SSLEngine?) = ALIAS
        override fun getCertificateChain(alias: String?) = arrayOf(cert)
        override fun getPrivateKey(alias: String?) = key
    }
}
