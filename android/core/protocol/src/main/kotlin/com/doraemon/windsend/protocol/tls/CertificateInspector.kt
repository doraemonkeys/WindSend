package com.doraemon.windsend.protocol.tls

import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.crypto.HexEncoding
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.security.auth.x500.X500Principal

data class CertificateSummary(
    val subjectDn: String,
    val issuerDn: String,
    val commonName: String?,
    val dnsSans: List<String>,
    val ipSans: List<String>,
    val notBeforeEpochMs: Long,
    val notAfterEpochMs: Long,
    val serialHex: String,
    val sha256Fingerprint: String,
)

/**
 * Pure-JVM / Android-compatible PEM X.509 parser and inspector.
 *
 * Avoids `javax.naming.*` APIs (unavailable on Android) by parsing RFC 2253 distinguished names
 * directly from [X500Principal].
 */
object CertificateInspector {
    private const val SAN_TYPE_DNS: Int = 2
    private const val SAN_TYPE_IP: Int = 7
    private const val PEM_BEGIN_MARKER: String = "-----BEGIN CERTIFICATE-----"

    fun parsePemCertificates(pem: String): List<X509Certificate> {
        val trimmed = pem.trim()
        if (trimmed.isEmpty() || !trimmed.contains(PEM_BEGIN_MARKER)) {
            throw ProtocolException.TlsHandshake("Trusted certificate PEM is empty or missing PEM header")
        }
        return runCatching {
            val factory = CertificateFactory.getInstance("X.509")
            val parsed = factory.generateCertificates(
                ByteArrayInputStream(trimmed.toByteArray(StandardCharsets.UTF_8)),
            )
            val x509List = parsed.map { cert ->
                cert as? X509Certificate
                    ?: throw ProtocolException.TlsHandshake("Non-X.509 certificate encountered in PEM")
            }
            if (x509List.isEmpty()) {
                throw ProtocolException.TlsHandshake("No X.509 certificates found in PEM")
            }
            x509List
        }.getOrElse { err ->
            if (err is ProtocolException) throw err
            throw ProtocolException.TlsHandshake("Failed to parse X.509 PEM certificate", err)
        }
    }

    fun inspect(pem: String): CertificateSummary = inspect(parsePemCertificates(pem).first())

    fun inspect(certificate: X509Certificate): CertificateSummary {
        val subjectRfc2253 = certificate.subjectX500Principal.getName(X500Principal.RFC2253)
        val issuerRfc2253 = certificate.issuerX500Principal.getName(X500Principal.RFC2253)
        val dnsSans = mutableListOf<String>()
        val ipSans = mutableListOf<String>()

        val sanEntries = runCatching { certificate.subjectAlternativeNames }.getOrNull().orEmpty()
        for (entry in sanEntries) {
            if (entry.size < 2) continue
            val type = entry[0] as? Int ?: continue
            val value = entry[1] as? String ?: continue
            val normalized = value.trim()
            if (normalized.isEmpty()) continue
            when (type) {
                SAN_TYPE_DNS -> dnsSans.add(normalized)
                SAN_TYPE_IP -> ipSans.add(normalized)
            }
        }

        val sha256 = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        return CertificateSummary(
            subjectDn = subjectRfc2253,
            issuerDn = issuerRfc2253,
            commonName = extractCommonName(subjectRfc2253),
            dnsSans = dnsSans,
            ipSans = ipSans,
            notBeforeEpochMs = certificate.notBefore.time,
            notAfterEpochMs = certificate.notAfter.time,
            serialHex = certificate.serialNumber.toString(16),
            sha256Fingerprint = HexEncoding.encode(sha256),
        )
    }

    /**
     * Checks that at least one certificate in [peerChain] matches or is cryptographically signed
     * by one of [trustedCas]. Used during trust-bootstrap pairing to verify that the returned CA
     * actually vouches for the TLS server we just talked to.
     */
    fun verifyPeerSignedByCa(
        peerChain: List<X509Certificate>,
        trustedCas: List<X509Certificate>,
    ): Boolean {
        if (peerChain.isEmpty() || trustedCas.isEmpty()) return false
        for (peer in peerChain) {
            for (ca in trustedCas) {
                if (peer.encoded.contentEquals(ca.encoded)) {
                    return true
                }
                val verified = runCatching {
                    peer.verify(ca.publicKey)
                    true
                }.getOrDefault(false)
                if (verified) return true
            }
        }
        return false
    }

    internal fun extractCommonName(rfc2253Dn: String): String? {
        var index = 0
        val len = rfc2253Dn.length
        while (index < len) {
            while (index < len && (rfc2253Dn[index] == ',' || rfc2253Dn[index] == '+' || rfc2253Dn[index] == ' ')) {
                index++
            }
            val eqIdx = rfc2253Dn.indexOf('=', index)
            if (eqIdx < 0) break
            val attrName = rfc2253Dn.substring(index, eqIdx).trim()
            val valueBuilder = StringBuilder()
            var cursor = eqIdx + 1
            while (cursor < len) {
                val ch = rfc2253Dn[cursor]
                if (ch == '\\' && cursor + 1 < len) {
                    valueBuilder.append(rfc2253Dn[cursor + 1])
                    cursor += 2
                    continue
                }
                if (ch == ',' || ch == '+') {
                    break
                }
                valueBuilder.append(ch)
                cursor++
            }
            if (attrName.equals("CN", ignoreCase = true)) {
                val candidate = valueBuilder.toString().trim()
                if (candidate.isNotEmpty()) return candidate
            }
            index = cursor + 1
        }
        return null
    }
}
