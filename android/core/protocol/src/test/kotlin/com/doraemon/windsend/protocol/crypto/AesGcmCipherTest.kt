package com.doraemon.windsend.protocol.crypto

import com.doraemon.windsend.protocol.ProtocolException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets

class AesGcmCipherTest {
    @Test
    fun `matches windSend-rs NIST CAVS AES-128-GCM vector`() {
        // Anchored directly to windSend-rs/src/utils/encrypt.rs::test_decrypt_nist_vector
        val cipher = AesGcmCipher.fromHex("c939cc13397c1d37de6ae0e1cb7c423c")
        val aad = HexEncoding.decode("24825602bd12a984e0092d3e448eda5f")
        val packet = HexEncoding.decode(
            "b3d8cc017cbb89b39e0f67e2" +
                "93fe7d9e9bfd10348a5606e5cafa7354" +
                "0032a1dc85f1c9786925a2e71d8272dd",
        )
        val expectedPlaintext = HexEncoding.decode("c3b3c41f113a31b73d9a5cd432103069")

        assertArrayEquals(expectedPlaintext, cipher.decrypt(packet, aad))

        val reEncrypted = cipher.encryptWithNonce(
            plaintext = expectedPlaintext,
            aad = aad,
            nonce = packet.copyOf(AesGcmCipher.NONCE_SIZE_BYTES),
        )
        assertArrayEquals(packet, reEncrypted)
    }

    @Test
    fun `round-trips AES-128, AES-192, and AES-256 with empty and non-empty payloads`() {
        val keys = listOf(
            "000102030405060708090a0b0c0d0e0f",
            "000102030405060708090a0b0c0d0e0f1011121314151617",
            "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f",
        )
        val plaintext = "WindSend native payload".toByteArray(StandardCharsets.UTF_8)
        val aad = "2026-12-11 06:00:00 192.168.1.2".toByteArray(StandardCharsets.UTF_8)

        for (keyHex in keys) {
            val cipher = AesGcmCipher.fromHex(keyHex)
            val encrypted = cipher.encrypt(plaintext, aad)
            assertEquals(
                AesGcmCipher.NONCE_SIZE_BYTES + plaintext.size + AesGcmCipher.TAG_SIZE_BYTES,
                encrypted.size,
            )
            assertArrayEquals(plaintext, cipher.decrypt(encrypted, aad))

            val emptyPacket = cipher.encrypt(ByteArray(0), ByteArray(0))
            assertEquals(AesGcmCipher.NONCE_SIZE_BYTES + AesGcmCipher.TAG_SIZE_BYTES, emptyPacket.size)
            assertArrayEquals(ByteArray(0), cipher.decrypt(emptyPacket, ByteArray(0)))
        }
    }

    @Test
    fun `rejects invalid keys, short packets, wrong aad, and tampered tag`() {
        assertThrows(ProtocolException.Crypto::class.java) {
            AesGcmCipher(ByteArray(15))
        }

        val cipher = AesGcmCipher.fromHex("000102030405060708090a0b0c0d0e0f")
        assertThrows(ProtocolException.Crypto::class.java) {
            cipher.decrypt(ByteArray(AesGcmCipher.NONCE_SIZE_BYTES + AesGcmCipher.TAG_SIZE_BYTES - 1))
        }

        val packet = cipher.encrypt("hello".toByteArray(), "aad-1".toByteArray())
        assertThrows(ProtocolException.Crypto::class.java) {
            cipher.decrypt(packet, "aad-2".toByteArray())
        }

        val tampered = packet.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        assertThrows(ProtocolException.Crypto::class.java) {
            cipher.decrypt(tampered, "aad-1".toByteArray())
        }
    }
}
