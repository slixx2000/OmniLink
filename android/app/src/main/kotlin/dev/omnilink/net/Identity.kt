package dev.omnilink.net

import java.net.Socket
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * This device's persistent cryptographic identity: a self-signed certificate
 * and its private key, held in [keyStore] under [alias]. On Android the key
 * store is the hardware-backed AndroidKeyStore, so the key never leaves it.
 */
class Identity(
    private val keyStore: KeyStore,
    private val alias: String,
    private val password: CharArray? = null,
) {
    val certDer: ByteArray = keyStore.getCertificate(alias).encoded

    /** Lower-case hex SHA-256 of the certificate. */
    val deviceId: String = fingerprint(certDer)

    /** TLS 1.3 only, always presenting this identity. */
    val sslContext: SSLContext = SSLContext.getInstance("TLSv1.3").apply {
        init(arrayOf(OwnKey()), arrayOf(AnyCertificate), null)
    }

    private inner class OwnKey : X509ExtendedKeyManager() {
        override fun chooseClientAlias(keyType: Array<String>?, issuers: Array<Principal>?, socket: Socket?) = alias
        override fun chooseEngineClientAlias(keyType: Array<String>?, issuers: Array<Principal>?, engine: SSLEngine?) = alias
        override fun getClientAliases(keyType: String?, issuers: Array<Principal>?) = arrayOf(alias)
        override fun getCertificateChain(alias: String?): Array<X509Certificate> =
            keyStore.getCertificateChain(this@Identity.alias).map { it as X509Certificate }.toTypedArray()
        override fun getPrivateKey(alias: String?): PrivateKey =
            keyStore.getKey(this@Identity.alias, password) as PrivateKey
        override fun chooseServerAlias(keyType: String?, issuers: Array<Principal>?, socket: Socket?): String? = null
        override fun getServerAliases(keyType: String?, issuers: Array<Principal>?): Array<String>? = null
    }
}

/**
 * Accepts any certificate at the TLS layer. This is deliberate: OLP devices
 * use self-signed certificates, and trust is decided after the handshake by
 * comparing the peer certificate's fingerprint with the paired devices
 * ([TrustStore]). TLS still proves the peer holds that certificate's key.
 * Never use this for anything but OLP connections.
 */
private object AnyCertificate : X509ExtendedTrustManager() {
    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?, socket: Socket?) = Unit
    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?, socket: Socket?) = Unit
    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Paired devices, keyed by device id (certificate fingerprint). */
interface TrustStore {
    fun isTrusted(deviceId: String): Boolean
    fun trust(deviceId: String, name: String)
    fun revoke(deviceId: String)
}
