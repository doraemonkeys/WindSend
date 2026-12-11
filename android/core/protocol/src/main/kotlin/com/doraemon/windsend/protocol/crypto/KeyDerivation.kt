package com.doraemon.windsend.protocol.crypto

import com.doraemon.windsend.protocol.ProtocolException
import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Key derivation and hex helpers matching `windSend-rs/src/utils/encrypt.rs` and
 * `flutter/wind_send/lib/device_crypto.dart`.
 */
object KeyDerivation {
    const val PBKDF2_ITERATIONS: Int = 10_000
    const val AES_192_KEY_BYTES: Int = 24
    const val AES_192_KEY_BITS: Int = AES_192_KEY_BYTES * 8
    const val KEY_SELECTOR_BYTES: Int = 4

    private const val PBKDF2_ALGORITHM: String = "PBKDF2WithHmacSHA256"
    private const val SHA256_ALGORITHM: String = "SHA-256"

    fun deriveAes192Key(password: String, salt: ByteArray): ByteArray {
        return runCatching {
            val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, AES_192_KEY_BITS)
            try {
                SecretKeyFactory.getInstance(PBKDF2_ALGORITHM).generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
            }
        }.getOrElse { err ->
            throw ProtocolException.Crypto("PBKDF2-HMAC-SHA256 derivation failed", err)
        }
    }

    fun hashToAes192Key(data: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance(SHA256_ALGORITHM).digest(data)
        return digest.copyOf(AES_192_KEY_BYTES)
    }

    fun keySelectorHex(key: ByteArray): String {
        val digest = MessageDigest.getInstance(SHA256_ALGORITHM).digest(key)
        return HexEncoding.encode(digest.copyOf(KEY_SELECTOR_BYTES))
    }
}

object HexEncoding {
    private val HEX_DIGITS = "0123456789abcdef".toCharArray()

    fun encode(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val value = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_DIGITS[value ushr 4]
            out[i * 2 + 1] = HEX_DIGITS[value and 0x0F]
        }
        return String(out)
    }

    fun decode(hex: String): ByteArray {
        if (hex.length % 2 != 0) {
            throw ProtocolException.Crypto("Hex string must have even length, got ${hex.length}")
        }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = hexDigit(hex[i * 2])
            val lo = hexDigit(hex[i * 2 + 1])
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> throw ProtocolException.Crypto("Invalid hex character: '$ch'")
    }
}
