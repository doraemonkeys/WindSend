package com.doraemon.windsend.protocol.tls

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Pure-JDK ECDSA P-256 X.509v3 certificate generator for real-TLS unit tests without external
 * crypto dependencies or `keytool` subprocesses. Mirrors `windSend-rs/src/utils/tls.rs`.
 */
internal object TestCertificateAuthority {
    private val OID_SHA256_WITH_ECDSA = intArrayOf(1, 2, 840, 10045, 4, 3, 2)
    private val OID_COMMON_NAME = intArrayOf(2, 5, 4, 3)
    private val OID_ORG = intArrayOf(2, 5, 4, 10)
    private val OID_BASIC_CONSTRAINTS = intArrayOf(2, 5, 29, 19)
    private val OID_SAN = intArrayOf(2, 5, 29, 17)
    private val UTC_TIME_FMT = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)

    data class IssuedCertPair(
        val caCert: X509Certificate,
        val caPem: String,
        val caKeyPair: KeyPair,
        val leafCert: X509Certificate,
        val leafPem: String,
        val leafKeyPair: KeyPair,
    ) {
        fun buildServerSslContext(): SSLContext {
            val password = "test".toCharArray()
            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setKeyEntry("server", leafKeyPair.private, password, arrayOf(leafCert, caCert))
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, password)
            }
            return SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, SecureRandom())
            }
        }
    }

    fun generateWindSendPair(
        fakeDomain: String = "alpha-peer.internal",
        leafDnsSans: List<String> = listOf("localhost", fakeDomain),
        caDnsSans: List<String> = listOf("localhost", fakeDomain),
        ipSans: List<String> = listOf("127.0.0.1", "::1"),
    ): IssuedCertPair {
        val caKeyPair = generateEcKeyPair()
        val caCert = generateCertificate(
            subjectCn = "Doraemon CA",
            issuerCn = "Doraemon CA",
            subjectKeyPair = caKeyPair,
            signerKey = caKeyPair.private,
            isCa = true,
            dnsSans = caDnsSans,
            ipSans = ipSans,
        )
        val leafKeyPair = generateEcKeyPair()
        val leafCert = generateCertificate(
            subjectCn = "WindSend",
            issuerCn = "Doraemon CA",
            subjectKeyPair = leafKeyPair,
            signerKey = caKeyPair.private,
            isCa = true,
            dnsSans = leafDnsSans,
            ipSans = ipSans,
        )
        return IssuedCertPair(
            caCert = caCert,
            caPem = toPem(caCert),
            caKeyPair = caKeyPair,
            leafCert = leafCert,
            leafPem = toPem(leafCert),
            leafKeyPair = leafKeyPair,
        )
    }

    fun generateSingleCert(
        commonName: String,
        dnsSans: List<String> = emptyList(),
        ipSans: List<String> = emptyList(),
        isCa: Boolean = true,
    ): Pair<X509Certificate, String> {
        val keyPair = generateEcKeyPair()
        val cert = generateCertificate(
            subjectCn = commonName,
            issuerCn = commonName,
            subjectKeyPair = keyPair,
            signerKey = keyPair.private,
            isCa = isCa,
            dnsSans = dnsSans,
            ipSans = ipSans,
        )
        return cert to toPem(cert)
    }

    private fun generateEcKeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        return gen.generateKeyPair()
    }

    private fun generateCertificate(
        subjectCn: String,
        issuerCn: String,
        subjectKeyPair: KeyPair,
        signerKey: PrivateKey,
        isCa: Boolean,
        dnsSans: List<String>,
        ipSans: List<String>,
    ): X509Certificate {
        val now = Instant.now()
        val notBefore = now.minusSeconds(86_400L)
        val notAfter = now.plusSeconds(86_400L * 365L)

        val serial = BigInteger(63, SecureRandom()).abs().add(BigInteger.ONE)
        val sigAlg = derSequence(derOid(OID_SHA256_WITH_ECDSA))

        val extensions = mutableListOf<ByteArray>()
        if (isCa) {
            val basicConstraintsValue = derSequence(derBoolean(true))
            extensions.add(
                derSequence(
                    derOid(OID_BASIC_CONSTRAINTS),
                    derBoolean(true),
                    derOctetString(basicConstraintsValue),
                ),
            )
        }
        if (dnsSans.isNotEmpty() || ipSans.isNotEmpty()) {
            val generalNames = mutableListOf<ByteArray>()
            dnsSans.forEach { dns ->
                generalNames.add(derContextPrimitive(2, dns.toByteArray(StandardCharsets.US_ASCII)))
            }
            ipSans.forEach { ip ->
                val rawAddr = InetAddress.getByName(ip).address
                generalNames.add(derContextPrimitive(7, rawAddr))
            }
            extensions.add(
                derSequence(
                    derOid(OID_SAN),
                    derOctetString(derSequence(*generalNames.toTypedArray())),
                ),
            )
        }

        val tbsItems = mutableListOf(
            derContextConstructed(0, derInteger(BigInteger.valueOf(2L))), // v3
            derInteger(serial),
            sigAlg,
            derName(issuerCn),
            derSequence(derUtcTime(notBefore), derUtcTime(notAfter)),
            derName(subjectCn),
            subjectKeyPair.public.encoded,
        )
        if (extensions.isNotEmpty()) {
            tbsItems.add(derContextConstructed(3, derSequence(*extensions.toTypedArray())))
        }

        val tbsCert = derSequence(*tbsItems.toTypedArray())
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(signerKey)
            update(tbsCert)
        }.sign()

        val fullDer = derSequence(tbsCert, sigAlg, derBitString(sig))
        val factory = CertificateFactory.getInstance("X.509")
        return factory.generateCertificate(ByteArrayInputStream(fullDer)) as X509Certificate
    }

    private fun toPem(cert: X509Certificate): String {
        val base64 = Base64.getMimeEncoder(64, "\n".toByteArray(StandardCharsets.US_ASCII))
            .encodeToString(cert.encoded)
        return "-----BEGIN CERTIFICATE-----\n$base64\n-----END CERTIFICATE-----\n"
    }

    private fun derName(cn: String): ByteArray {
        val orgRdn = derSet(derSequence(derOid(OID_ORG), derUtf8String("doraemon")))
        val cnRdn = derSet(derSequence(derOid(OID_COMMON_NAME), derUtf8String(cn)))
        return derSequence(orgRdn, cnRdn)
    }

    private fun derSequence(vararg elements: ByteArray): ByteArray = derTag(0x30, concat(*elements))
    private fun derSet(vararg elements: ByteArray): ByteArray = derTag(0x31, concat(*elements))
    private fun derInteger(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())
    private fun derBoolean(value: Boolean): ByteArray = derTag(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))
    private fun derOctetString(bytes: ByteArray): ByteArray = derTag(0x04, bytes)
    private fun derUtf8String(text: String): ByteArray = derTag(0x0C, text.toByteArray(StandardCharsets.UTF_8))
    private fun derUtcTime(instant: Instant): ByteArray =
        derTag(0x17, UTC_TIME_FMT.format(instant).toByteArray(StandardCharsets.US_ASCII))

    private fun derBitString(bytes: ByteArray): ByteArray = derTag(0x03, concat(byteArrayOf(0x00), bytes))
    private fun derContextPrimitive(tagNum: Int, bytes: ByteArray): ByteArray = derTag(0x80 or tagNum, bytes)
    private fun derContextConstructed(tagNum: Int, bytes: ByteArray): ByteArray = derTag(0xA0 or tagNum, bytes)

    private fun derOid(arcs: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var value = arcs[i]
            val stack = IntArray(5)
            var count = 0
            stack[count++] = value and 0x7F
            value = value ushr 7
            while (value > 0) {
                stack[count++] = (value and 0x7F) or 0x80
                value = value ushr 7
            }
            for (j in count - 1 downTo 0) {
                out.write(stack[j])
            }
        }
        return derTag(0x06, out.toByteArray())
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 128 -> out.write(len)
            len < 256 -> {
                out.write(0x81)
                out.write(len)
            }
            len < 65_536 -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> throw IllegalArgumentException("DER element too large: $len")
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val result = ByteArray(total)
        var offset = 0
        for (part in parts) {
            System.arraycopy(part, 0, result, offset, part.size)
            offset += part.size
        }
        return result
    }
}
