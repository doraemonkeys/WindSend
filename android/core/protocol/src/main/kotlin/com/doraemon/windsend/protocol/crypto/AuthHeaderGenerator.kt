package com.doraemon.windsend.protocol.crypto

import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class AuthHeader(
    val encryptedTimeIpHex: String,
    val aad: String,
)

/**
 * Generates encrypted `timeIp` + `aad` request authentication headers expected by
 * `windSend-rs/src/route/router.rs` (`common_auth`).
 */
class AuthHeaderGenerator(
    private val cipher: AesGcmCipher,
    private val clock: Clock = Clock.systemUTC(),
) {
    fun generate(targetIp: String): AuthHeader {
        val formattedTime = UTC_FORMATTER.format(clock.instant())
        val timeIpPlain = "$formattedTime $targetIp"
        val plainBytes = timeIpPlain.toByteArray(StandardCharsets.UTF_8)
        val encrypted = cipher.encrypt(plaintext = plainBytes, aad = plainBytes)
        return AuthHeader(
            encryptedTimeIpHex = HexEncoding.encode(encrypted),
            aad = timeIpPlain,
        )
    }

    companion object {
        private val UTC_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC)
    }
}
