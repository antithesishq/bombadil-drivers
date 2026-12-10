package me.uzaaft.bombadil.android

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext

data class HttpErrorEvent(
    val method: String,
    val url: String,
    val status: Int,
    val tsMs: Long,
)

data class BlockedRequestEvent(
    val method: String,
    val host: String,
    val url: String,
    val reason: String,
    val tsMs: Long,
)

/**
 * Host-side HTTP/HTTPS proxy & bug oracle for Android apps (strictly opt-in).
 *
 * Listens on a single loopback port (`127.0.0.1:0`) supporting:
 * - Plain HTTP proxy requests (`GET http://...`) and transparent port-80 HTTP requests (`GET /...` + `Host:`)
 * - HTTP `CONNECT host:port` tunneling (raw TCP tunnel in non-root mode, TLS MITM when CA is active)
 * - Transparent TLS (`0x16` ClientHello) via SNI inspection and [MitmCertificateAuthority]
 *
 * Enforces `allowedHosts` / `blockedHosts` containment and records upstream HTTP `>= 400`
 * responses in a bounded per-step error queue. Device plumbing (ADB reverse, global proxy,
 * Conscrypt APEX CA mount, UID-scoped `iptables`) is delegated to [AndroidProxyDevice].
 *
 * Note: [mitmRoot] is incompatible with apps that enforce TLS certificate pinning
 * (`CertificatePinner` / `network_security_config` pin-set). Falls back cleanly to non-root
 * `settings put global http_proxy` if root or CA mount is unavailable.
 */
