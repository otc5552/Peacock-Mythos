package com.openminis.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/** Signs each request with a key that never leaves the phone. */
object RequestSigner {
    private const val ALIAS = "peacock_device_key"

    fun canonical(serverId: String, method: String, target: String, time: String, nonce: String, body: ByteArray): String =
        listOf("PM1", serverId, method, target, time, nonce,
            hex(MessageDigest.getInstance("SHA-256").digest(body))).joinToString("\n")

    /** [target] is the path plus query, exactly as sent. [device] is empty while pairing. */
    fun headers(serverId: String, device: String, method: String, target: String, body: ByteArray): Map<String, String> {
        val time = (System.currentTimeMillis() / 1000).toString()
        val nonce = hex(ByteArray(16).also { SecureRandom().nextBytes(it) })
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey())
            update(canonical(serverId, method, target, time, nonce, body).toByteArray())
            sign()
        }
        return mapOf("X-PM-Device" to device, "X-PM-Time" to time, "X-PM-Nonce" to nonce,
            "X-PM-Sig" to base64(signature))
    }

    /** Base64 public key, sent once with the pairing code. */
    fun publicKey(): String {
        privateKey()
        return base64(store().getCertificate(ALIAS).publicKey.encoded)
    }

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Synchronized
    private fun privateKey(): PrivateKey {
        (store().getKey(ALIAS, null) as PrivateKey?)?.let { return it }
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        generator.initialize(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()
        )
        return generator.generateKeyPair().private
    }

    private fun base64(bytes: ByteArray) = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
