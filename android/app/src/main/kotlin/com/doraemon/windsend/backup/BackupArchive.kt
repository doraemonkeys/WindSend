package com.doraemon.windsend.backup

import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.tls.CertificateInspector
import com.doraemon.windsend.runtime.PortableSettings
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal data class BackupContents(
    val createdAtMillis: Long,
    val source: String,
    val appVersion: String,
    val devices: List<DeviceProfile>,
    val settings: PortableSettings?,
) {
    fun validate() {
        checkField(createdAtMillis > 0 && source.isNotBlank() && appVersion.isNotBlank(), "metadata")
        checkField(devices.isNotEmpty() || settings != null, "empty_archive")
        if (devices.size > MAX_DEVICES) throw BackupTooLarge()
        val names = HashSet<String>()
        val ids = HashSet<String>()
        val threads = DeviceProfile.MIN_TRANSFER_THREADS..DeviceProfile.MAX_TRANSFER_THREADS
        for (device in devices) {
            val validId = runCatching { UUID.fromString(device.id).toString() == device.id }.getOrDefault(false)
            checkField(validId && ids.add(device.id), "device.id")
            checkField(device.name.isNotBlank() && device.name == device.name.trim() && names.add(device.name), "device.name")
            checkField(device.port in DeviceEndpoint.MIN_PORT..DeviceEndpoint.MAX_PORT, "device.port")
            checkField(device.ip.isBlank() || device.hasDirectEndpoint, "device.ip")
            checkField(device.relayServerAddress.isBlank() || device.relayEndpointOrNull != null, "device.relay_address")
            checkField(device.hasDirectEndpoint || device.canUseRelay, "device.endpoint")
            checkField(device.uploadThreads in threads && device.downloadThreads in threads, "device.threads")
            if (runCatching { AesGcmCipher.fromHex(device.secretKeyHex) }.isFailure) {
                throw InvalidBackup("device.secret_key")
            }
            if (runCatching { CertificateInspector.parsePemCertificates(device.trustedCertificatePem) }.isFailure) {
                throw InvalidBackup("device.certificate")
            }
        }
        settings?.validationFailureReason()?.let { throw InvalidBackup(it) }
    }

    companion object {
        private const val MAX_DEVICES = 512
    }
}

internal class InvalidBackup(val reason: String) : IllegalArgumentException(reason)
internal class UnsupportedBackup : Exception()
internal class BackupTooLarge : Exception()
internal class UnlockFailed : Exception()

private fun checkField(condition: Boolean, reason: String) {
    if (!condition) throw InvalidBackup(reason)
}

