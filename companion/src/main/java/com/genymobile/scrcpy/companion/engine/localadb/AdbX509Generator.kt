package com.genymobile.scrcpy.companion.engine.localadb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Loads the persisted ADB RSA private key (PKCS#8 PEM) and generates a deterministic
 * self-signed X.509 v3 certificate in pure ASN.1 DER without requiring BouncyCastle.
 */
object AdbX509Generator {

    data class TlsIdentity(
        val privateKey: PrivateKey,
        val publicKey: PublicKey,
        val certificate: X509Certificate,
    )

    fun loadOrBuildIdentity(privKeyFile: File): TlsIdentity {
        val pem = privKeyFile.readText(Charsets.UTF_8)
        val b64 = pem
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace("\\s+".toRegex(), "")
        val der = Base64.getDecoder().decode(b64)
        val kf = KeyFactory.getInstance("RSA")
        val privKey = kf.generatePrivate(PKCS8EncodedKeySpec(der)) as RSAPrivateCrtKey
        val pubKey = kf.generatePublic(RSAPublicKeySpec(privKey.modulus, privKey.publicExponent))
        val cert = buildSelfSignedX509(privKey, pubKey)
        return TlsIdentity(privKey, pubKey, cert)
    }

    fun spkiSha256Hex(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun buildSelfSignedX509(privKey: PrivateKey, pubKey: PublicKey): X509Certificate {
        val sha256WithRsaOid = derOid(byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x0b))
        val sigAlgId = derSeq(sha256WithRsaOid + derNull())

        val version = derExplicit(0, derInteger(BigInteger.valueOf(2))) // v3
        val serialBytes = ByteArray(8).also { SecureRandom().nextBytes(it) }
        serialBytes[0] = (serialBytes[0].toInt() and 0x7f).toByte()
        if (serialBytes[0] == 0.toByte()) serialBytes[0] = 1
        val serial = derInteger(BigInteger(1, serialBytes))

        val cnOid = derOid(byteArrayOf(0x55, 0x04, 0x03))
        val cnAttr = derSeq(cnOid + derUtf8String("SidekickCompanion"))
        val name = derSeq(derSet(cnAttr))

        val now = System.currentTimeMillis()
        val notBefore = derUtcTime(Date(now - 86_400_000L))
        val notAfter = derUtcTime(Date(now + 10L * 365L * 86_400_000L))
        val validity = derSeq(notBefore + notAfter)

        val spki = pubKey.encoded
        val tbsCert = derSeq(version + serial + sigAlgId + name + validity + name + spki)

        val sig = Signature.getInstance("SHA256withRSA").apply {
            initSign(privKey)
            update(tbsCert)
        }.sign()

        val certBytes = derSeq(tbsCert + sigAlgId + derBitString(sig))
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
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
            else -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xff)
                out.write(len and 0xff)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun derSeq(content: ByteArray) = derTag(0x30, content)
    private fun derSet(content: ByteArray) = derTag(0x31, content)
    private fun derExplicit(num: Int, content: ByteArray) = derTag(0xA0 or num, content)
    private fun derInteger(value: BigInteger) = derTag(0x02, value.toByteArray())
    private fun derOid(encoded: ByteArray) = derTag(0x06, encoded)
    private fun derNull() = byteArrayOf(0x05, 0x00)
    private fun derUtf8String(s: String) = derTag(0x0C, s.toByteArray(Charsets.UTF_8))

    private fun derBitString(bytes: ByteArray): ByteArray {
        val content = ByteArray(bytes.size + 1)
        content[0] = 0
        System.arraycopy(bytes, 0, content, 1, bytes.size)
        return derTag(0x03, content)
    }

    private fun derUtcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTag(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }
}