class HttpProxyOracle(
    private val adb: Adb,
    packageName: String,
    private val enabled: Boolean = false,
    private val mitmRoot: Boolean = false,
    allowedHosts: Set<String> = emptySet(),
    blockedHosts: Set<String> = emptySet(),
    private val upstreamTimeoutMs: Long = DEFAULT_UPSTREAM_TIMEOUT_MS,
    private val log: (String) -> Unit = {},
) : Closeable {

    init {
        require(upstreamTimeoutMs > 0L) { "upstreamTimeoutMs must be positive: $upstreamTimeoutMs" }
    }

    private val normalizedAllowedHosts: Set<String> = allowedHosts.map(::normalizeHostPattern).filter { it.isNotEmpty() }.toSet()
    private val normalizedBlockedHosts: Set<String> = blockedHosts.map(::normalizeHostPattern).filter { it.isNotEmpty() }.toSet()
    private val device = AndroidProxyDevice(adb, packageName, log)

    private val lifecycleLock = Any()
    private val eventsLock = Any()
    private val httpErrors = ArrayList<HttpErrorEvent>()
    private val blockedRequests = ArrayList<BlockedRequestEvent>()

    @Volatile private var active = false
    @Volatile private var boundPort: Int? = null
    @Volatile private var rootMitm = false
    @Volatile private var closing = false

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workers: ExecutorService? = null
    @Volatile private var ca: MitmCertificateAuthority? = null

    // Test hooks (internal, unused in production).
    @Volatile internal var upstreamSslContext: SSLContext? = null
    @Volatile internal var upstreamTargetResolver: ((scheme: String, host: String, port: Int) -> Pair<String, Int>)? = null

    private var cachedHttpClient: HttpClient? = null
    private var cachedHttpClientSsl: SSLContext? = null

    val isActive: Boolean get() = active
    val localPort: Int? get() = boundPort
    val rootMitmActive: Boolean get() = rootMitm

    internal val caCertificate: X509Certificate? get() = ca?.certificate
    internal val caSubjectHash: String? get() = ca?.subjectHash

    fun start(): Boolean {
        if (!enabled) return false
        synchronized(lifecycleLock) {
            if (active) return true
            closing = false
            try {
                // Check/request root before `adb reverse`, as `adb root` restarts adbd and drops tunnels.
                val useRootMitm = mitmRoot && (device.ensureRoot() || run {
                    log("Root unavailable on ${adb.serial}; falling back to non-root HTTP proxy mode")
                    false
                })

                val port = bindAndStartProxyLocked(initializeCa = useRootMitm)
                device.setupReverse(port)

                if (useRootMitm) {
                    val activeCa = checkNotNull(ca) { "Ephemeral CA not initialized" }
                    if (device.installRootMitm(activeCa, port)) {
                        rootMitm = true
                    } else {
                        log("Root MITM device setup failed on ${adb.serial}; falling back to non-root HTTP proxy mode")
                        device.teardownRootMitm()
                        ca?.close()
                        ca = null
                        rootMitm = false
                        device.installGlobalProxy(port)
                    }
                } else {
                    device.installGlobalProxy(port)
                }

                active = true
                return true
            } catch (e: Throwable) {
                log("Failed to start HttpProxyOracle on ${adb.serial}: ${e.message}")
                closeLocked()
                return false
            }
        }
    }

    /**
     * Starts only the local proxy listener (and optional ephemeral CA) without touching ADB.
     * Intended for JVM unit tests of the proxy and MITM engine.
     */
    internal fun startProxyOnly(initializeCa: Boolean = false): Int = synchronized(lifecycleLock) {
        if (active && boundPort != null) return boundPort!!
        closing = false
        val port = bindAndStartProxyLocked(initializeCa = initializeCa)
        rootMitm = initializeCa && ca != null
        active = true
        port
    }

    fun drainHttpErrors(): List<HttpErrorEvent> = synchronized(eventsLock) {
        if (httpErrors.isEmpty()) return emptyList()
        httpErrors.toList().also { httpErrors.clear() }
    }

    fun drainBlockedRequests(): List<BlockedRequestEvent> = synchronized(eventsLock) {
        if (blockedRequests.isEmpty()) return emptyList()
        blockedRequests.toList().also { blockedRequests.clear() }
    }

    override fun close() = synchronized(lifecycleLock) { closeLocked() }

    private fun closeLocked() {
        closing = true
        active = false
        rootMitm = false

        runCatching { serverSocket?.close() }
        serverSocket = null
        boundPort = null

        acceptThread?.interrupt()
        acceptThread = null

        workers?.let { pool ->
            pool.shutdownNow()
            runCatching { pool.awaitTermination(2, TimeUnit.SECONDS) }
        }
        workers = null

        device.teardown()

        runCatching { ca?.close() }
        ca = null
    }

    private fun bindAndStartProxyLocked(initializeCa: Boolean): Int {
        if (initializeCa && ca == null) {
            ca = MitmCertificateAuthority.create(log)
        }
        val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        serverSocket = server
        boundPort = port

        val workerSeq = AtomicInteger(0)
        val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "bombadil-http-proxy-worker-${workerSeq.incrementAndGet()}").apply { isDaemon = true }
        }
        workers = pool

        acceptThread = Thread({ acceptLoop(server, pool) }, "bombadil-http-proxy-accept-$port").apply {
            isDaemon = true
            start()
        }
        return port
    }

    private fun acceptLoop(server: ServerSocket, pool: ExecutorService) {
        while (!closing && !server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: SocketException) {
                break
            } catch (e: Throwable) {
                if (!closing) log("Proxy accept error: ${e.message}")
                break
            }
            if (closing) {
                runCatching { client.close() }
                break
            }
            try {
                pool.execute { handleClient(client) }
            } catch (_: Throwable) {
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = CLIENT_SOCKET_TIMEOUT_MS
            client.tcpNoDelay = true
            val rawIn = client.getInputStream()
            val peekStream = PushbackInputStream(rawIn, 1)
            val firstByte = peekStream.read()
            if (firstByte == -1) return

            if (firstByte == MitmCertificateAuthority.TLS_HANDSHAKE_RECORD_TYPE) {
                handleTransparentTls(client, rawIn, firstByte)
            } else {
                peekStream.unread(firstByte)
                handleHttpConnection(client, peekStream, client.getOutputStream(), isTls = false, defaultHost = null, defaultPort = 80)
            }
        } catch (_: EOFException) {
            // Normal client disconnect.
        } catch (_: SocketException) {
            // Normal close/reset.
        } catch (_: SocketTimeoutException) {
            // Normal idle keep-alive timeout.
        } catch (e: Throwable) {
            if (!closing) log("Proxy connection error: ${e.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun handleTransparentTls(client: Socket, rawIn: InputStream, firstByte: Int) {
        val hello = MitmCertificateAuthority.peekClientHello(rawIn, firstByte, log) ?: return
        val sniHost = hello.sniHost
        if (sniHost.isNullOrBlank()) {
            log("Transparent TLS connection without SNI; closing")
            return
        }
        val normalizedHost = normalizeHost(sniHost)
        if (blockIfDisallowed("TLS", normalizedHost, "https://$normalizedHost/")) return

        val activeCa = ca ?: run {
            log("Transparent TLS received for $sniHost without active CA; closing")
            return
        }
        activeCa.wrapTransparentTlsSocket(client, hello.record, sniHost, CLIENT_SOCKET_TIMEOUT_MS).use { tlsClient ->
            handleHttpConnection(
                socket = tlsClient,
                input = tlsClient.getInputStream(),
                output = tlsClient.getOutputStream(),
                isTls = true,
                defaultHost = sniHost,
                defaultPort = 443,
            )
        }
    }

    private fun handleHttpConnection(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        isTls: Boolean,
        defaultHost: String?,
        defaultPort: Int,
    ) {
        while (!closing && !socket.isClosed) {
            val requestLine = readHttpLine(input) ?: return
            if (requestLine.isEmpty()) return

            val parts = requestLine.split(' ', limit = 3)
            if (parts.size < 2) {
                writeSimpleResponse(output, 400, "text/plain", "Bad Request")
                return
            }
            val method = parts[0].uppercase(Locale.ROOT)
            val target = parts[1]
            val httpVersion = parts.getOrNull(2)?.uppercase(Locale.ROOT) ?: "HTTP/1.1"
            val headers = readHttpHeaders(input) ?: return

            if (method == "CONNECT" && !isTls) {
                handleConnect(socket, output, target)
                return
            }

            val bodyBytes = readHttpBody(input, headers)
            val resolved = resolveRequestTarget(target, headers, isTls, defaultHost, defaultPort) ?: run {
                writeSimpleResponse(output, 400, "text/plain", "Missing Host")
                return
            }
            if (blockIfDisallowed(method, resolved.host, resolved.fullUrl, output)) return

            val closeAfterResponse = shouldCloseConnection(httpVersion, headers)
            val keepAlive = forwardUpstream(method, resolved, headers, bodyBytes, output, closeAfterResponse)
            if (!keepAlive) return
        }
    }

    private fun handleConnect(clientSocket: Socket, output: OutputStream, authority: String) {
        val (host, port) = parseHostPort(authority, 443)
        val normalizedHost = normalizeHost(host)
        if (normalizedHost.isEmpty()) {
            writeSimpleResponse(output, 400, "text/plain", "Invalid CONNECT target")
            return
        }
        if (blockIfDisallowed("CONNECT", normalizedHost, "https://$normalizedHost:$port", output)) return

        val activeCa = ca
        if (activeCa != null) {
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
            activeCa.wrapConnectTlsSocket(clientSocket, normalizedHost, port, CLIENT_SOCKET_TIMEOUT_MS).use { tlsClient ->
                handleHttpConnection(
                    socket = tlsClient,
                    input = tlsClient.getInputStream(),
                    output = tlsClient.getOutputStream(),
                    isTls = true,
                    defaultHost = normalizedHost,
                    defaultPort = port,
                )
            }
            return
        }

        // Non-root mode: raw TCP tunnel so HTTPS still works while host containment is enforced.
        val (targetHost, targetPort) = upstreamTargetResolver?.invoke("https", normalizedHost, port) ?: (normalizedHost to port)
        val upstream = Socket()
        try {
            upstream.connect(
                InetSocketAddress(targetHost, targetPort),
                upstreamTimeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            )
            upstream.soTimeout = TUNNEL_SOCKET_TIMEOUT_MS
            upstream.tcpNoDelay = true
        } catch (e: Throwable) {
            runCatching { upstream.close() }
            writeSimpleResponse(output, 502, "text/plain", "Upstream connect failed: ${e.message}")
            return
        }

        upstream.use { targetSocket ->
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
            clientSocket.soTimeout = TUNNEL_SOCKET_TIMEOUT_MS
            tunnelBidirectional(clientSocket, targetSocket)
        }
    }

    private fun tunnelBidirectional(client: Socket, upstream: Socket) {
        val done = AtomicBoolean(false)
        fun finishSide(halfClosed: Socket) {
            runCatching { halfClosed.shutdownOutput() }
            if (done.getAndSet(true)) {
                runCatching { client.close() }
                runCatching { upstream.close() }
            }
        }
        val forwarder = Thread({
            try {
                client.getInputStream().copyTo(upstream.getOutputStream())
            } catch (_: Throwable) {
                // Connection closed.
            } finally {
                finishSide(upstream)
            }
        }, "bombadil-http-tunnel").apply {
            isDaemon = true
            start()
        }
        try {
            upstream.getInputStream().copyTo(client.getOutputStream())
        } catch (_: Throwable) {
            // Connection closed.
        } finally {
            finishSide(client)
            runCatching { forwarder.join(2_000) }
        }
    }

    private fun forwardUpstream(
        method: String,
        target: ResolvedTarget,
        headers: List<Pair<String, String>>,
        bodyBytes: ByteArray,
        clientOutput: OutputStream,
        closeAfterResponse: Boolean,
    ): Boolean {
        val (targetHost, targetPort) = upstreamTargetResolver?.invoke(target.scheme, target.host, target.port)
            ?: (target.host to target.port)
        val requestBuilder = HttpRequest.newBuilder()
            .uri(buildUri(target.scheme, targetHost, targetPort, target.pathAndQuery))
            .timeout(Duration.ofMillis(upstreamTimeoutMs))

        for ((name, value) in headers) {
            if (name.lowercase(Locale.ROOT) !in RESTRICTED_REQUEST_HEADERS) {
                runCatching { requestBuilder.header(name, value) }
            }
        }
        val publisher = if (bodyBytes.isEmpty()) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(bodyBytes)
        requestBuilder.method(method, publisher)

        val response: HttpResponse<InputStream> = try {
            getHttpClient().send(requestBuilder.build(), HttpResponse.BodyHandlers.ofInputStream())
        } catch (_: HttpTimeoutException) {
            writeSimpleResponse(clientOutput, 504, "text/plain", "Gateway Timeout")
            return false
        } catch (e: Throwable) {
            writeSimpleResponse(clientOutput, 502, "text/plain", "Bad Gateway: ${e.message}")
            return false
        }

        val status = response.statusCode()
        if (status >= 400) {
            recordHttpError(HttpErrorEvent(method, target.fullUrl, status, System.currentTimeMillis()))
        }

        val connectionHeader = if (closeAfterResponse) "Connection: close\r\n" else "Connection: keep-alive\r\n"
        val expectedContentLength = response.headers().firstValueAsLong("content-length")

        response.body().use { upstreamBody ->
            val headerBlock = StringBuilder()
                .append("HTTP/1.1 ").append(status).append(' ').append(reasonPhrase(status)).append("\r\n")

            var hasContentLength = false
            for ((rawName, values) in response.headers().map()) {
                val lower = rawName.lowercase(Locale.ROOT)
                if (lower.startsWith(":") || lower in HOP_BY_HOP_HEADERS) continue
                if (lower == "content-length") hasContentLength = true
                for (value in values) {
                    headerBlock.append(rawName).append(": ").append(value).append("\r\n")
                }
            }

            val noBody = method == "HEAD" || status == 204 || status == 304 || status in 100..199
            if (noBody) {
                headerBlock.append(connectionHeader).append("\r\n")
                clientOutput.write(headerBlock.toString().toByteArray(Charsets.ISO_8859_1))
                clientOutput.flush()
                return !closeAfterResponse
            }
            if (hasContentLength) {
                headerBlock.append(connectionHeader).append("\r\n")
                clientOutput.write(headerBlock.toString().toByteArray(Charsets.ISO_8859_1))
                val copied = upstreamBody.copyTo(clientOutput)
                clientOutput.flush()
                return !closeAfterResponse && (!expectedContentLength.isPresent || copied == expectedContentLength.asLong)
            }

            headerBlock.append("Transfer-Encoding: chunked\r\n").append(connectionHeader).append("\r\n")
            clientOutput.write(headerBlock.toString().toByteArray(Charsets.ISO_8859_1))
            val buffer = ByteArray(8192)
            while (true) {
                val read = upstreamBody.read(buffer)
                if (read <= 0) break
                clientOutput.write("${read.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                clientOutput.write(buffer, 0, read)
                clientOutput.write("\r\n".toByteArray(Charsets.US_ASCII))
            }
            clientOutput.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
            clientOutput.flush()
            return !closeAfterResponse
        }
    }

    private fun getHttpClient(): HttpClient {
        val ssl = upstreamSslContext
        val existing = cachedHttpClient
        if (existing != null && cachedHttpClientSsl === ssl) return existing
        synchronized(this) {
            if (cachedHttpClient != null && cachedHttpClientSsl === ssl) return cachedHttpClient!!
            val builder = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(null))
                .connectTimeout(Duration.ofMillis(upstreamTimeoutMs))
            if (ssl != null) builder.sslContext(ssl)
            return builder.build().also {
                cachedHttpClient = it
                cachedHttpClientSsl = ssl
            }
        }
    }

    private fun blockIfDisallowed(
        method: String,
        rawHost: String,
        url: String,
        output: OutputStream? = null,
    ): Boolean {
        val host = normalizeHost(rawHost)
        val reason = checkHostPolicy(host) ?: return false
        recordBlockedRequest(BlockedRequestEvent(method, host, url, reason, System.currentTimeMillis()))
        if (output != null) {
            writeSimpleResponse(output, 403, "text/plain", "Blocked by Bombadil proxy policy: $reason")
        }
        return true
    }

    private fun checkHostPolicy(host: String): String? = when {
        normalizedBlockedHosts.any { hostMatches(host, it) } -> "blocked_host"
        normalizedAllowedHosts.isNotEmpty() && normalizedAllowedHosts.none { hostMatches(host, it) } -> "not_in_allowed_hosts"
        else -> null
    }

    private fun recordHttpError(event: HttpErrorEvent) = synchronized(eventsLock) {
        if (httpErrors.size < MAX_EVENTS_PER_STEP) httpErrors += event
    }

    private fun recordBlockedRequest(event: BlockedRequestEvent) = synchronized(eventsLock) {
        if (blockedRequests.size < MAX_EVENTS_PER_STEP) blockedRequests += event
    }

    private data class ResolvedTarget(
        val scheme: String,
        val host: String,
        val port: Int,
        val pathAndQuery: String,
        val fullUrl: String,
    )

    private fun resolveRequestTarget(
        target: String,
        headers: List<Pair<String, String>>,
        isTls: Boolean,
        defaultHost: String?,
        defaultPort: Int,
    ): ResolvedTarget? {
        if (target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true)) {
            val uri = runCatching { URI(target) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: if (isTls) "https" else "http"
            val host = uri.host ?: return null
            val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
            val rawPath = uri.rawPath.orEmpty().ifEmpty { "/" }
            val pathAndQuery = if (uri.rawQuery != null) "$rawPath?${uri.rawQuery}" else rawPath
            return ResolvedTarget(scheme, host, port, pathAndQuery, formatCanonicalUrl(scheme, host, port, pathAndQuery))
        }

        val scheme = if (isTls) "https" else "http"
        val hostHeader = headers.firstOrNull { it.first.equals("Host", ignoreCase = true) }?.second?.trim()
        val (host, port) = when {
            !hostHeader.isNullOrEmpty() -> parseHostPort(hostHeader, defaultPort)
            !defaultHost.isNullOrEmpty() -> defaultHost to defaultPort
            else -> return null
        }
        val cleanHost = normalizeHost(host)
        if (cleanHost.isEmpty()) return null
        val pathAndQuery = if (target.startsWith("/") || target == "*") target else "/$target"
        val effectivePort = if (port > 0) port else if (isTls) 443 else 80
        return ResolvedTarget(scheme, cleanHost, effectivePort, pathAndQuery, formatCanonicalUrl(scheme, cleanHost, effectivePort, pathAndQuery))
    }

    private fun writeSimpleResponse(output: OutputStream, status: Int, contentType: String, body: String) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 $status ${reasonPhrase(status)}\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(headers.toByteArray(Charsets.ISO_8859_1))
        if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
        output.flush()
    }

    companion object {
        const val DEFAULT_UPSTREAM_TIMEOUT_MS = 30_000L
        const val UPSTREAM_TIMEOUT_ENV = "BOMBADIL_ANDROID_HTTP_TIMEOUT_MS"

        private const val MAX_HEADER_BYTES = 64 * 1024
        private const val MAX_BODY_BYTES = 16 * 1024 * 1024
        private const val CLIENT_SOCKET_TIMEOUT_MS = 15_000
        private const val TUNNEL_SOCKET_TIMEOUT_MS = 30_000
        private const val MAX_EVENTS_PER_STEP = 50

        private val HOP_BY_HOP_HEADERS = setOf(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "proxy-connection", "te", "trailer", "transfer-encoding", "upgrade",
        )
        private val RESTRICTED_REQUEST_HEADERS = HOP_BY_HOP_HEADERS + setOf("content-length", "expect", "host")

        private val REASON_PHRASES = mapOf(
            200 to "OK", 201 to "Created", 202 to "Accepted", 204 to "No Content",
            301 to "Moved Permanently", 302 to "Found", 304 to "Not Modified",
            307 to "Temporary Redirect", 308 to "Permanent Redirect",
            400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found",
            405 to "Method Not Allowed", 409 to "Conflict", 422 to "Unprocessable Entity", 429 to "Too Many Requests",
            500 to "Internal Server Error", 502 to "Bad Gateway", 503 to "Service Unavailable", 504 to "Gateway Timeout",
        )

        /** Parses an upstream timeout override in milliseconds, defaulting to [DEFAULT_UPSTREAM_TIMEOUT_MS]. */
        fun parseUpstreamTimeoutMs(raw: String?): Long =
            raw?.trim()?.toLongOrNull()?.takeIf { it > 0L } ?: DEFAULT_UPSTREAM_TIMEOUT_MS

        /** Parses a comma-separated host list into a normalized lowercase set. */
        fun parseHosts(csv: String?): Set<String> =
            if (csv.isNullOrBlank()) emptySet()
            else csv.split(',').map(::normalizeHostPattern).filter { it.isNotEmpty() }.toSet()

        private fun shouldCloseConnection(httpVersion: String, headers: List<Pair<String, String>>): Boolean {
            val tokens = headers
                .filter { (name, _) ->
                    name.equals("Connection", ignoreCase = true) || name.equals("Proxy-Connection", ignoreCase = true)
                }
                .flatMap { (_, value) -> value.split(',') }
                .map { it.trim().lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() }
                .toSet()
            return if (httpVersion == "HTTP/1.0") "keep-alive" !in tokens else "close" in tokens
        }

        private fun normalizeHostPattern(raw: String): String {
            val trimmed = raw.trim().lowercase(Locale.ROOT)
            return when {
                trimmed.isEmpty() -> ""
                trimmed.startsWith("*.") -> "*." + normalizeHost(trimmed.removePrefix("*."))
                trimmed.startsWith(".") -> "." + normalizeHost(trimmed.removePrefix("."))
                else -> normalizeHost(trimmed)
            }
        }

        private fun normalizeHost(raw: String): String {
            var h = raw.trim().lowercase(Locale.ROOT)
            if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length - 1)
            return h.trimEnd('.')
        }

        private fun hostMatches(host: String, pattern: String): Boolean = when {
            pattern.startsWith("*.") -> host.endsWith("." + pattern.removePrefix("*."))
            pattern.startsWith(".") -> {
                val suffix = pattern.removePrefix(".")
                host == suffix || host.endsWith(".$suffix")
            }
            else -> host == pattern
        }

        private fun parseHostPort(authority: String, defaultPort: Int): Pair<String, Int> {
            val trimmed = authority.trim()
            if (trimmed.startsWith("[")) {
                val closeIdx = trimmed.indexOf(']')
                if (closeIdx > 0) {
                    val rest = trimmed.substring(closeIdx + 1)
                    val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: defaultPort else defaultPort
                    return trimmed.substring(1, closeIdx) to port
                }
            }
            val colonIdx = trimmed.lastIndexOf(':')
            if (colonIdx > 0 && trimmed.indexOf(':') == colonIdx) {
                trimmed.substring(colonIdx + 1).toIntOrNull()?.let { port ->
                    return trimmed.substring(0, colonIdx) to port
                }
            }
            return trimmed to defaultPort
        }

        private fun formatCanonicalUrl(scheme: String, host: String, port: Int, pathAndQuery: String): String {
            val formattedHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
            val isDefaultPort = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
            val authority = if (isDefaultPort) formattedHost else "$formattedHost:$port"
            return "$scheme://$authority$pathAndQuery"
        }

        private fun buildUri(scheme: String, host: String, port: Int, pathAndQuery: String): URI =
            URI.create(formatCanonicalUrl(scheme, host, port, if (pathAndQuery == "*") "/" else pathAndQuery))

        /**
         * Reads a single CRLF/LF-terminated HTTP line directly from [input] without
         * buffering beyond the newline so subsequent TLS or tunnel bytes stay untouched.
         */
        private fun readHttpLine(input: InputStream, maxLen: Int = MAX_HEADER_BYTES): String? {
            val buf = ByteArrayOutputStream(128)
            var prevCr = false
            while (true) {
                val b = input.read()
                if (b == -1) return if (buf.size() == 0) null else buf.toString(Charsets.ISO_8859_1)
                if (b == '\n'.code) {
                    val bytes = buf.toByteArray()
                    val end = if (prevCr && bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                    return String(bytes, 0, end, Charsets.ISO_8859_1)
                }
                check(buf.size() < maxLen) { "HTTP header line exceeded limit" }
                buf.write(b)
                prevCr = (b == '\r'.code)
            }
        }

        private fun readHttpHeaders(input: InputStream): List<Pair<String, String>>? {
            val headers = mutableListOf<Pair<String, String>>()
            var totalBytes = 0
            while (true) {
                val line = readHttpLine(input) ?: return null
                if (line.isEmpty()) break
                totalBytes += line.length + 2
                check(totalBytes <= MAX_HEADER_BYTES) { "HTTP headers exceeded limit" }
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers += line.substring(0, colon).trim() to line.substring(colon + 1).trim()
                }
            }
            return headers
        }

        private fun readHttpBody(input: InputStream, headers: List<Pair<String, String>>): ByteArray {
            val transferEncoding = headers.firstOrNull { it.first.equals("Transfer-Encoding", ignoreCase = true) }?.second
            if (transferEncoding != null && transferEncoding.contains("chunked", ignoreCase = true)) {
                val out = ByteArrayOutputStream()
                while (true) {
                    val sizeLine = readHttpLine(input) ?: break
                    val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
                    if (chunkSize == 0) {
                        while (!readHttpLine(input).isNullOrEmpty()) { /* consume trailers */ }
                        break
                    }
                    check(out.size() + chunkSize <= MAX_BODY_BYTES) { "HTTP chunked body exceeded limit" }
                    val chunk = input.readNBytes(chunkSize)
                    if (chunk.size < chunkSize) break
                    out.write(chunk)
                    readHttpLine(input)
                }
                return out.toByteArray()
            }

            val contentLength = headers.firstOrNull { it.first.equals("Content-Length", ignoreCase = true) }
                ?.second?.trim()?.toIntOrNull() ?: 0
            if (contentLength <= 0) return ByteArray(0)
            check(contentLength <= MAX_BODY_BYTES) { "HTTP body exceeded limit: $contentLength" }
            val body = input.readNBytes(contentLength)
            return if (body.size == contentLength) body else ByteArray(0)
        }

        private fun reasonPhrase(status: Int): String =
            REASON_PHRASES[status] ?: if (status in 200..299) "OK" else "Error"
    }
}