// Discard raw parser messages and causes so malformed or decrypted archive snippets
// never leak credentials into exception chains or obfuscated release diagnostics.
private inline fun <reified T> Json.decodeBackup(source: String, reason: String): T = try {
    decodeFromString<T>(source)
} catch (_: SerializationException) {
    throw InvalidBackup(reason)
}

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
                val decoded = try {
                    bytes.decodeToString(throwOnInvalidSequence = true)
                } catch (_: CharacterCodingException) {
                    throw InvalidBackup("payload.utf8")
                }
                json.decodeBackup<WireContents>(decoded, "payload.json")
                    .toDomain()
                    .also { it.validate() }
            } finally {
                bytes.fill(0)
            }
        }
    }

    // Explicit allowlist isolating the v1 backup schema from :core:protocol's DeviceProfile so
    // local/runtime fields (such as relay KDF caches) never leak into archives or silently mutate v1.
    // Non-nullable fields omit defaults on purpose so truncated payloads fail strict decoding.
    @Serializable
    private data class PortableDevice(
        val id: String,
        val name: String,
        val ip: String,
        val port: Int,
        val secretKeyHex: String,
        val trustedCertificatePem: String,
        val autoSelect: Boolean,
        val unfolded: Boolean,
        val actionCopy: Boolean,
        val actionPasteText: Boolean,
        val actionPasteFile: Boolean,
        val uploadThreads: Int,
        val downloadThreads: Int,
        val enableRelay: Boolean,
        val onlyUseRelay: Boolean,
        val relayServerAddress: String,
        val relaySecretKey: String? = null,
    ) {
        fun toDomain(): DeviceProfile = DeviceProfile(
            id = id,
            name = name,
            ip = ip,
            port = port,
            secretKeyHex = secretKeyHex,
            trustedCertificatePem = trustedCertificatePem,
            autoSelect = autoSelect,
            unfolded = unfolded,
            actionCopy = actionCopy,
            actionPasteText = actionPasteText,
            actionPasteFile = actionPasteFile,
            uploadThreads = uploadThreads,
            downloadThreads = downloadThreads,
            enableRelay = enableRelay,
            onlyUseRelay = onlyUseRelay,
            relayServerAddress = relayServerAddress,
            relaySecretKey = relaySecretKey,
        )

        companion object {
            fun from(device: DeviceProfile): PortableDevice = PortableDevice(
                id = device.id,
                name = device.name,
                ip = device.ip,
                port = device.port,
                secretKeyHex = device.secretKeyHex,
                trustedCertificatePem = device.trustedCertificatePem,
                autoSelect = device.autoSelect,
                unfolded = device.unfolded,
                actionCopy = device.actionCopy,
                actionPasteText = device.actionPasteText,
                actionPasteFile = device.actionPasteFile,
                uploadThreads = device.uploadThreads,
                downloadThreads = device.downloadThreads,
                enableRelay = device.enableRelay,
                onlyUseRelay = device.onlyUseRelay,
                relayServerAddress = device.relayServerAddress,
                relaySecretKey = device.relaySecretKey,
            )
        }
    }

    @Serializable
    private data class WireContents(
        val createdAtMillis: Long,
        val source: String,
        val appVersion: String,
        val devices: List<PortableDevice>,
        val settings: PortableSettings?,
    ) {
        fun toDomain(): BackupContents = BackupContents(
            createdAtMillis = createdAtMillis,
            source = source,
            appVersion = appVersion,
            devices = devices.map(PortableDevice::toDomain),
            settings = settings,
        )

        companion object {
            fun from(contents: BackupContents): WireContents = WireContents(
                createdAtMillis = contents.createdAtMillis,
                source = contents.source,
                appVersion = contents.appVersion,
                devices = contents.devices.map(PortableDevice::from),
                settings = contents.settings,
            )
        }
    }

    @Serializable
    private data class EnvelopeHeader(
        val format: String,
        val version: Int,
    )

    @Serializable
    private data class Envelope(
        val format: String,
        val version: Int,
        val plain: WireContents? = null,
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
        private val headerJson = Json { ignoreUnknownKeys = true }

        // Runtime-only DeviceProfile fields (such as relay KDF caches) are stripped here via WireContents.
        fun encode(contents: BackupContents, password: CharArray?): ByteArray {
            contents.validate()
            val wire = WireContents.from(contents)
            val envelope = if (password == null) {
                Envelope(FORMAT, VERSION, plain = wire)
            } else {
                val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
                val cipher = deriveCipher(password, salt)
                val raw = json.encodeToString(wire).encodeToByteArray()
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
            // CharacterCodingException extends IOException on JVM; translate it here so picking
            // a binary file reports an invalid backup rather than a storage read error.
            val source = try {
                output.toByteArray().decodeToString(throwOnInvalidSequence = true)
            } catch (_: CharacterCodingException) {
                throw InvalidBackup("envelope.utf8")
            }
            // Inspect format and version with unknown keys ignored first so future schema
            // versions report UnsupportedBackup instead of failing strict v1 decoding.
            val header = headerJson.decodeBackup<EnvelopeHeader>(source, "envelope.json")
            checkField(header.format == FORMAT, "envelope.format")
            if (header.version != VERSION) throw UnsupportedBackup()
            val envelope = json.decodeBackup<Envelope>(source, "envelope.json")
            val plain = envelope.plain
            if (plain != null) {
                checkField(envelope.encrypted == null, "envelope.payload")
                val decoded = plain.toDomain()
                decoded.validate()
                return Plain(decoded)
            }
            val encrypted = envelope.encrypted ?: throw InvalidBackup("envelope.payload")
            val decoder = Base64.getDecoder()
            val salt = try {
                decoder.decode(encrypted.salt)
            } catch (_: IllegalArgumentException) {
                throw InvalidBackup("envelope.encoding")
            }
            val packet = try {
                decoder.decode(encrypted.packet)
            } catch (_: IllegalArgumentException) {
                throw InvalidBackup("envelope.encoding")
            }
            checkField(
                salt.size == SALT_BYTES && packet.size > AesGcmCipher.NONCE_SIZE_BYTES + AesGcmCipher.TAG_SIZE_BYTES,
                "envelope.crypto",
            )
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
