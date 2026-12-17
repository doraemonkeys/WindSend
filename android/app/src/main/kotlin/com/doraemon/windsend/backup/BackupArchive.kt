package com.doraemon.windsend.backup

import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.tls.CertificateInspector
import com.doraemon.windsend.runtime.PortableSettings
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

@Serializable
internal data class BackupContents(
    val createdAtMillis: Long,
    val source: String,
    val appVersion: String,
    val devices: List<DeviceProfile>,
    val settings: PortableSettings?,
) {
    fun validate() {
        require(createdAtMillis > 0 && source.isNotBlank() && appVersion.isNotBlank())
        require(devices.isNotEmpty() || settings != null)
        if (devices.size > MAX_DEVICES) throw BackupTooLarge()
        val names = HashSet<String>()
        val ids = HashSet<String>()
        val threads = DeviceProfile.MIN_TRANSFER_THREADS..DeviceProfile.MAX_TRANSFER_THREADS
        for (device in devices) {
            require(UUID.fromString(device.id).toString() == device.id && ids.add(device.id))
            require(device.name.isNotBlank() && device.name == device.name.trim() && names.add(device.name))
            require(device.port in DeviceEndpoint.MIN_PORT..DeviceEndpoint.MAX_PORT)
            require(device.ip.isBlank() || device.hasDirectEndpoint)
            require(device.relayServerAddress.isBlank() || device.relayEndpointOrNull != null)
            require(device.hasDirectEndpoint || device.canUseRelay)
            require(device.uploadThreads in threads && device.downloadThreads in threads)
            require(device.relayKdfSaltB64 == null && device.relayKdfSecretB64 == null)
            AesGcmCipher.fromHex(device.secretKeyHex)
            CertificateInspector.parsePemCertificates(device.trustedCertificatePem)
        }
        settings?.validate()
    }

    companion object {
        private const val MAX_DEVICES = 512
    }
}

internal class UnsupportedBackup : Exception()
internal class BackupTooLarge : Exception()
internal class UnlockFailed : Exception()

internal sealed interface BackupArchive {
    class Plain(val contents: BackupContents) : BackupArchive

    class Locked(private val salt: ByteArray, private val packet: ByteArray) : BackupArchive {
        fun unlock(password: CharArray): BackupContents {
            val cipher = deriveCipher(password, salt)
            val bytes = try {
                cipher.decrypt(packet, ASSOCIATED_DATA)
            } catch (_: ProtocolException.Crypto) {
                throw UnlockFailed()
            }
            return try {
                json.decodeFromString<BackupContents>(bytes.decodeToString(throwOnInvalidSequence = true))
                    .also { it.validate() }
            } finally {
                bytes.fill(0)
            }
        }
    }

    @Serializable
    private data class Envelope(
        val format: String,
        val version: Int,
        val plain: BackupContents? = null,
        val encrypted: Encrypted? = null,
    )

    @Serializable
    private data class Encrypted(val salt: String, val packet: String)

    companion object {
        private const val FORMAT = "WindSend.Android"
        private const val VERSION = 1
        private const val MAX_BYTES = 4 * 1024 * 1024
        private const val SALT_BYTES = 16
        private const val KEY_BITS = 256
        // Fixed by the archive version. An untrusted file cannot dictate the KDF work factor.
        private const val ITERATIONS = 600_000
        private val ASSOCIATED_DATA = "$FORMAT/$VERSION".encodeToByteArray()
        private val json = Json { encodeDefaults = true }

        fun encode(contents: BackupContents, password: CharArray?): ByteArray {
            contents.validate()
            val envelope = if (password == null) {
                Envelope(FORMAT, VERSION, plain = contents)
            } else {
                val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
                val cipher = deriveCipher(password, salt)
                val raw = json.encodeToString(contents).encodeToByteArray()
                val packet = try {
                    cipher.encrypt(raw, ASSOCIATED_DATA)
                } finally {
                    raw.fill(0)
                }
                val encoder = Base64.getEncoder()
                Envelope(FORMAT, VERSION, encrypted = Encrypted(encoder.encodeToString(salt), encoder.encodeToString(packet)))
            }
            return json.encodeToString(envelope).encodeToByteArray().also {
                if (it.size > MAX_BYTES) throw BackupTooLarge()
            }
        }

        fun read(input: InputStream): BackupArchive {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) throw IOException("Empty read from backup stream")
                if (output.size() + count > MAX_BYTES) throw BackupTooLarge()
                output.write(buffer, 0, count)
            }
            val source = output.toByteArray().decodeToString(throwOnInvalidSequence = true)
            val envelope = json.decodeFromString<Envelope>(source)
            require(envelope.format == FORMAT)
            if (envelope.version != VERSION) throw UnsupportedBackup()
            val plain = envelope.plain
            if (plain != null) {
                require(envelope.encrypted == null)
                plain.validate()
                return Plain(plain)
            }
            val encrypted = requireNotNull(envelope.encrypted)
            val decoder = Base64.getDecoder()
            val salt = decoder.decode(encrypted.salt)
            val packet = decoder.decode(encrypted.packet)
            require(salt.size == SALT_BYTES && packet.size > AesGcmCipher.NONCE_SIZE_BYTES + AesGcmCipher.TAG_SIZE_BYTES)
            return Locked(salt, packet)
        }

        private fun deriveCipher(password: CharArray, salt: ByteArray): AesGcmCipher {
            require(password.isNotEmpty())
            val spec = PBEKeySpec(password, salt, ITERATIONS, KEY_BITS)
            try {
                val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
                return try {
                    AesGcmCipher(key)
                } finally {
                    key.fill(0)
                }
            } finally {
                spec.clearPassword()
            }
        }
    }
}
