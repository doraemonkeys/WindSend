package com.doraemon.windsend.protocol.crypto

import com.doraemon.windsend.protocol.ProtocolException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class X25519Test {
    @Test
    fun `matches RFC 7748 Section 5_2 scalar multiplication test vectors`() {
        // Vector 1
        val scalar1 = HexEncoding.decode("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4")
        val u1 = HexEncoding.decode("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c")
        val out1 = X25519.scalarMult(scalar1, u1)
        assertEquals(
            "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552",
            HexEncoding.encode(out1),
        )

        // Vector 2
        val scalar2 = HexEncoding.decode("4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4169e7918ba0d")
        val u2 = HexEncoding.decode("e5210f12786811d3f4b7959d0538ae2c31dbe7106fc03c3efc4cd549c715a493")
        val out2 = X25519.scalarMult(scalar2, u2)
        assertEquals(
            "95cbde9476e8907d7aade45cb4b873f88b595a68799fa152e6f8f7647aac7957",
            HexEncoding.encode(out2),
        )
    }

    @Test
    fun `matches RFC 7748 Section 5_2 iterated 1000-step vector`() {
        var k = ByteArray(32).apply { this[0] = 9 }
        var u = ByteArray(32).apply { this[0] = 9 }
        repeat(1_000) {
            val next = X25519.scalarMult(k, u)
            u = k
            k = next
        }
        assertEquals(
            "684cf59ba83309552800ef566f2f4d3c1c3887c49360e3875f2eb94d99532c51",
            HexEncoding.encode(k),
        )
    }

    @Test
    fun `matches RFC 7748 Section 6_1 Alice and Bob Diffie-Hellman exchange`() {
        val alicePriv = HexEncoding.decode("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val alicePub = X25519.publicKeyFromPrivate(alicePriv)
        assertEquals(
            "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a",
            HexEncoding.encode(alicePub),
        )

        val bobPriv = HexEncoding.decode("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val bobPub = X25519.publicKeyFromPrivate(bobPriv)
        assertEquals(
            "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f",
            HexEncoding.encode(bobPub),
        )

        val sharedAlice = X25519.sharedSecret(alicePriv, bobPub)
        val sharedBob = X25519.sharedSecret(bobPriv, alicePub)
        assertArrayEquals(sharedAlice, sharedBob)
        assertEquals(
            "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742",
            HexEncoding.encode(sharedAlice),
        )
    }

    @Test
    fun `generates random key pairs agreeing on identical shared secret and rejects low-order points`() {
        val kp1 = X25519.generateKeyPair()
        val kp2 = X25519.generateKeyPair()
        assertArrayEquals(
            X25519.sharedSecret(kp1.privateKey, kp2.publicKey),
            X25519.sharedSecret(kp2.privateKey, kp1.publicKey),
        )

        // All-zero point yields all-zero shared secret -> must fail contributory check.
        assertThrows(ProtocolException.Crypto::class.java) {
            X25519.sharedSecret(kp1.privateKey, ByteArray(32))
        }
        // Invalid key lengths must fail fast.
        assertThrows(ProtocolException.Crypto::class.java) {
            X25519.sharedSecret(ByteArray(16), kp2.publicKey)
        }
    }
}
