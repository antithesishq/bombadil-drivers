package me.uzaaft.bombadil.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.LinkedHashMap
import java.util.Locale
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

internal class TlsClientHello(val record: ByteArray, val sniHost: String?)

/** Ephemeral root CA + fast in-memory per-host leaf certs (zero `keytool` forks), plus TLS ClientHello SNI peeking. */
internal class MitmCertificateAuthority private constructor(
    private val tempDir: File,
    private val caPrivateKey: PrivateKey,
    private val caIssuerDer: ByteArray,
    private val leafKeyPair: KeyPair,
    private val storePassword: CharArray,
    val certificate: X509Certificate,
    val subjectHash: String,
    val androidCertFile: File,
    private val log: (String) -> Unit,
) : Closeable {
    private val leafLock = Any()
    private val leafContexts = object : LinkedHashMap<String, SSLContext>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, SSLContext>?): Boolean = size > MAX_CACHED_LEAF_CONTEXTS
    }
    private val rng = SecureRandom()

    fun sslContextForHost(rawHost: String): SSLContext {
        val key = sanitizeHost(rawHost)
        synchronized(leafLock) { leafContexts[key]?.let { return it } }
        val created = generateLeafContext(key)
        synchronized(leafLock) { return leafContexts.getOrPut(key) { created } }
    }

    fun wrapTransparentTlsSocket(client: Socket, consumedRecord: ByteArray, sniHost: String, soTimeoutMs: Int): SSLSocket =
        (sslContextForHost(sniHost).socketFactory.createSocket(client, ByteArrayInputStream(consumedRecord), true) as SSLSocket)
            .apply { soTimeout = soTimeoutMs; useClientMode = false; startHandshake() }

    fun wrapConnectTlsSocket(client: Socket, host: String, port: Int, soTimeoutMs: Int): SSLSocket =
        (sslContextForHost(host).socketFactory.createSocket(client, host, port, true) as SSLSocket)
            .apply { soTimeout = soTimeoutMs; useClientMode = false; startHandshake() }

    private fun generateLeafContext(host: String): SSLContext {
        val now = Instant.now()
        val subjectDer = derName(listOf(OID_CN to host.take(MAX_CN_LENGTH)))
        val sanEntry = if (IPV4_REGEX.matches(host) || ':' in host) {
            val ipBytes = runCatching { InetAddress.getByName(host).address }.getOrNull()
            if (ipBytes != null) derTag(0x87, ipBytes) else derTag(0x82, host.toByteArray(Charsets.US_ASCII))
        } else {
            derTag(0x82, host.toByteArray(Charsets.US_ASCII))
        }
        val extensions = listOf(
            derExtension(OID_BASIC_CONSTRAINTS, critical = true, value = derSeq()),
            derExtension(OID_KEY_USAGE, critical = true, value = derBitString(byteArrayOf(0xA0.toByte()), unusedBits = 5)),
            derExtension(OID_EXT_KEY_USAGE, critical = false, value = derSeq(derOid(OID_SERVER_AUTH))),
            derExtension(OID_SUBJECT_ALT_NAME, critical = false, value = derSeq(sanEntry)),
        )
        val leafCert = signCertificate(
            serial = randomSerial(rng),
            issuerDer = caIssuerDer,
            subjectDer = subjectDer,
            subjectPublicKey = leafKeyPair.public,
            signerPrivateKey = caPrivateKey,
            notBefore = now.minus(1, ChronoUnit.DAYS),
            notAfter = now.plus(3, ChronoUnit.DAYS),
            extensions = extensions,
        )
        val ks = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("leaf", leafKeyPair.private, storePassword, arrayOf(leafCert, certificate))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, storePassword) }
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, rng) }
    }

    override fun close() {
        synchronized(leafLock) { leafContexts.clear() }
        runCatching { tempDir.deleteRecursively() }.onFailure { log("Failed to delete temp CA directory ${tempDir.path}: ${it.message}") }
    }

    companion object {
        const val TLS_HANDSHAKE_RECORD_TYPE = 0x16
        private const val MAX_TLS_RECORD_LEN = 16384
        private const val MAX_CACHED_LEAF_CONTEXTS = 256
        private const val MAX_CN_LENGTH = 64
        private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
        private val SAFE_HOST_REGEX = Regex("""^[a-zA-Z0-9._:-]+$""")
        private val UTC_TIME_FMT = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)

        private val OID_SHA256_WITH_RSA = intArrayOf(1, 2, 840, 113549, 1, 1, 11)
        private val OID_CN = intArrayOf(2, 5, 4, 3)
        private val OID_C = intArrayOf(2, 5, 4, 6)
        private val OID_O = intArrayOf(2, 5, 4, 10)
        private val OID_KEY_USAGE = intArrayOf(2, 5, 29, 15)
        private val OID_SUBJECT_ALT_NAME = intArrayOf(2, 5, 29, 17)
        private val OID_BASIC_CONSTRAINTS = intArrayOf(2, 5, 29, 19)
        private val OID_EXT_KEY_USAGE = intArrayOf(2, 5, 29, 37)
        private val OID_SERVER_AUTH = intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 1)

        fun create(log: (String) -> Unit = {}): MitmCertificateAuthority {
            val tempDir = Files.createTempDirectory("bombadil-mitm-ca-").toFile()
            try {
                val rng = SecureRandom()
                val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, rng) }
                val caKeyPair = kpg.generateKeyPair()
                val leafKeyPair = kpg.generateKeyPair()
                val now = Instant.now()
                val caNameDer = derName(
                    listOf(
                        OID_C to "US",
                        OID_O to "Bombadil",
                        OID_CN to "Bombadil Ephemeral CA",
                    ),
                )
                val caExtensions = listOf(
                    derExtension(OID_BASIC_CONSTRAINTS, critical = true, value = derSeq(derTag(0x01, byteArrayOf(0xFF.toByte())))),
                    derExtension(OID_KEY_USAGE, critical = true, value = derBitString(byteArrayOf(0x06), unusedBits = 1)),
                )
                val caCert = signCertificate(
                    serial = randomSerial(rng),
                    issuerDer = caNameDer,
                    subjectDer = caNameDer,
                    subjectPublicKey = caKeyPair.public,
                    signerPrivateKey = caKeyPair.private,
                    notBefore = now.minus(1, ChronoUnit.DAYS),
                    notAfter = now.plus(3, ChronoUnit.DAYS),
                    extensions = caExtensions,
                )
                val hash = computeAndroidSubjectHash(caCert)
                val pem = encodePem(caCert.encoded)
                val androidCert = File(tempDir, "$hash.0").apply { writeText(pem, Charsets.US_ASCII) }
                val pw = ByteArray(16).also(rng::nextBytes).joinToString("") { "%02x".format(it) }.toCharArray()
                return MitmCertificateAuthority(
                    tempDir, caKeyPair.private, caNameDer, leafKeyPair, pw, caCert, hash, androidCert, log,
                )
            } catch (e: Throwable) {
                tempDir.deleteRecursively()
                throw e
            }
        }

        fun computeAndroidSubjectHash(cert: X509Certificate): String {
            val md = MessageDigest.getInstance("MD5").digest(cert.subjectX500Principal.encoded)
            val hash = (md[0].toLong() and 0xffL) or ((md[1].toLong() and 0xffL) shl 8) or
                ((md[2].toLong() and 0xffL) shl 16) or ((md[3].toLong() and 0xffL) shl 24)
            return "%08x".format(Locale.ROOT, hash)
        }

        fun peekClientHello(input: InputStream, firstByte: Int, log: (String) -> Unit = {}): TlsClientHello? {
            val hdr = input.readNBytes(4)
            if (hdr.size < 4) return null
            val len = u16(hdr, 2)
            if (len !in 1..MAX_TLS_RECORD_LEN) { log("Rejecting invalid transparent TLS record length: $len"); return null }
            val payload = input.readNBytes(len)
            if (payload.size < len) return null
            val record = ByteArray(5 + len).also {
                it[0] = firstByte.toByte(); System.arraycopy(hdr, 0, it, 1, 4); System.arraycopy(payload, 0, it, 5, len)
            }
            return TlsClientHello(record, parseClientHelloSni(record))
        }

        fun parseClientHelloSni(record: ByteArray): String? {
            if (record.size < 5 || (record[0].toInt() and 0xff) != TLS_HANDSHAKE_RECORD_TYPE) return null
            val recordLen = u16(record, 3)
            val recordEnd = 5 + recordLen
            if (recordEnd > record.size || recordLen < 4 || (record[5].toInt() and 0xff) != 0x01) return null
            val hsLen = ((record[6].toInt() and 0xff) shl 16) or ((record[7].toInt() and 0xff) shl 8) or (record[8].toInt() and 0xff)
            val hsEnd = minOf(recordEnd, 9 + hsLen)
            var pos = 9 + 34 // ClientVersion(2) + Random(32)
            if (pos + 1 > hsEnd) return null
            pos += 1 + (record[pos].toInt() and 0xff) // SessionID
            if (pos + 2 > hsEnd) return null
            pos += 2 + u16(record, pos) // CipherSuites
            if (pos + 1 > hsEnd) return null
            pos += 1 + (record[pos].toInt() and 0xff) // CompressionMethods
            if (pos + 2 > hsEnd) return null
            val extEnd = minOf(hsEnd, pos + 2 + u16(record, pos))
            pos += 2
            while (pos + 4 <= extEnd) {
                val type = u16(record, pos); val len = u16(record, pos + 2); pos += 4
                if (pos + len > extEnd) return null
                if (type == 0x0000 && len >= 2) {
                    var p = pos + 2
                    val listEnd = minOf(pos + len, p + u16(record, pos))
                    while (p + 3 <= listEnd) {
                        val nameType = record[p].toInt() and 0xff; val nameLen = u16(record, p + 1); p += 3
                        if (p + nameLen > listEnd) return null
                        if (nameType == 0x00) return String(record, p, nameLen, Charsets.US_ASCII)
                        p += nameLen
                    }
                }
                pos += len
            }
            return null
        }

        private fun signCertificate(
            serial: BigInteger,
            issuerDer: ByteArray,
            subjectDer: ByteArray,
            subjectPublicKey: PublicKey,
            signerPrivateKey: PrivateKey,
            notBefore: Instant,
            notAfter: Instant,
            extensions: List<ByteArray>,
        ): X509Certificate {
            val algId = derSeq(derOid(OID_SHA256_WITH_RSA), derTag(0x05, ByteArray(0)))
            val version = derTag(0xA0, derInt(BigInteger.valueOf(2)))
            val validity = derSeq(derUtcTime(notBefore), derUtcTime(notAfter))
            val extBlock = derTag(0xA3, derSeq(*extensions.toTypedArray()))
            val tbs = derSeq(version, derInt(serial), algId, issuerDer, validity, subjectDer, subjectPublicKey.encoded, extBlock)
            val sigBytes = Signature.getInstance("SHA256withRSA").apply {
                initSign(signerPrivateKey)
                update(tbs)
            }.sign()
            val certDer = derSeq(tbs, algId, derBitString(sigBytes, unusedBits = 0))
            return CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        }

        private fun randomSerial(rng: SecureRandom): BigInteger = BigInteger(63, rng).max(BigInteger.ONE)

        private fun encodePem(der: ByteArray): String = buildString {
            append("-----BEGIN CERTIFICATE-----\n")
            append(Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII)).encodeToString(der))
            append("\n-----END CERTIFICATE-----\n")
        }

        private fun derTag(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(content.size + 6)
            out.write(tag)
            val len = content.size
            when {
                len < 0x80 -> out.write(len)
                len <= 0xFF -> { out.write(0x81); out.write(len) }
                len <= 0xFFFF -> { out.write(0x82); out.write(len shr 8); out.write(len and 0xFF) }
                else -> { out.write(0x83); out.write(len shr 16); out.write((len shr 8) and 0xFF); out.write(len and 0xFF) }
            }
            out.write(content)
            return out.toByteArray()
        }

        private fun derSeq(vararg items: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            for (item in items) out.write(item)
            return derTag(0x30, out.toByteArray())
        }

        private fun derSet(vararg items: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            for (item in items) out.write(item)
            return derTag(0x31, out.toByteArray())
        }

        private fun derInt(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())

        private fun derBitString(bytes: ByteArray, unusedBits: Int): ByteArray =
            derTag(0x03, ByteArray(bytes.size + 1).also { it[0] = unusedBits.toByte(); System.arraycopy(bytes, 0, it, 1, bytes.size) })

        private fun derOid(arcs: IntArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(arcs[0] * 40 + arcs[1])
            for (i in 2 until arcs.size) {
                var v = arcs[i]
                val tmp = IntArray(5)
                var n = 0
                tmp[n++] = v and 0x7F
                v = v ushr 7
                while (v > 0) {
                    tmp[n++] = (v and 0x7F) or 0x80
                    v = v ushr 7
                }
                for (j in n - 1 downTo 0) out.write(tmp[j])
            }
            return derTag(0x06, out.toByteArray())
        }

        private fun derUtcTime(instant: Instant): ByteArray =
            derTag(0x17, UTC_TIME_FMT.format(instant).toByteArray(Charsets.US_ASCII))

        private fun derName(rdns: List<Pair<IntArray, String>>): ByteArray = derSeq(
            *rdns.map { (oid, value) ->
                val strTag = if (oid.contentEquals(OID_C)) 0x13 else 0x0C // PrintableString for C, UTF8String otherwise
                derSet(derSeq(derOid(oid), derTag(strTag, value.toByteArray(Charsets.UTF_8))))
            }.toTypedArray(),
        )

        private fun derExtension(oid: IntArray, critical: Boolean, value: ByteArray): ByteArray =
            if (critical) derSeq(derOid(oid), derTag(0x01, byteArrayOf(0xFF.toByte())), derTag(0x04, value))
            else derSeq(derOid(oid), derTag(0x04, value))

        private fun u16(b: ByteArray, off: Int): Int = ((b[off].toInt() and 0xff) shl 8) or (b[off + 1].toInt() and 0xff)

        private fun sanitizeHost(rawHost: String): String =
            rawHost.trim().lowercase(Locale.ROOT).removeSurrounding("[", "]").trimEnd('.')
                .takeIf { it.isNotEmpty() && SAFE_HOST_REGEX.matches(it) && it.length <= 253 } ?: "localhost"
    }
}
