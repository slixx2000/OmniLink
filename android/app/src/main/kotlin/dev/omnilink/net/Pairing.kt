package dev.omnilink.net

import java.net.URI
import java.nio.ByteBuffer

/**
 * A computer's pairing QR code: `omnilink://pair?id=…&port=…&hosts=a,b`.
 * The daemon's `pairing::invite_uri` builds it. [id] pins the certificate the
 * phone must meet; the codes are still compared as usual.
 */
data class PairingInvite(val id: String, val hosts: List<String>, val port: Int) {
    companion object {
        fun parse(text: String): PairingInvite? {
            val uri = runCatching { URI(text.trim()) }.getOrNull() ?: return null
            if (uri.scheme != "omnilink" || uri.host != "pair") return null
            val query = (uri.rawQuery ?: return null).split('&')
                .associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val id = query["id"]?.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            val port = query["port"]?.toIntOrNull()?.takeIf { it in 1..65535 }
            val hosts = query["hosts"].orEmpty().split(',').filter { it.isNotBlank() }
            if (id == null || port == null || hosts.isEmpty()) return null
            return PairingInvite(id, hosts, port)
        }
    }
}

/** What the user is asked to approve. */
data class PairingPrompt(val deviceId: String, val deviceName: String, val code: String)

/**
 * Pairing uses a short authentication string with a commitment: both devices
 * show a 6-digit code derived from both certificates and two fresh nonces.
 * Must match `pairing.rs` in the daemon exactly.
 */
object Pairing {
    private val CODE_DOMAIN = "OLP-PAIR-1".toByteArray()

    fun commitment(nonce: ByteArray): ByteArray = sha256(nonce)

    fun code(
        initiatorCert: ByteArray,
        responderCert: ByteArray,
        initiatorNonce: ByteArray,
        responderNonce: ByteArray,
    ): String {
        val digest = sha256(
            CODE_DOMAIN,
            sha256(initiatorCert),
            sha256(responderCert),
            initiatorNonce,
            responderNonce,
        )
        val number = (ByteBuffer.wrap(digest).int.toLong() and 0xFFFFFFFFL) % 1_000_000
        return "%06d".format(number)
    }
}
