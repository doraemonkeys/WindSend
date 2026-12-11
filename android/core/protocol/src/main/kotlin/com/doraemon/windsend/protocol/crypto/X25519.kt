package com.doraemon.windsend.protocol.crypto

import com.doraemon.windsend.protocol.ProtocolException
import java.security.SecureRandom

data class X25519KeyPair(
    val privateKey: ByteArray,
    val publicKey: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is X25519KeyPair) return false
        return privateKey.contentEquals(other.privateKey) && publicKey.contentEquals(other.publicKey)
    }

    override fun hashCode(): Int = 31 * privateKey.contentHashCode() + publicKey.contentHashCode()
}

/**
 * Constant-time pure-Kotlin RFC 7748 X25519 key agreement over GF(2^255 - 19).
 *
 * Android only added JCA `X25519` in API 33, while this app supports `minSdk = 26`. Implementing
 * the 16-limb TweetNaCl Montgomery ladder directly in `:core:protocol` avoids shipping multi-MB
 * external crypto providers and guarantees identical behavior across JVM 17 tests and Android 8–16.
 */
object X25519 {
    const val KEY_BYTES: Int = 32

    private val BASEPOINT = ByteArray(KEY_BYTES).apply { this[0] = 9 }
    private val A24 = longArrayOf(
        0xDB41L, 1L, 0L, 0L, 0L, 0L, 0L, 0L,
        0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
    )

    fun generateKeyPair(secureRandom: SecureRandom = SecureRandom()): X25519KeyPair {
        val privateKey = ByteArray(KEY_BYTES)
        secureRandom.nextBytes(privateKey)
        clampScalar(privateKey)
        val publicKey = publicKeyFromPrivate(privateKey)
        return X25519KeyPair(privateKey = privateKey, publicKey = publicKey)
    }

    fun publicKeyFromPrivate(privateKey: ByteArray): ByteArray {
        validateLength("privateKey", privateKey)
        return scalarMult(privateKey, BASEPOINT)
    }

    /**
     * Computes X25519 Diffie-Hellman shared secret and rejects all-zero low-order outputs per
     * RFC 7748 Section 6.1.
     */
    fun sharedSecret(privateKey: ByteArray, remotePublicKey: ByteArray): ByteArray {
        validateLength("privateKey", privateKey)
        validateLength("remotePublicKey", remotePublicKey)
        val secret = scalarMult(privateKey, remotePublicKey)
        var nonZeroAcc = 0
        for (b in secret) {
            nonZeroAcc = nonZeroAcc or (b.toInt() and 0xFF)
        }
        if (nonZeroAcc == 0) {
            throw ProtocolException.Crypto("X25519 shared secret is all-zero (low-order peer public key)")
        }
        return secret
    }

    /**
     * Raw RFC 7748 scalar multiplication `X25519(k, u)`. Exposed internally for RFC 7748 test vectors.
     */
    internal fun scalarMult(scalar: ByteArray, uCoordinate: ByteArray): ByteArray {
        validateLength("scalar", scalar)
        validateLength("uCoordinate", uCoordinate)

        val z = scalar.copyOf()
        clampScalar(z)

        val x = LongArray(16)
        unpack25519(x, uCoordinate)

        val a = LongArray(16).apply { this[0] = 1L }
        val b = x.copyOf()
        val c = LongArray(16)
        val d = LongArray(16).apply { this[0] = 1L }
        val e = LongArray(16)
        val f = LongArray(16)

        for (i in 254 downTo 0) {
            val bit = ((z[i ushr 3].toInt() ushr (i and 7)) and 1)
            sel25519(a, b, bit)
            sel25519(c, d, bit)
            add(e, a, c)
            sub(a, a, c)
            add(c, b, d)
            sub(b, b, d)
            sq(d, e)
            sq(f, a)
            mul(a, c, a)
            mul(c, b, e)
            add(e, a, c)
            sub(a, a, c)
            sq(b, a)
            sub(c, d, f)
            mul(a, c, A24)
            add(a, a, d)
            mul(c, c, a)
            mul(a, d, f)
            mul(d, b, x)
            sq(b, e)
            sel25519(a, b, bit)
            sel25519(c, d, bit)
        }

        val cInv = LongArray(16)
        inv25519(cInv, c)
        val resultField = LongArray(16)
        mul(resultField, a, cInv)
        val out = ByteArray(KEY_BYTES)
        pack25519(out, resultField)
        return out
    }

