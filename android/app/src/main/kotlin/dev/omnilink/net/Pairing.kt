package dev.omnilink.net

import java.nio.ByteBuffer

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
