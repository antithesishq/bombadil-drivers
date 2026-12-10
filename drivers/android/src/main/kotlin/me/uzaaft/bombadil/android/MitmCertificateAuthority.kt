package me.uzaaft.bombadil.android

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * Raw TLS ClientHello record peeked from a transparent TLS connection together
 * with the extracted SNI `host_name` (or `null` if absent/unparseable).
 */
internal class TlsClientHello(
    val record: ByteArray,
    val sniHost: String?,
)

/**
 * Ephemeral per-session root CA and cached per-host leaf certificate generator
 * backed exclusively by JDK `keytool` (zero external dependencies).
 *
 * Also provides pure-Kotlin TLS ClientHello peeking/SNI extraction and server-side
 * [SSLSocket] wrapping for both HTTP `CONNECT` and transparent TLS MITM handshakes.
 */
internal class MitmCertificateAuthority private constructor(
    private val tempDir: File,
    private val keytoolPath: String,
    private val storePassword: String,
    private val caKeystore: File,
    private val caPemFile: File,
    val certificate: X509Certificate,
    val subjectHash: String,
    val androidCertFile: File,
    private val log: (String) -> Unit,
) : Closeable {

    private val leafContexts = ConcurrentHashMap<String, SSLContext>()
    private val leafSeq = AtomicInteger(0)
    private val signLock = Any()

    /** Returns a cached server-side [SSLContext] signed by this CA for [rawHost]. */
    fun sslContextForHost(rawHost: String): SSLContext {
        val host = sanitizeHost(rawHost)
        return leafContexts.computeIfAbsent(host) { generateLeafContext(it) }
    }

    /**
     * Wraps an accepted transparent TLS [client] socket after [consumedRecord] was already
     * read for SNI inspection, replaying those bytes into JSSE and completing the handshake.
     */
    fun wrapTransparentTlsSocket(
        client: Socket,
        consumedRecord: ByteArray,
        sniHost: String,
        soTimeoutMs: Int,
    ): SSLSocket {
        val sslSocket = sslContextForHost(sniHost).socketFactory.createSocket(
            client,
            ByteArrayInputStream(consumedRecord),
            true,
        ) as SSLSocket
        sslSocket.soTimeout = soTimeoutMs
        sslSocket.useClientMode = false
        sslSocket.startHandshake()
        return sslSocket
    }

    /**
     * Wraps an accepted HTTP `CONNECT` [client] socket with a server-side TLS handshake
     * presenting a dynamically signed certificate for [host].
     */
    fun wrapConnectTlsSocket(
        client: Socket,
        host: String,
        port: Int,
        soTimeoutMs: Int,
    ): SSLSocket {
        val sslSocket = sslContextForHost(host).socketFactory.createSocket(
            client,
            host,
            port,
            true,
        ) as SSLSocket
        sslSocket.soTimeout = soTimeoutMs
        sslSocket.useClientMode = false
        sslSocket.startHandshake()
        return sslSocket
    }

    private fun generateLeafContext(host: String): SSLContext {
        val id = leafSeq.incrementAndGet()
        val leafP12 = File(tempDir, "leaf-$id.p12")
        val leafCsr = File(tempDir, "leaf-$id.csr")
        val leafPem = File(tempDir, "leaf-$id.pem")
        val sanExt = if (isIpLiteral(host)) "san=ip:$host" else "san=dns:$host"

        try {
            runKeytool(
                keytoolPath,
                "-genkeypair",
                "-alias", "leaf",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-dname", "CN=$host",
                "-startdate", "-1d",
                "-validity", "3",
                "-storetype", "PKCS12",
                "-keystore", leafP12.absolutePath,
                "-storepass", storePassword,
                "-keypass", storePassword,
            )
            runKeytool(
                keytoolPath,
                "-importcert",
                "-noprompt",
                "-alias", "ca",
                "-file", caPemFile.absolutePath,
                "-keystore", leafP12.absolutePath,
                "-storepass", storePassword,
            )
            runKeytool(
                keytoolPath,
                "-certreq",
                "-alias", "leaf",
                "-keystore", leafP12.absolutePath,
                "-storepass", storePassword,
                "-file", leafCsr.absolutePath,
            )
            synchronized(signLock) {
                runKeytool(
                    keytoolPath,
                    "-gencert",
                    "-alias", "ca",
                    "-keystore", caKeystore.absolutePath,
                    "-storepass", storePassword,
                    "-infile", leafCsr.absolutePath,
                    "-outfile", leafPem.absolutePath,
                    "-startdate", "-1d",
                    "-validity", "3",
                    "-ext", sanExt,
                    "-ext", "eku=serverAuth",
                    "-ext", "bc:c=ca:false",
                )
            }
            runKeytool(
                keytoolPath,
                "-importcert",
                "-noprompt",
                "-alias", "leaf",
                "-file", leafPem.absolutePath,
                "-keystore", leafP12.absolutePath,
                "-storepass", storePassword,
            )

            val pwChars = storePassword.toCharArray()
            val keyStore = KeyStore.getInstance("PKCS12")
            leafP12.inputStream().use { keyStore.load(it, pwChars) }

            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(keyStore, pwChars)

            return SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, SecureRandom())
            }
        } finally {
            leafP12.delete()
            leafCsr.delete()
            leafPem.delete()
        }
    }

    override fun close() {
        leafContexts.clear()
        runCatching { tempDir.deleteRecursively() }
            .onFailure { log("Failed to delete temp CA directory ${tempDir.path}: ${it.message}") }
    }

    companion object {
        const val TLS_HANDSHAKE_RECORD_TYPE = 0x16
        private const val MAX_TLS_RECORD_LEN = 16384

        private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
        private val SAFE_HOST_REGEX = Regex("""^[a-zA-Z0-9._:-]+$""")

        /** Generates a fresh ephemeral root CA and its Android `<subjectHash>.0` PEM file. */
        fun create(log: (String) -> Unit = {}): MitmCertificateAuthority {
            val tempDir = Files.createTempDirectory("bombadil-mitm-ca-").toFile()
            try {
                val keytoolPath = findKeytool()
                val pwBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
                val storePassword = pwBytes.joinToString("") { "%02x".format(it) }
                val caKeystore = File(tempDir, "ca.p12")
                val caPemFile = File(tempDir, "ca.pem")

                runKeytool(
                    keytoolPath,
                    "-genkeypair",
                    "-alias", "ca",
                    "-keyalg", "RSA",
                    "-keysize", "2048",
                    "-dname", "CN=Bombadil Ephemeral CA,O=Bombadil,C=US",
                    "-startdate", "-1d",
                    "-validity", "3",
                    "-storetype", "PKCS12",
                    "-keystore", caKeystore.absolutePath,
                    "-storepass", storePassword,
                    "-keypass", storePassword,
                    "-ext", "bc:c=ca:true",
                    "-ext", "ku:c=keyCertSign,cRLSign",
                )
                runKeytool(
                    keytoolPath,
                    "-exportcert",
                    "-rfc",
                    "-alias", "ca",
                    "-keystore", caKeystore.absolutePath,
                    "-storepass", storePassword,
                    "-file", caPemFile.absolutePath,
                )

                val certFactory = CertificateFactory.getInstance("X.509")
                val cert = caPemFile.inputStream().use {
                    certFactory.generateCertificate(it) as X509Certificate
                }
                val subjectHash = computeAndroidSubjectHash(cert)
                val androidCertFile = File(tempDir, "$subjectHash.0").apply {
                    writeBytes(caPemFile.readBytes())
                }

                return MitmCertificateAuthority(
                    tempDir = tempDir,
                    keytoolPath = keytoolPath,
                    storePassword = storePassword,
                    caKeystore = caKeystore,
                    caPemFile = caPemFile,
                    certificate = cert,
                    subjectHash = subjectHash,
                    androidCertFile = androidCertFile,
                    log = log,
                )
            } catch (e: Throwable) {
                tempDir.deleteRecursively()
                throw e
            }
        }

        /**
         * Computes Android/OpenSSL `X509_NAME_hash_old`: MD5 over the DER-encoded
         * subject `X500Principal`, taking the first 4 bytes as an unsigned 32-bit
         * little-endian integer formatted as 8 lowercase hex digits.
         */
        fun computeAndroidSubjectHash(cert: X509Certificate): String {
            val md = MessageDigest.getInstance("MD5").digest(cert.subjectX500Principal.encoded)
            val hash = (md[0].toLong() and 0xffL) or
                ((md[1].toLong() and 0xffL) shl 8) or
                ((md[2].toLong() and 0xffL) shl 16) or
                ((md[3].toLong() and 0xffL) shl 24)
            return "%08x".format(Locale.ROOT, hash)
        }

        /**
         * Reads the remainder of a TLS handshake record after [firstByte] (`0x16`) has
         * already been consumed, returning the full raw record and parsed SNI host.
         */
        fun peekClientHello(
            input: InputStream,
            firstByte: Int,
            log: (String) -> Unit = {},
        ): TlsClientHello? {
            val headerRest = input.readNBytes(4)
            if (headerRest.size < 4) return null
            val recordLen = readU16(headerRest, 2)
            if (recordLen <= 0 || recordLen > MAX_TLS_RECORD_LEN) {
                log("Rejecting invalid transparent TLS record length: $recordLen")
                return null
            }
            val payload = input.readNBytes(recordLen)
            if (payload.size < recordLen) return null

            val record = ByteArray(5 + recordLen)
            record[0] = firstByte.toByte()
            System.arraycopy(headerRest, 0, record, 1, 4)
            System.arraycopy(payload, 0, record, 5, recordLen)
            return TlsClientHello(record = record, sniHost = parseClientHelloSni(record))
        }

        /**
         * Extracts the TLS SNI `host_name` from a complete TLS ClientHello record
         * (starting with the 5-byte TLS record header `0x16 ...`), or returns `null`
         * if no SNI extension is present or the record is malformed.
         */
        fun parseClientHelloSni(record: ByteArray): String? {
            if (record.size < 5) return null
            if ((record[0].toInt() and 0xff) != TLS_HANDSHAKE_RECORD_TYPE) return null
            val recordLen = readU16(record, 3)
            val recordEnd = 5 + recordLen
            if (recordEnd > record.size || recordLen < 4) return null

            var pos = 5
            if ((record[pos].toInt() and 0xff) != 0x01) return null // ClientHello
            val handshakeLen = ((record[pos + 1].toInt() and 0xff) shl 16) or
                ((record[pos + 2].toInt() and 0xff) shl 8) or
                (record[pos + 3].toInt() and 0xff)
            pos += 4
            val handshakeEnd = minOf(recordEnd, pos + handshakeLen)

            // ClientVersion (2) + Random (32)
            pos += 2 + 32
            if (pos + 1 > handshakeEnd) return null

            // SessionID
            pos += 1 + (record[pos].toInt() and 0xff)
            if (pos + 2 > handshakeEnd) return null

            // CipherSuites
            pos += 2 + readU16(record, pos)
            if (pos + 1 > handshakeEnd) return null

            // CompressionMethods
            pos += 1 + (record[pos].toInt() and 0xff)
            if (pos + 2 > handshakeEnd) return null

            // Extensions
            val extensionsLen = readU16(record, pos)
            pos += 2
            val extensionsEnd = minOf(handshakeEnd, pos + extensionsLen)

            while (pos + 4 <= extensionsEnd) {
                val extType = readU16(record, pos)
                val extLen = readU16(record, pos + 2)
                pos += 4
                if (pos + extLen > extensionsEnd) return null

                if (extType == 0x0000 && extLen >= 2) {
                    val listLen = readU16(record, pos)
                    var p = pos + 2
                    val listEnd = minOf(pos + extLen, p + listLen)
                    while (p + 3 <= listEnd) {
                        val nameType = record[p].toInt() and 0xff
                        val nameLen = readU16(record, p + 1)
                        p += 3
                        if (p + nameLen > listEnd) return null
                        if (nameType == 0x00) {
                            return String(record, p, nameLen, Charsets.US_ASCII)
                        }
                        p += nameLen
                    }
                }
                pos += extLen
            }
            return null
        }

        private fun readU16(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

        private fun findKeytool(): String {
            val javaHome = System.getProperty("java.home")
            if (!javaHome.isNullOrBlank()) {
                val bin = File(javaHome, "bin/keytool")
                if (bin.isFile && bin.canExecute()) return bin.absolutePath
                val exe = File(javaHome, "bin/keytool.exe")
                if (exe.isFile && exe.canExecute()) return exe.absolutePath
            }
            return "keytool"
        }

        private fun sanitizeHost(rawHost: String): String {
            var h = rawHost.trim().lowercase(Locale.ROOT)
            if (h.startsWith("[") && h.endsWith("]")) {
                h = h.substring(1, h.length - 1)
            }
            h = h.trimEnd('.')
            if (h.isEmpty() || !SAFE_HOST_REGEX.matches(h) || h.length > 253) {
                return "localhost"
            }
            return h
        }

        private fun isIpLiteral(host: String): Boolean =
            IPV4_REGEX.matches(host) || ':' in host

        private fun runKeytool(keytoolPath: String, vararg args: String) {
            val command = listOf(keytoolPath) + args
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
            process.outputStream.close()
            val output = process.inputStream.bufferedReader().readText()
            val finished = process.waitFor(30, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                error("keytool timed out: ${args.firstOrNull()}")
            }
            check(process.exitValue() == 0) {
                "keytool ${args.firstOrNull()} exited with ${process.exitValue()}: ${output.trim()}"
            }
        }
    }
}