    private fun clampScalar(z: ByteArray) {
        z[0] = (z[0].toInt() and 248).toByte()
        z[31] = (z[31].toInt() and 127).toByte()
        z[31] = (z[31].toInt() or 64).toByte()
    }

    private fun validateLength(name: String, bytes: ByteArray) {
        if (bytes.size != KEY_BYTES) {
            throw ProtocolException.Crypto("$name must be $KEY_BYTES bytes, got ${bytes.size}")
        }
    }

    private fun unpack25519(o: LongArray, n: ByteArray) {
        for (i in 0 until 16) {
            o[i] = (n[2 * i].toLong() and 0xFFL) + ((n[2 * i + 1].toLong() and 0xFFL) shl 8)
        }
        // RFC 7748 Section 5 requires masking off the most significant bit of u-coordinates.
        o[15] = o[15] and 0x7FFFL
    }

    private fun pack25519(o: ByteArray, n: LongArray) {
        val t = n.copyOf()
        carry(t)
        carry(t)
        carry(t)
        val m = LongArray(16)
        for (j in 0 until 2) {
            m[0] = t[0] - 0xFFEDL
            for (i in 1 until 15) {
                m[i] = t[i] - 0xFFFFL - ((m[i - 1] shr 16) and 1L)
                m[i - 1] = m[i - 1] and 0xFFFFL
            }
            m[15] = t[15] - 0x7FFFL - ((m[14] shr 16) and 1L)
            val borrow = ((m[15] shr 16) and 1L).toInt()
            m[14] = m[14] and 0xFFFFL
            sel25519(t, m, 1 - borrow)
        }
        for (i in 0 until 16) {
            o[2 * i] = (t[i] and 0xFFL).toByte()
            o[2 * i + 1] = ((t[i] ushr 8) and 0xFFL).toByte()
        }
    }

    private fun carry(o: LongArray) {
        for (i in 0 until 16) {
            o[i] += 65536L
            val c = o[i] shr 16
            if (i < 15) {
                o[i + 1] += c - 1L
            } else {
                o[0] += 38L * (c - 1L)
            }
            o[i] -= c shl 16
        }
    }

    private fun sel25519(p: LongArray, q: LongArray, b: Int) {
        val mask = -(b.toLong())
        for (i in 0 until 16) {
            val t = mask and (p[i] xor q[i])
            p[i] = p[i] xor t
            q[i] = q[i] xor t
        }
    }

    private fun add(o: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until 16) o[i] = a[i] + b[i]
    }

    private fun sub(o: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until 16) o[i] = a[i] - b[i]
    }

    private fun mul(o: LongArray, a: LongArray, b: LongArray) {
        val t = LongArray(31)
        for (i in 0 until 16) {
            val ai = a[i]
            for (j in 0 until 16) {
                t[i + j] += ai * b[j]
            }
        }
        for (i in 0 until 15) {
            t[i] += 38L * t[i + 16]
        }
        for (i in 0 until 16) {
            o[i] = t[i]
        }
        carry(o)
        carry(o)
    }

    private fun sq(o: LongArray, a: LongArray) = mul(o, a, a)

    private fun inv25519(o: LongArray, i: LongArray) {
        val c = i.copyOf()
        for (a in 253 downTo 0) {
            sq(c, c)
            if (a != 2 && a != 4) {
                mul(c, c, i)
            }
        }
        c.copyInto(o)
    }
}
