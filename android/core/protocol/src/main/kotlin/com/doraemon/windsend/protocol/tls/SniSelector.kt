package com.doraemon.windsend.protocol.tls

import java.security.cert.X509Certificate

/**
 * Target TLS identity derived from a pinned certificate.
 *
 * Separating [peerHost] (used for HTTPS endpoint identification against SANs) from [sniHostName]
 * (placed in RFC 6066 TLS SNI extension, which forbids IP literals) keeps both `windSend-rs`'s
 * random `fake_domain` certificates and custom IP-SAN certificates working cleanly on JVM/Android.
 */
data class TlsServerIdentity(
    val peerHost: String,
    val sniHostName: String?,
)

/**
 * Selects the TLS SNI & hostname-verification target from a pinned WindSend certificate.
 *
 * `windSend-rs/src/utils/tls.rs` populates SANs in order:
 * `["localhost", "127.0.0.1", "::1", "<fake_domain>"]`.
 * Scanning DNS SANs in reverse order picks `<fake_domain>` first, skips loopback/IP entries, and
 * falls back to `"localhost"` when no external DNS SAN exists.
 */
object SniSelector {
    const val FALLBACK_HOST: String = "localhost"

    fun selectSniDomain(pem: String): String = selectIdentity(pem).peerHost

    fun selectIdentity(pem: String): TlsServerIdentity {
        return selectIdentity(CertificateInspector.parsePemCertificates(pem).first())
    }

    fun selectIdentity(certificate: X509Certificate): TlsServerIdentity {
        val summary = CertificateInspector.inspect(certificate)
        return selectIdentity(summary)
    }

    internal fun selectIdentity(summary: CertificateSummary): TlsServerIdentity {
        for (i in summary.dnsSans.lastIndex downTo 0) {
            val candidate = summary.dnsSans[i].trim()
            if (candidate.isEmpty()) continue
            if (isLocalOrIpHost(candidate)) continue
            if (!isValidDnsHostname(candidate)) continue
            return TlsServerIdentity(peerHost = candidate, sniHostName = candidate)
        }

        if (summary.dnsSans.any { it.equals(FALLBACK_HOST, ignoreCase = true) }) {
            return TlsServerIdentity(peerHost = FALLBACK_HOST, sniHostName = FALLBACK_HOST)
        }

        val cn = summary.commonName?.trim()
        if (cn != null && !isLocalOrIpHost(cn) && isValidDnsHostname(cn)) {
            return TlsServerIdentity(peerHost = cn, sniHostName = cn)
        }

        for (i in summary.ipSans.lastIndex downTo 0) {
            val ip = summary.ipSans[i].trim()
            if (ip.isEmpty() || isLocalAddress(ip)) continue
            return TlsServerIdentity(peerHost = ip, sniHostName = null)
        }

        return TlsServerIdentity(peerHost = FALLBACK_HOST, sniHostName = FALLBACK_HOST)
    }

    internal fun isLocalOrIpHost(host: String): Boolean {
        val lower = host.trim().lowercase()
        if (lower.isEmpty()) return true
        if (lower == FALLBACK_HOST) return true
        return isIpLiteral(lower) || isLocalAddress(lower)
    }

    internal fun isLocalAddress(host: String): Boolean {
        val lower = host.trim().lowercase()
        if (lower.isEmpty()) return true
        if (lower == FALLBACK_HOST || lower == "0.0.0.0" || lower == "::" || lower == "::1") {
            return true
        }
        if (lower == "0000:0000:0000:0000:0000:0000:0000:0001" || lower == "0:0:0:0:0:0:0:1") {
            return true
        }
        if (lower.startsWith("127.") || lower.startsWith("::1") || lower.startsWith("fe80:")) {
            return true
        }
        return false
    }

    internal fun isIpLiteral(host: String): Boolean {
        val trimmed = host.trim()
        if (trimmed.contains(':')) {
            return true
        }
        val parts = trimmed.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            val value = part.toIntOrNull()
            value != null && value in 0..255
        }
    }

    internal fun isValidDnsHostname(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (host.startsWith('.') || host.endsWith('.')) return false
        val labels = host.split('.')
        return labels.all { label ->
            label.isNotEmpty() &&
                label.length <= 63 &&
                !label.startsWith('-') &&
                !label.endsWith('-') &&
                label.all { ch -> ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' }
        }
    }
}
