package com.doraemon.windsend.protocol.crypto

import com.doraemon.windsend.protocol.ProtocolException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-GCM cipher wire-compatible with `windSend-rs/src/utils/encrypt.rs` (`AesGcmCipher`).
 * Supports 128-, 192-, and 256-bit keys and uses `nonce (12B) || ciphertext || tag (16B)` layout.
 */
class AesGcmCipher(
    key: ByteArray,
    private val secureRandom: SecureRandom = SecureRandom(),
) {
    private val keySpec: SecretKeySpec

    init {
        if (key.size !in VALID_KEY_LENGTHS) {
            throw ProtocolException.Crypto(
                "AES-GCM key must be 16, 24, or 32 bytes, got ${key.size}",
            )
        }
        keySpec = SecretKeySpec(key.copyOf(), ALGORITHM_AES)
    }

    fun encrypt(plaintext: ByteArray, aad: ByteArray = EMPTY_BYTES): ByteArray {
        val nonce = ByteArray(NONCE_SIZE_BYTES)
        secureRandom.nextBytes(nonce)
        return encryptWithNonce(plaintext, aad, nonce)
    }

    internal fun encryptWithNonce(
        plaintext: ByteArray,
        aad: ByteArray,
        nonce: ByteArray,
    ): ByteArray {
        if (nonce.size != NONCE_SIZE_BYTES) {
            throw ProtocolException.Crypto("AES-GCM nonce must be $NONCE_SIZE_BYTES bytes")
        }
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_SIZE_BITS, nonce))
            if (aad.isNotEmpty()) {
                cipher.updateAAD(aad)
            }
            val ciphertextAndTag = cipher.doFinal(plaintext)
            ByteArray(NONCE_SIZE_BYTES + ciphertextAndTag.size).apply {
                System.arraycopy(nonce, 0, this, 0, NONCE_SIZE_BYTES)
                System.arraycopy(ciphertextAndTag, 0, this, NONCE_SIZE_BYTES, ciphertextAndTag.size)
            }
        }.getOrElse { err ->
            throw ProtocolException.Crypto("AES-GCM encryption failed", err)
        }
    }

    fun decrypt(packet: ByteArray, aad: ByteArray = EMPTY_BYTES): ByteArray {
        if (packet.size < NONCE_SIZE_BYTES + TAG_SIZE_BYTES) {
            throw ProtocolException.Crypto("AES-GCM ciphertext too short (${packet.size} bytes)")
        }
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val spec = GCMParameterSpec(TAG_SIZE_BITS, packet, 0, NONCE_SIZE_BYTES)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, spec)
            if (aad.isNotEmpty()) {
                cipher.updateAAD(aad)
            }
            cipher.doFinal(packet, NONCE_SIZE_BYTES, packet.size - NONCE_SIZE_BYTES)
        }.getOrElse { err ->
            throw ProtocolException.Crypto("AES-GCM decryption or authentication failed", err)
        }
    }

    companion object {
        const val NONCE_SIZE_BYTES: Int = 12
        const val TAG_SIZE_BYTES: Int = 16
        private const val TAG_SIZE_BITS: Int = TAG_SIZE_BYTES * 8
        private const val ALGORITHM_AES: String = "AES"
        private const val TRANSFORMATION: String = "AES/GCM/NoPadding"
        private val VALID_KEY_LENGTHS = setOf(16, 24, 32)
        private val EMPTY_BYTES = ByteArray(0)

        fun fromHex(hexKey: String, secureRandom: SecureRandom = SecureRandom()): AesGcmCipher {
            return AesGcmCipher(HexEncoding.decode(hexKey), secureRandom)
        }
    }
}
