package com.realcheck.wechat.adb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 纯 JDK DER 编码的 X.509v3 自签名证书生成器（SHA256withRSA），
 * 用于彻底移除仅在首次生成 ADB 证书时使用的 BouncyCastle 重型依赖。
 */
internal object SelfSignedX509Generator {

    // OIDs: sha256WithRSAEncryption = 1.2.840.113549.1.1.11
    private val OID_SHA256_WITH_RSA = intArrayOf(1, 2, 840, 113549, 1, 1, 11)
    private val OID_CN = intArrayOf(2, 5, 4, 3)
    private val OID_O = intArrayOf(2, 5, 4, 10)
    private val OID_C = intArrayOf(2, 5, 4, 6)

    fun generate(
        keyPair: KeyPair,
        commonName: String = "RealFriendChecker",
        organization: String = "RealCheck",
        country: String = "CN",
        validityDays: Long = 365L * 30L
    ): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 60 * 60 * 1000)
        val notAfter = Date(now + validityDays * 24L * 60 * 60 * 1000)
        val serial = BigInteger(64, SecureRandom()).abs().max(BigInteger.ONE)

        val sigAlgId = derSequence(derOid(OID_SHA256_WITH_RSA), derNull())
        val nameDer = derName(country, organization, commonName)
        val validityDer = derSequence(derTime(notBefore), derTime(notAfter))
        val spkiDer = keyPair.public.encoded // Already DER-encoded SubjectPublicKeyInfo

        val tbsCert = derSequence(
            derContextExplicit(0, derInteger(BigInteger.valueOf(2))), // v3 = 2
            derInteger(serial),
            sigAlgId,
            nameDer,
            validityDer,
            nameDer,
            spkiDer
        )

        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(keyPair.private)
        sig.update(tbsCert)
        val signatureBytes = sig.sign()

        val certDer = derSequence(
            tbsCert,
            sigAlgId,
            derBitString(signatureBytes)
        )

        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    private fun derName(c: String, o: String, cn: String): ByteArray {
        val rdns = listOf(
            derSet(derSequence(derOid(OID_C), derPrintableString(c))),
            derSet(derSequence(derOid(OID_O), derUtf8String(o))),
            derSet(derSequence(derOid(OID_CN), derUtf8String(cn)))
        )
        return derSequence(*rdns.toTypedArray())
    }

    private fun derTime(date: Date): ByteArray {
        val year = SimpleDateFormat("yyyy", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(date).toInt()
        return if (year in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            derTag(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII)) // UTCTime
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            derTag(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII)) // GeneralizedTime
        }
    }

    private fun derInteger(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())

    private fun derBitString(bytes: ByteArray): ByteArray {
        val content = ByteArray(bytes.size + 1)
        content[0] = 0x00 // unused bits = 0
        System.arraycopy(bytes, 0, content, 1, bytes.size)
        return derTag(0x03, content)
    }

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derOid(arcs: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val stack = IntArray(5)
            var idx = 0
            stack[idx++] = v and 0x7F
            v = v ushr 7
            while (v > 0) {
                stack[idx++] = (v and 0x7F) or 0x80
                v = v ushr 7
            }
            for (j in idx - 1 downTo 0) {
                out.write(stack[j])
            }
        }
        return derTag(0x06, out.toByteArray())
    }

    private fun derUtf8String(s: String): ByteArray = derTag(0x0C, s.toByteArray(Charsets.UTF_8))

    private fun derPrintableString(s: String): ByteArray = derTag(0x13, s.toByteArray(Charsets.US_ASCII))

    private fun derSequence(vararg items: ByteArray): ByteArray = derTag(0x30, concat(*items))

    private fun derSet(vararg items: ByteArray): ByteArray = derTag(0x31, concat(*items))

    private fun derContextExplicit(tagNumber: Int, inner: ByteArray): ByteArray =
        derTag(0xA0 or tagNumber, inner)

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        val len = content.size
        when {
            len < 0x80 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len ushr 16) and 0xFF)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val res = ByteArray(total)
        var pos = 0
        for (p in parts) {
            System.arraycopy(p, 0, res, pos, p.size)
            pos += p.size
        }
        return res
    }
}
