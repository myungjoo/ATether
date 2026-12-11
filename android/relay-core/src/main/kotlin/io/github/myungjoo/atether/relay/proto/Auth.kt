package io.github.myungjoo.atether.relay.proto

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Authentication and pairing helpers (protocol §3). */
object Auth {
    private val AUTH_LABEL = "ATether-auth-v1".toByteArray(Charsets.US_ASCII)
    private val PAIR_LABEL = "ATether-pair-v1".toByteArray(Charsets.US_ASCII)
    private val random = SecureRandom()

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        for (p in parts) mac.update(p)
        return mac.doFinal()
    }

    fun proof(secret: ByteArray, clientId: ByteArray, clientNonce: ByteArray, serverNonce: ByteArray): ByteArray =
        hmac(secret, AUTH_LABEL, clientId, clientNonce, serverNonce)

    fun pairingMac(secret: ByteArray, clientNonce: ByteArray, serverNonce: ByteArray): ByteArray =
        hmac(secret, PAIR_LABEL, clientNonce, serverNonce)

    /** The 6-digit code both sides display while pairing. */
    fun pairingCode(secret: ByteArray, clientNonce: ByteArray, serverNonce: ByteArray): String {
        val mac = pairingMac(secret, clientNonce, serverNonce)
        val v = ((mac[0].toLong() and 0xFF) shl 24) or ((mac[1].toLong() and 0xFF) shl 16) or
            ((mac[2].toLong() and 0xFF) shl 8) or (mac[3].toLong() and 0xFF)
        return "%06d".format(v % 1_000_000)
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)
}
