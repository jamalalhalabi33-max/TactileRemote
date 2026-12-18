package com.example.tv

import android.util.Base64
import com.example.storage.TvStorage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

object AndroidTvCertificateHelper {
    private val cacheMutex = Mutex()

    @Volatile
    private var cachedContextPair: Pair<SSLContext, X509Certificate>? = null

    suspend fun getOrCreateSslContext(storage: TvStorage): Pair<SSLContext, X509Certificate> {
        cachedContextPair?.let { return it }
        return cacheMutex.withLock {
            cachedContextPair?.let { return@withLock it }
            val (certB64, keyB64) = storage.getAtvCredentials()
            var loadedKeyPair: KeyPair? = null
            var loadedCert: X509Certificate? = null

            if (!certB64.isNullOrBlank() && !keyB64.isNullOrBlank()) {
                try {
                    val keyBytes = Base64.decode(keyB64, Base64.DEFAULT)
                    val certBytes = Base64.decode(certB64, Base64.DEFAULT)
                    val kf = KeyFactory.getInstance("RSA")
                    val privKey = kf.generatePrivate(PKCS8EncodedKeySpec(keyBytes))
                    val cf = CertificateFactory.getInstance("X.509")
                    val cert = cf.generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
                    loadedCert = cert
                    loadedKeyPair = KeyPair(cert.publicKey, privKey)
                } catch (_: Exception) {
                    loadedKeyPair = null
                    loadedCert = null
                }
            }

            val keyPair: KeyPair
            val cert: X509Certificate
            if (loadedKeyPair != null && loadedCert != null) {
                keyPair = loadedKeyPair
                cert = loadedCert
            } else {
                val kpg = KeyPairGenerator.getInstance("RSA")
                kpg.initialize(2048, SecureRandom())
                keyPair = kpg.generateKeyPair()
                val uniqueCn = "Tactile-" + java.util.UUID.randomUUID().toString().replace("-", "").take(8)
                cert = generateSelfSignedCertificate(keyPair, uniqueCn)
                storage.saveAtvCredentials(
                    certDerB64 = Base64.encodeToString(cert.encoded, Base64.NO_WRAP),
                    keyDerB64 = Base64.encodeToString(keyPair.private.encoded, Base64.NO_WRAP)
                )
            }

            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setKeyEntry("atv_client", keyPair.private, "tactile".toCharArray(), arrayOf(cert))
            }

            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, "tactile".toCharArray())
            }

            val trustAllManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            }

            val sslContext = SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, arrayOf<TrustManager>(trustAllManager), SecureRandom())
            }

            Pair(sslContext, cert).also { cachedContextPair = it }
        }
    }

    internal fun generateSelfSignedCertificate(keyPair: KeyPair, cn: String = "Tactile-Client"): X509Certificate {
        val tbsCert = createTbsCertificate(keyPair, cn)
        val sig = Signature.getInstance("SHA256withRSA").apply {
            initSign(keyPair.private)
            update(tbsCert)
        }
        val sigBytes = sig.sign()

        val certBos = ByteArrayOutputStream()
        certBos.write(0x30) // SEQUENCE
        val contentBos = ByteArrayOutputStream()
        contentBos.write(tbsCert)
        writeSha256WithRsaAlgorithmId(contentBos)
        writeBitString(contentBos, sigBytes)

        val fullBytes = contentBos.toByteArray()
        writeLength(certBos, fullBytes.size)
        certBos.write(fullBytes)

        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(certBos.toByteArray())) as X509Certificate
    }

    private fun createTbsCertificate(keyPair: KeyPair, cn: String): ByteArray {
        val bos = ByteArrayOutputStream()
        // Version [0] EXPLICIT INTEGER 2 (v3)
        bos.write(byteArrayOf(0xA0.toByte(), 0x03, 0x02, 0x01, 0x02))

        // Serial Number: positive INTEGER
        val serial = BigInteger(63, SecureRandom()).max(BigInteger.ONE)
        val serialBytes = serial.toByteArray()
        bos.write(0x02)
        writeLength(bos, serialBytes.size)
        bos.write(serialBytes)

        // Signature AlgorithmIdentifier (sha256WithRSAEncryption: 1.2.840.113549.1.1.11)
        writeSha256WithRsaAlgorithmId(bos)

        // Issuer: unique client CN
        val nameBytes = createSubjectName(cn)
        bos.write(nameBytes)

        // Validity: UTCTime 2024-01-01 to 2049-12-31
        val validityBos = ByteArrayOutputStream()
        validityBos.write(byteArrayOf(0x17, 0x0D))
        validityBos.write("240101000000Z".toByteArray(Charsets.US_ASCII))
        validityBos.write(byteArrayOf(0x17, 0x0D))
        validityBos.write("491231235959Z".toByteArray(Charsets.US_ASCII))

        bos.write(0x30)
        writeLength(bos, validityBos.size())
        bos.write(validityBos.toByteArray())

        // Subject: same as Issuer
        bos.write(nameBytes)

        // SubjectPublicKeyInfo
        bos.write(keyPair.public.encoded)

        val tbsFull = ByteArrayOutputStream()
        tbsFull.write(0x30)
        writeLength(tbsFull, bos.size())
        tbsFull.write(bos.toByteArray())

        return tbsFull.toByteArray()
    }

    private fun createSubjectName(cn: String): ByteArray {
        val cnBytes = cn.toByteArray(Charsets.UTF_8)
        val rdnSeq = ByteArrayOutputStream()
        val oidBytes = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)
        rdnSeq.write(oidBytes)
        rdnSeq.write(0x0C)
        writeLength(rdnSeq, cnBytes.size)
        rdnSeq.write(cnBytes)

        val setBos = ByteArrayOutputStream()
        setBos.write(0x30) // SEQUENCE
        writeLength(setBos, rdnSeq.size())
        setBos.write(rdnSeq.toByteArray())

        val setFull = ByteArrayOutputStream()
        setFull.write(0x31) // SET
        writeLength(setFull, setBos.size())
        setFull.write(setBos.toByteArray())

        val nameBos = ByteArrayOutputStream()
        nameBos.write(0x30) // SEQUENCE
        writeLength(nameBos, setFull.size())
        nameBos.write(setFull.toByteArray())

        return nameBos.toByteArray()
    }

    private fun writeSha256WithRsaAlgorithmId(out: ByteArrayOutputStream) {
        val seqBytes = byteArrayOf(
            0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B,
            0x05, 0x00
        )
        out.write(0x30)
        writeLength(out, seqBytes.size)
        out.write(seqBytes)
    }

    private fun writeBitString(out: ByteArrayOutputStream, bytes: ByteArray) {
        out.write(0x03)
        writeLength(out, bytes.size + 1)
        out.write(0x00)
        out.write(bytes)
    }

    private fun writeLength(out: ByteArrayOutputStream, length: Int) {
        if (length < 128) {
            out.write(length)
        } else if (length < 256) {
            out.write(0x81)
            out.write(length)
        } else {
            out.write(0x82)
            out.write((length shr 8) and 0xFF)
            out.write(length and 0xFF)
        }
    }
}
