package dev.omnilink

import android.content.Context
import android.content.SharedPreferences
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.omnilink.net.Identity
import dev.omnilink.net.TrustStore
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import javax.security.auth.x500.X500Principal
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import org.json.JSONObject

/** Android implementations of the pieces the protocol core leaves abstract. */

private const val KEYSTORE = "AndroidKeyStore"
private const val IDENTITY_ALIAS = "omnilink-identity"

/** Loads this device's identity from the AndroidKeyStore, creating it on first run. */
fun loadIdentity(): Identity {
    val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
    if (!keyStore.containsAlias(IDENTITY_ALIAS)) {
        val spec = KeyGenParameterSpec.Builder(IDENTITY_ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // The TLS stack hashes the handshake itself and asks the key store for a
            // raw signature, which needs DIGEST_NONE; without it the handshake dies
            // with an opaque "I/O error during system call".
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
            .setCertificateSubject(X500Principal("CN=omnilink"))
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).apply {
            initialize(spec)
            generateKeyPair()
        }
    }
    return Identity(keyStore, IDENTITY_ALIAS)
}

data class PairedDevice(
    val id: String,
    val name: String,
    val host: String?,
    val port: Int,
    val clipboardSync: Boolean = false,
    val notificationSync: Boolean = false,
    val mediaControl: Boolean = false,
    val pauseForCalls: Boolean = false,
    val agentUsage: Boolean = false,
    val sendPhotos: Boolean = false,
    /** The computer may browse this phone's photos (feature 5.5). */
    val browsePhotos: Boolean = false,
    val sendSms: Boolean = false,
)

/**
 * Paired devices, where each was last reached, and its per-device settings.
 * Unpairing removes the whole entry, settings included.
 */
// ponytail: SharedPreferences, one JSON string per device. Move to Room when
// transfer history needs a database.
class PrefsTrustStore(private val prefs: SharedPreferences) : TrustStore {
    override fun isTrusted(deviceId: String) = prefs.contains(deviceId)

    override fun trust(deviceId: String, name: String) =
        save(deviceId, read(deviceId).put("name", name))

    override fun revoke(deviceId: String) = prefs.edit().remove(deviceId).apply()

    fun setAddress(deviceId: String, host: String, port: Int) {
        if (isTrusted(deviceId)) save(deviceId, read(deviceId).put("host", host).put("port", port))
    }

    fun setClipboardSync(deviceId: String, enabled: Boolean) {
        if (isTrusted(deviceId)) save(deviceId, read(deviceId).put("clipboard", enabled))
    }

    fun setNotificationSync(deviceId: String, enabled: Boolean) {
        if (isTrusted(deviceId)) save(deviceId, read(deviceId).put("notifications", enabled))
    }

    fun setMediaControl(deviceId: String, enabled: Boolean) {
        if (isTrusted(deviceId)) save(deviceId, read(deviceId).put("media", enabled))
    }

    fun setPauseForCalls(deviceId: String, enabled: Boolean) {
        if (isTrusted(deviceId)) save(deviceId, read(deviceId).put("calls", enabled))
    }

    fun setAgentUsage(deviceId: String, enabled: Boolean) {
        if (isTrusted(deviceId)) save(deviceId, read(deviceId).put("agents", enabled))
    }

    fun setBrowsePhotos(deviceId: String, enabled: Boolean) {
        if (isTrusted(deviceId)) save(deviceId, read(deviceId).put("browse", enabled))
    }

    fun setSendPhotos(deviceId: String, enabled: Boolean) {
        if (isTrusted(deviceId)) save(deviceId, read(deviceId).put("photos", enabled))
    }

    fun setSendSms(deviceId: String, enabled: Boolean) {
        if (isTrusted(deviceId)) save(deviceId, read(deviceId).put("sms", enabled))
    }

    fun address(deviceId: String): InetSocketAddress? =
        list().firstOrNull { it.id == deviceId && it.host != null }
            ?.let { InetSocketAddress.createUnresolved(it.host, it.port) }

    fun list(): List<PairedDevice> = prefs.all.keys.sorted().map { id ->
        val json = read(id)
        PairedDevice(
            id, json.optString("name"), json.optString("host").ifEmpty { null }, json.optInt("port"),
            json.optBoolean("clipboard"), json.optBoolean("notifications"), json.optBoolean("media"),
            json.optBoolean("calls"), json.optBoolean("agents"), json.optBoolean("photos"), json.optBoolean("browse"), json.optBoolean("sms"),
        )
    }

    private fun read(deviceId: String) = JSONObject(prefs.getString(deviceId, null) ?: "{}")

    private fun save(deviceId: String, json: JSONObject) =
        prefs.edit().putString(deviceId, json.toString()).apply()
}

data class Found(val id: String, val name: String, val host: String, val port: Int)

/**
 * OmniLink devices advertising on the local network, keyed by device id.
 * Being listed here grants nothing: trust comes from pairing alone.
 */
// ponytail: resolveService is deprecated from API 34 and resolves one service
// at a time on older releases. Switch to registerServiceInfoCallback if
// devices go missing with several desktops on one network.
@Suppress("DEPRECATION")
fun discover(context: Context): Flow<Map<String, Found>> = callbackFlow {
    val nsd = context.getSystemService(NsdManager::class.java)
    val byServiceName = mutableMapOf<String, Found>()
    fun publish() = trySend(synchronized(byServiceName) { byServiceName.values.associateBy { it.id } })

    val listener = object : NsdManager.DiscoveryListener {
        override fun onServiceFound(service: NsdServiceInfo) {
            nsd.resolveService(service, object : NsdManager.ResolveListener {
                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    val id = resolved.attributes["id"]?.decodeToString() ?: return
                    val host = resolved.host?.hostAddress ?: return
                    val name = resolved.attributes["name"]?.decodeToString() ?: resolved.serviceName
                    synchronized(byServiceName) {
                        byServiceName[resolved.serviceName] = Found(id, name, host, resolved.port)
                    }
                    publish()
                }

                override fun onResolveFailed(service: NsdServiceInfo, errorCode: Int) = Unit
            })
        }

        override fun onServiceLost(service: NsdServiceInfo) {
            synchronized(byServiceName) { byServiceName.remove(service.serviceName) }
            publish()
        }

        override fun onDiscoveryStarted(serviceType: String) = Unit
        override fun onDiscoveryStopped(serviceType: String) = Unit
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            close(IllegalStateException("Discovery failed to start (error $errorCode)"))
        }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
    }
    nsd.discoverServices("_omnilink._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
    awaitClose { runCatching { nsd.stopServiceDiscovery(listener) } }
}
