package com.doraemon.windsend.protocol.crypto

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class KeyDerivationAndAuthTest {
    @Test
    fun `derives deterministic 192-bit PBKDF2 key and 4-byte hex key selector`() {
        val salt = "windsend-salt".toByteArray(StandardCharsets.UTF_8)
        val key1 = KeyDerivation.deriveAes192Key("relay-passphrase", salt)
        val key2 = KeyDerivation.deriveAes192Key("relay-passphrase", salt)

        assertEquals(KeyDerivation.AES_192_KEY_BYTES, key1.size)
        assertArrayEquals(key1, key2)

        val selector = KeyDerivation.keySelectorHex(key1)
        assertEquals(8, selector.length)
        assertEquals(selector, KeyDerivation.keySelectorHex(key2))

        val hashed = KeyDerivation.hashToAes192Key("shared-secret".toByteArray(StandardCharsets.UTF_8))
        assertEquals(KeyDerivation.AES_192_KEY_BYTES, hashed.size)
    }

    @Test
    fun `builds WindSend UTC timeIp auth header decryptable by server cipher`() {
        val cipher = AesGcmCipher.fromHex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
        val fixedClock = Clock.fixed(Instant.parse("2026-12-11T06:30:45Z"), ZoneOffset.UTC)
        val generator = AuthHeaderGenerator(cipher, fixedClock)

        val auth = generator.generate("192.168.1.42")

        assertEquals("2026-12-11 06:30:45 192.168.1.42", auth.aad)
        val decrypted = cipher.decrypt(
            packet = HexEncoding.decode(auth.encryptedTimeIpHex),
            aad = auth.aad.toByteArray(StandardCharsets.UTF_8),
        )
        assertEquals(auth.aad, String(decrypted, StandardCharsets.UTF_8))
    }
}
