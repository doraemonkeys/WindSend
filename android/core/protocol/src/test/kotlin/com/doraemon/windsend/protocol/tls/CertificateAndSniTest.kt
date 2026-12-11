package com.doraemon.windsend.protocol.tls

import com.doraemon.windsend.protocol.ProtocolException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CertificateAndSniTest {
    @Test
    fun `selects reverse-order fake_domain from windSend-rs SAN layout`() {
        val pair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "qxzwk.internal")
        val identity = SniSelector.selectIdentity(pair.caPem)

        assertEquals("qxzwk.internal", identity.peerHost)
        assertEquals("qxzwk.internal", identity.sniHostName)
        assertEquals("qxzwk.internal", SniSelector.selectSniDomain(pair.caPem))

        val summary = CertificateInspector.inspect(pair.caPem)
        assertEquals("Doraemon CA", summary.commonName)
        assertTrue(summary.dnsSans.contains("qxzwk.internal"))
        assertTrue(summary.ipSans.contains("127.0.0.1"))
        assertEquals(64, summary.sha256Fingerprint.length)
        assertTrue(CertificateInspector.verifyPeerSignedByCa(listOf(pair.leafCert), listOf(pair.caCert)))
    }

    @Test
    fun `falls back to localhost when certificate only contains localhost and loopback SANs`() {
        val (_, pem) = TestCertificateAuthority.generateSingleCert(
            commonName = "Doraemon CA",
            dnsSans = listOf("localhost"),
            ipSans = listOf("127.0.0.1", "::1"),
        )
        val identity = SniSelector.selectIdentity(pem)
        assertEquals("localhost", identity.peerHost)
        assertEquals("localhost", identity.sniHostName)
    }

    @Test
    fun `skips invalid space-containing CN and falls back cleanly to localhost`() {
        val (_, pem) = TestCertificateAuthority.generateSingleCert(
            commonName = "Doraemon CA",
            dnsSans = emptyList(),
            ipSans = emptyList(),
        )
        val identity = SniSelector.selectIdentity(pem)
        assertEquals("localhost", identity.peerHost)
        assertEquals("localhost", identity.sniHostName)
    }

    @Test
    fun `uses valid DNS common name when SAN extension is absent`() {
        val (_, pem) = TestCertificateAuthority.generateSingleCert(
            commonName = "desktop.home.lan",
            dnsSans = emptyList(),
            ipSans = emptyList(),
        )
        val identity = SniSelector.selectIdentity(pem)
        assertEquals("desktop.home.lan", identity.peerHost)
        assertEquals("desktop.home.lan", identity.sniHostName)
    }

    @Test
    fun `keeps non-loopback IP SAN for HTTPS peerHost without emitting invalid RFC 6066 SNI`() {
        val (_, pem) = TestCertificateAuthority.generateSingleCert(
            commonName = "WindSend Server",
            dnsSans = emptyList(),
            ipSans = listOf("127.0.0.1", "192.168.1.50"),
        )
        val identity = SniSelector.selectIdentity(pem)
        assertEquals("192.168.1.50", identity.peerHost)
        assertNull(identity.sniHostName)
    }

    @Test
    fun `rejects empty or corrupted PEM certificates with TlsHandshake error`() {
        assertThrows(ProtocolException.TlsHandshake::class.java) {
            CertificateInspector.parsePemCertificates("")
        }
        assertThrows(ProtocolException.TlsHandshake::class.java) {
            CertificateInspector.parsePemCertificates("-----BEGIN CERTIFICATE-----\nnot-base64!!\n-----END CERTIFICATE-----")
        }
    }

    @Test
    fun `detects peer certificate signed by unrelated CA`() {
        val pairA = TestCertificateAuthority.generateWindSendPair(fakeDomain = "host-a.internal")
        val pairB = TestCertificateAuthority.generateWindSendPair(fakeDomain = "host-b.internal")

        assertFalse(CertificateInspector.verifyPeerSignedByCa(listOf(pairA.leafCert), listOf(pairB.caCert)))
    }
}
