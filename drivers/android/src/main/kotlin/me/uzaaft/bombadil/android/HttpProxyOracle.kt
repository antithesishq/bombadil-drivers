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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext

data class HttpErrorEvent(val method: String, val url: String, val status: Int, val tsMs: Long)
data class BlockedRequestEvent(val method: String, val host: String, val url: String, val reason: String, val tsMs: Long)

/** Opt-in host-side HTTP/HTTPS proxy & bug oracle (plain HTTP, CONNECT tunnel/MITM, transparent TLS via SNI). */
class HttpProxyOracle(
    private val adb: Adb,
    packageName: String,
    private val enabled: Boolean = false,
    private val mitmRoot: Boolean = false,
    allowedHosts: Set<String> = emptySet(),
    blockedHosts: Set<String> = emptySet(),
    private val upstreamTimeoutMs: Long = DEFAULT_UPSTREAM_TIMEOUT_MS,
    proxyPorts: List<Int> = AndroidProxyDevice.DEFAULT_PROXY_PORTS,
    blockQuic: Boolean = true,
    private val log: (String) -> Unit = {},
) : Closeable {
    init {
        require(upstreamTimeoutMs > 0L) { "upstreamTimeoutMs must be positive: $upstreamTimeoutMs" }
    }

    private val normalizedAllowedHosts = allowedHosts.map(::normalizeHostPattern).filter(String::isNotEmpty).toSet()
    private val normalizedBlockedHosts = blockedHosts.map(::normalizeHostPattern).filter(String::isNotEmpty).toSet()
    private val device = AndroidProxyDevice(adb, packageName, log, proxyPorts, blockQuic)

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

    @Volatile internal var upstreamSslContext: SSLContext? = null
    @Volatile internal var upstreamTargetResolver: ((String, String, Int) -> Pair<String, Int>)? = null
    private var cachedHttpClient: HttpClient? = null
    private var cachedHttpClientSsl: SSLContext? = null
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private var shutdownHook: Thread? = null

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
                val useRootMitm = mitmRoot && (device.ensureRoot() || run {
                    log("Root unavailable on ${adb.serial}; falling back to non-root HTTP proxy mode"); false
                })
                val port = bindAndStartProxyLocked(initializeCa = useRootMitm)
                device.setupReverse(port)
                if (useRootMitm && device.installRootMitm(checkNotNull(ca), port)) {
                    rootMitm = true
                } else {
                    if (useRootMitm) {
                        log("Root MITM device setup failed on ${adb.serial}; falling back to non-root HTTP proxy mode")
                        device.teardownRootMitm(); ca?.close(); ca = null; rootMitm = false
                    }
                    device.installGlobalProxy(port)
                }
                active = true
                registerShutdownHookLocked()
                return true
            } catch (e: Throwable) {
                log("Failed to start HttpProxyOracle on ${adb.serial}: ${e.message}")
                closeLocked()
                return false
            }
        }
    }

    internal fun startProxyOnly(initializeCa: Boolean = false): Int = synchronized(lifecycleLock) {
        if (active && boundPort != null) return boundPort!!
        closing = false
        val port = bindAndStartProxyLocked(initializeCa)
        rootMitm = initializeCa && ca != null
        active = true
        port
    }

    fun drainHttpErrors(): List<HttpErrorEvent> = synchronized(eventsLock) { httpErrors.toList().also { httpErrors.clear() } }
    fun drainBlockedRequests(): List<BlockedRequestEvent> = synchronized(eventsLock) { blockedRequests.toList().also { blockedRequests.clear() } }
    fun cleanupStaleDeviceState() { if (enabled) device.cleanupStaleDeviceState() }
    override fun close() = synchronized(lifecycleLock) { closeLocked() }

    private fun registerShutdownHookLocked() {
        if (shutdownHook != null) return
        val hook = Thread({ runCatching { close() } }, "bombadil-proxy-shutdown")
        runCatching { Runtime.getRuntime().addShutdownHook(hook) }.onSuccess { shutdownHook = hook }
    }

    private fun closeLocked() {
        closing = true; active = false; rootMitm = false
        shutdownHook?.let { hook ->
            shutdownHook = null
            runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
        }
        runCatching { serverSocket?.close() }; serverSocket = null; boundPort = null
        activeSockets.toList().forEach { runCatching { it.close() } }
        activeSockets.clear()
        acceptThread?.interrupt(); acceptThread = null
        workers?.let { it.shutdownNow(); runCatching { it.awaitTermination(2, TimeUnit.SECONDS) } }; workers = null
        synchronized(this) {
            runCatching { (cachedHttpClient as? AutoCloseable)?.close() }
            cachedHttpClient = null; cachedHttpClientSsl = null
        }
        device.teardown()
        runCatching { ca?.close() }; ca = null
    }

    private fun bindAndStartProxyLocked(initializeCa: Boolean): Int {
        if (initializeCa && ca == null) ca = MitmCertificateAuthority.create(log)
        val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        serverSocket = server; boundPort = port
        val seq = AtomicInteger(0)
        val pool = Executors.newCachedThreadPool { Thread(it, "bombadil-http-proxy-worker-${seq.incrementAndGet()}").apply { isDaemon = true } }
        workers = pool
        acceptThread = Thread({ acceptLoop(server, pool) }, "bombadil-http-proxy-accept-$port").apply { isDaemon = true; start() }
        return port
    }

    private fun acceptLoop(server: ServerSocket, pool: ExecutorService) {
        while (!closing && !server.isClosed) {
            val client = try { server.accept() } catch (_: SocketException) { break } catch (e: Throwable) {
                if (!closing) log("Proxy accept error: ${e.message}"); break
            }
            if (closing) { runCatching { client.close() }; break }
            runCatching { pool.execute { handleClient(client) } }.onFailure { runCatching { client.close() } }
        }
    }

    private fun handleClient(client: Socket) {
        activeSockets.add(client)
        try {
            client.soTimeout = CLIENT_SOCKET_TIMEOUT_MS; client.tcpNoDelay = true
            val rawIn = client.getInputStream()
            val peek = PushbackInputStream(rawIn, 1)
            val first = peek.read()
            if (first == -1) return
            if (first == MitmCertificateAuthority.TLS_HANDSHAKE_RECORD_TYPE) {
                val hello = MitmCertificateAuthority.peekClientHello(rawIn, first, log) ?: return
                val sni = hello.sniHost?.takeIf { it.isNotBlank() } ?: return log("Transparent TLS connection without SNI; closing")
                val host = normalizeHost(sni)
                if (blockIfDisallowed("TLS", host, "https://$host/")) return
                val activeCa = ca ?: return log("Transparent TLS received for $sni without active CA; closing")
                activeCa.wrapTransparentTlsSocket(client, hello.record, sni, CLIENT_SOCKET_TIMEOUT_MS).use { tls ->
                    handleHttpConnection(tls, tls.getInputStream(), tls.getOutputStream(), isTls = true, defaultHost = sni, defaultPort = 443)
                }
            } else {
                peek.unread(first)
                handleHttpConnection(client, peek, client.getOutputStream(), isTls = false, defaultHost = null, defaultPort = 80)
            }
        } catch (_: EOFException) {
        } catch (_: SocketException) {
        } catch (_: SocketTimeoutException) {
        } catch (e: Throwable) {
            if (!closing) log("Proxy connection error: ${e.message}")
        } finally {
            activeSockets.remove(client)
            runCatching { client.close() }
        }
    }

    private fun handleHttpConnection(
        socket: Socket, input: InputStream, output: OutputStream, isTls: Boolean, defaultHost: String?, defaultPort: Int,
    ) {
        while (!closing && !socket.isClosed) {
            val requestLine = readHttpLine(input) ?: return
            if (requestLine.isEmpty()) return
            val parts = requestLine.split(' ', limit = 3)
            if (parts.size < 2) { writeSimpleResponse(output, 400, "Bad Request"); return }
            val method = parts[0].uppercase(Locale.ROOT)
            val target = parts[1]
            val httpVersion = parts.getOrNull(2)?.uppercase(Locale.ROOT) ?: "HTTP/1.1"
            val headers = readHttpHeaders(input) ?: return

            if (method == "CONNECT" && !isTls) { handleConnect(socket, output, target); return }
            val resolved = resolveRequestTarget(target, headers, isTls, defaultHost, defaultPort)
                ?: return writeSimpleResponse(output, 400, "Missing Host")
            if (blockIfDisallowed(method, resolved.host, resolved.fullUrl, output)) return
            if (headers.any { it.first.equals("Expect", true) && it.second.contains("100-continue", true) }) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
                output.flush()
            }
            val bodyBytes = readHttpBody(input, headers)
            if (isUpgradeRequest(headers)) {
                handleUpgradeTunnel(socket, method, resolved, headers, bodyBytes, output)
                return
            }
            if (!forwardUpstream(method, resolved, headers, bodyBytes, output, shouldCloseConnection(httpVersion, headers))) return
        }
    }

    private fun handleConnect(clientSocket: Socket, output: OutputStream, authority: String) {
        val (host, port) = parseHostPort(authority, 443)
        val normalizedHost = normalizeHost(host)
        if (normalizedHost.isEmpty()) return writeSimpleResponse(output, 400, "Invalid CONNECT target")
        if (blockIfDisallowed("CONNECT", normalizedHost, "https://$normalizedHost:$port", output)) return

        val activeCa = ca
        if (activeCa != null) {
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII)); output.flush()
            activeCa.wrapConnectTlsSocket(clientSocket, normalizedHost, port, CLIENT_SOCKET_TIMEOUT_MS).use { tls ->
                handleHttpConnection(tls, tls.getInputStream(), tls.getOutputStream(), isTls = true, defaultHost = normalizedHost, defaultPort = port)
            }
            return
        }

        val (targetHost, targetPort) = upstreamTargetResolver?.invoke("https", normalizedHost, port) ?: (normalizedHost to port)
        val upstream = Socket()
        try {
            upstream.connect(InetSocketAddress(targetHost, targetPort), upstreamTimeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            upstream.soTimeout = TUNNEL_SOCKET_TIMEOUT_MS; upstream.tcpNoDelay = true
        } catch (e: Throwable) {
            runCatching { upstream.close() }
            return writeSimpleResponse(output, 502, "Upstream connect failed: ${e.message}")
        }
        upstream.use { targetSocket ->
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII)); output.flush()
            clientSocket.soTimeout = TUNNEL_SOCKET_TIMEOUT_MS
            tunnelBidirectional(clientSocket, targetSocket)
        }
    }

    private fun tunnelBidirectional(client: Socket, upstream: Socket) {
        val done = AtomicBoolean(false)
        fun finishSide(halfClosed: Socket) {
            runCatching { halfClosed.shutdownOutput() }
            if (done.getAndSet(true)) { runCatching { client.close() }; runCatching { upstream.close() } }
        }
        val forwarder = Thread({
            try { client.getInputStream().copyTo(upstream.getOutputStream()) } catch (_: Throwable) {} finally { finishSide(upstream) }
        }, "bombadil-http-tunnel").apply { isDaemon = true; start() }
        try { upstream.getInputStream().copyTo(client.getOutputStream()) } catch (_: Throwable) {} finally {
            finishSide(client); runCatching { forwarder.join(2_000) }
        }
    }

    private fun handleUpgradeTunnel(
        clientSocket: Socket, method: String, target: ResolvedTarget,
        headers: List<Pair<String, String>>, bodyBytes: ByteArray, clientOutput: OutputStream,
    ) {
        val (targetHost, targetPort) = upstreamTargetResolver?.invoke(target.scheme, target.host, target.port) ?: (target.host to target.port)
        val connectTimeout = upstreamTimeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val rawUpstream = Socket()
        val upstream: Socket = try {
            rawUpstream.connect(InetSocketAddress(targetHost, targetPort), connectTimeout)
            rawUpstream.soTimeout = TUNNEL_SOCKET_TIMEOUT_MS; rawUpstream.tcpNoDelay = true
            if (target.scheme == "https") {
                val factory = (upstreamSslContext ?: SSLContext.getDefault()).socketFactory
                (factory.createSocket(rawUpstream, target.host, target.port, true) as javax.net.ssl.SSLSocket).apply {
                    soTimeout = TUNNEL_SOCKET_TIMEOUT_MS
                    startHandshake()
                }
            } else rawUpstream
        } catch (e: Throwable) {
            runCatching { rawUpstream.close() }
            writeSimpleResponse(clientOutput, 502, "Upstream upgrade connect failed: ${e.message}")
            return
        }
        upstream.use { up ->
            val upOut = up.getOutputStream()
            val upIn = up.getInputStream()
            val reqHead = buildString {
                append(method).append(' ').append(if (target.pathAndQuery == "*") "/" else target.pathAndQuery).append(" HTTP/1.1\r\n")
                var hasHost = false
                for ((name, value) in headers) {
                    val lower = name.lowercase(Locale.ROOT)
                    if (lower in PROXY_ONLY_HOP_HEADERS) continue
                    if (lower == "host") hasHost = true
                    append(name).append(": ").append(value).append("\r\n")
                }
                if (!hasHost) {
                    val defaultPort = (target.scheme == "http" && target.port == 80) || (target.scheme == "https" && target.port == 443)
                    append("Host: ").append(if (defaultPort) target.host else "${target.host}:${target.port}").append("\r\n")
                }
                append("\r\n")
            }
            upOut.write(reqHead.toByteArray(Charsets.ISO_8859_1))
            if (bodyBytes.isNotEmpty()) upOut.write(bodyBytes)
            upOut.flush()

            val statusLine = readHttpLine(upIn) ?: return writeSimpleResponse(clientOutput, 502, "Empty upstream upgrade response")
            val statusCode = statusLine.split(' ', limit = 3).getOrNull(1)?.toIntOrNull() ?: 502
            val respHeaders = readHttpHeaders(upIn) ?: return writeSimpleResponse(clientOutput, 502, "Truncated upstream upgrade headers")
            if (statusCode >= 400) synchronized(eventsLock) {
                if (httpErrors.size < MAX_EVENTS_PER_STEP) httpErrors += HttpErrorEvent(method, target.fullUrl, statusCode, System.currentTimeMillis())
            }
            val respHead = buildString {
                append(statusLine).append("\r\n")
                for ((name, value) in respHeaders) {
                    val lower = name.lowercase(Locale.ROOT)
                    if (lower in PROXY_ONLY_HOP_HEADERS) continue
                    append(name).append(": ").append(value).append("\r\n")
                }
                append("\r\n")
            }
            clientOutput.write(respHead.toByteArray(Charsets.ISO_8859_1))
            clientOutput.flush()
            if (statusCode == 101) {
                clientSocket.soTimeout = TUNNEL_SOCKET_TIMEOUT_MS
                tunnelBidirectional(clientSocket, up)
            } else {
                val respBody = readHttpBody(upIn, respHeaders, closeDelimited = statusCode != 204 && statusCode != 304 && statusCode !in 100..199 && method != "HEAD")
                if (respBody.isNotEmpty()) { clientOutput.write(respBody); clientOutput.flush() }
            }
        }
    }

    private fun forwardUpstream(
        method: String, target: ResolvedTarget, headers: List<Pair<String, String>>,
        bodyBytes: ByteArray, clientOutput: OutputStream, closeAfterResponse: Boolean,
    ): Boolean {
        val (targetHost, targetPort) = upstreamTargetResolver?.invoke(target.scheme, target.host, target.port) ?: (target.host to target.port)
        val uri = try {
            URI.create(formatCanonicalUrl(target.scheme, targetHost, targetPort, if (target.pathAndQuery == "*") "/" else target.pathAndQuery))
        } catch (e: IllegalArgumentException) {
            writeSimpleResponse(clientOutput, 400, "Invalid Request URI: ${e.message}"); return false
        }
        val reqBuilder = HttpRequest.newBuilder()
            .uri(uri)
            .timeout(Duration.ofMillis(upstreamTimeoutMs))
        for ((name, value) in headers) {
            if (name.lowercase(Locale.ROOT) !in RESTRICTED_REQUEST_HEADERS) runCatching { reqBuilder.header(name, value) }
        }
        reqBuilder.method(method, if (bodyBytes.isEmpty()) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(bodyBytes))

        val response = try {
            getHttpClient().send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream())
        } catch (_: HttpTimeoutException) {
            writeSimpleResponse(clientOutput, 504, "Gateway Timeout"); return false
        } catch (e: Throwable) {
            writeSimpleResponse(clientOutput, 502, "Bad Gateway: ${e.message}"); return false
        }

        val status = response.statusCode()
        if (status >= 400) synchronized(eventsLock) {
            if (httpErrors.size < MAX_EVENTS_PER_STEP) httpErrors += HttpErrorEvent(method, target.fullUrl, status, System.currentTimeMillis())
        }

        val responseHasUpgrade = response.headers().allValues("connection")
            .any { v -> v.split(',').any { it.trim().equals("upgrade", ignoreCase = true) } }
        val connHeader = if (responseHasUpgrade) "Connection: Upgrade\r\n"
        else if (closeAfterResponse) "Connection: close\r\n" else "Connection: keep-alive\r\n"
        val expectedLen = response.headers().firstValueAsLong("content-length")
        response.body().use { upstreamBody ->
            var hasContentLength = false
            val headerBlock = buildString {
                append("HTTP/1.1 ").append(status).append(' ').append(reasonPhrase(status)).append("\r\n")
                for ((rawName, values) in response.headers().map()) {
                    val lower = rawName.lowercase(Locale.ROOT)
                    if (lower.startsWith(":")) continue
                    if (lower in HOP_BY_HOP_HEADERS && !(responseHasUpgrade && lower == "upgrade")) continue
                    if (lower == "content-length") hasContentLength = true
                    values.forEach { append(rawName).append(": ").append(it).append("\r\n") }
                }
            }
            val noBody = method == "HEAD" || status == 204 || status == 304 || status in 100..199
            if (noBody) {
                clientOutput.write((headerBlock + connHeader + "\r\n").toByteArray(Charsets.ISO_8859_1)); clientOutput.flush()
                return !closeAfterResponse
            }
            if (hasContentLength) {
                clientOutput.write((headerBlock + connHeader + "\r\n").toByteArray(Charsets.ISO_8859_1))
                val copied = upstreamBody.copyTo(clientOutput); clientOutput.flush()
                return !closeAfterResponse && (!expectedLen.isPresent || copied == expectedLen.asLong)
            }
            clientOutput.write((headerBlock + "Transfer-Encoding: chunked\r\n" + connHeader + "\r\n").toByteArray(Charsets.ISO_8859_1))
            val buf = ByteArray(8192)
            while (true) {
                val n = upstreamBody.read(buf); if (n <= 0) break
                clientOutput.write("${n.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                clientOutput.write(buf, 0, n)
                clientOutput.write("\r\n".toByteArray(Charsets.US_ASCII))
            }
            clientOutput.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII)); clientOutput.flush()
            return !closeAfterResponse
        }
    }

    private fun getHttpClient(): HttpClient {
        val ssl = upstreamSslContext
        cachedHttpClient?.takeIf { cachedHttpClientSsl === ssl }?.let { return it }
        synchronized(this) {
            cachedHttpClient?.takeIf { cachedHttpClientSsl === ssl }?.let { return it }
            return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(null))
                .connectTimeout(Duration.ofMillis(upstreamTimeoutMs))
                .apply { if (ssl != null) sslContext(ssl) }
                .build().also { cachedHttpClient = it; cachedHttpClientSsl = ssl }
        }
    }

    private fun blockIfDisallowed(method: String, rawHost: String, url: String, output: OutputStream? = null): Boolean {
        val host = normalizeHost(rawHost)
        val reason = when {
            normalizedBlockedHosts.any { hostMatches(host, it) } -> "blocked_host"
            normalizedAllowedHosts.isNotEmpty() && normalizedAllowedHosts.none { hostMatches(host, it) } -> "not_in_allowed_hosts"
            else -> return false
        }
        synchronized(eventsLock) {
            if (blockedRequests.size < MAX_EVENTS_PER_STEP) blockedRequests += BlockedRequestEvent(method, host, url, reason, System.currentTimeMillis())
        }
        output?.let { writeSimpleResponse(it, 403, "Blocked by Bombadil proxy policy: $reason") }
        return true
    }

    private data class ResolvedTarget(val scheme: String, val host: String, val port: Int, val pathAndQuery: String, val fullUrl: String)

    private fun resolveRequestTarget(
        target: String, headers: List<Pair<String, String>>, isTls: Boolean, defaultHost: String?, defaultPort: Int,
    ): ResolvedTarget? {
        if (target.startsWith("http://", true) || target.startsWith("https://", true)) {
            val uri = runCatching { URI(target) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: if (isTls) "https" else "http"
            val host = uri.host ?: return null
            val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
            val path = uri.rawPath.orEmpty().ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
            return ResolvedTarget(scheme, host, port, path, formatCanonicalUrl(scheme, host, port, path))
        }
        val scheme = if (isTls) "https" else "http"
        val hostHeader = headers.firstOrNull { it.first.equals("Host", true) }?.second?.trim()
        val (host, port) = when {
            !hostHeader.isNullOrEmpty() -> parseHostPort(hostHeader, defaultPort)
            !defaultHost.isNullOrEmpty() -> defaultHost to defaultPort
            else -> return null
        }
        val cleanHost = normalizeHost(host).ifEmpty { return null }
        val path = if (target.startsWith("/") || target == "*") target else "/$target"
        val effectivePort = if (port > 0) port else if (isTls) 443 else 80
        return ResolvedTarget(scheme, cleanHost, effectivePort, path, formatCanonicalUrl(scheme, cleanHost, effectivePort, path))
    }

    private fun writeSimpleResponse(output: OutputStream, status: Int, body: String) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        output.write(
            ("HTTP/1.1 $status ${reasonPhrase(status)}\r\nContent-Type: text/plain\r\n" +
                "Content-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
        )
        if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
        output.flush()
    }

    companion object {
        const val DEFAULT_UPSTREAM_TIMEOUT_MS = 30_000L
        const val UPSTREAM_TIMEOUT_ENV = "BOMBADIL_ANDROID_HTTP_TIMEOUT_MS"
        const val PROXY_PORTS_ENV = "BOMBADIL_ANDROID_PROXY_PORTS"
        private const val MAX_HEADER_BYTES = 64 * 1024
        private const val MAX_BODY_BYTES = 16 * 1024 * 1024
        private const val CLIENT_SOCKET_TIMEOUT_MS = 15_000
        private const val TUNNEL_SOCKET_TIMEOUT_MS = 30_000
        private const val MAX_EVENTS_PER_STEP = 50

        private val PROXY_ONLY_HOP_HEADERS = setOf("keep-alive", "proxy-authenticate", "proxy-authorization", "proxy-connection", "te", "trailer")
        private val HOP_BY_HOP_HEADERS = setOf("connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "proxy-connection", "te", "trailer", "transfer-encoding", "upgrade")
        private val RESTRICTED_REQUEST_HEADERS = HOP_BY_HOP_HEADERS + setOf("content-length", "expect", "host")
        private val REASON_PHRASES = mapOf(
            101 to "Switching Protocols",
            200 to "OK", 201 to "Created", 204 to "No Content", 301 to "Moved Permanently", 302 to "Found", 304 to "Not Modified",
            400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found",
            500 to "Internal Server Error", 502 to "Bad Gateway", 503 to "Service Unavailable", 504 to "Gateway Timeout",
        )

        fun parseUpstreamTimeoutMs(raw: String?): Long = raw?.trim()?.toLongOrNull()?.takeIf { it > 0L } ?: DEFAULT_UPSTREAM_TIMEOUT_MS
        fun parseHosts(csv: String?): Set<String> = csv?.split(',')?.map(::normalizeHostPattern)?.filter(String::isNotEmpty)?.toSet().orEmpty()
        fun parsePorts(csv: String?): List<Int> =
            csv?.split(',')?.mapNotNull { it.trim().toIntOrNull()?.takeIf { p -> p in 1..65535 } }?.distinct()?.takeIf { it.isNotEmpty() }
                ?: AndroidProxyDevice.DEFAULT_PROXY_PORTS

        private fun isUpgradeRequest(headers: List<Pair<String, String>>): Boolean {
            val hasUpgradeHeader = headers.any { it.first.equals("Upgrade", ignoreCase = true) && it.second.isNotBlank() }
            if (!hasUpgradeHeader) return false
            return headers.filter { it.first.equals("Connection", ignoreCase = true) }
                .flatMap { it.second.split(',') }
                .any { it.trim().equals("upgrade", ignoreCase = true) }
        }

        private fun shouldCloseConnection(httpVersion: String, headers: List<Pair<String, String>>): Boolean {
            val tokens = headers.filter { it.first.equals("Connection", true) || it.first.equals("Proxy-Connection", true) }
                .flatMap { it.second.split(',') }.map { it.trim().lowercase(Locale.ROOT) }.filter(String::isNotEmpty).toSet()
            return if (httpVersion == "HTTP/1.0") "keep-alive" !in tokens else "close" in tokens
        }

        private fun normalizeHostPattern(raw: String): String {
            val t = raw.trim().lowercase(Locale.ROOT)
            return when {
                t.isEmpty() -> ""
                t.startsWith("*.") -> "*." + normalizeHost(t.removePrefix("*."))
                t.startsWith(".") -> "." + normalizeHost(t.removePrefix("."))
                else -> normalizeHost(t)
            }
        }

        private fun normalizeHost(raw: String): String =
            raw.trim().lowercase(Locale.ROOT).removeSurrounding("[", "]").trimEnd('.')

        private fun hostMatches(host: String, pattern: String): Boolean = when {
            pattern.startsWith("*.") -> host.endsWith("." + pattern.removePrefix("*."))
            pattern.startsWith(".") -> pattern.removePrefix(".").let { host == it || host.endsWith(".$it") }
            else -> host == pattern
        }

        private fun parseHostPort(authority: String, defaultPort: Int): Pair<String, Int> {
            val t = authority.trim()
            if (t.startsWith("[")) {
                val close = t.indexOf(']')
                if (close > 0) {
                    val rest = t.substring(close + 1)
                    val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: defaultPort else defaultPort
                    return t.substring(1, close) to port
                }
            }
            val colon = t.lastIndexOf(':')
            if (colon > 0 && t.indexOf(':') == colon) t.substring(colon + 1).toIntOrNull()?.let { return t.substring(0, colon) to it }
            return t to defaultPort
        }

        private fun formatCanonicalUrl(scheme: String, host: String, port: Int, pathAndQuery: String): String {
            val h = if (':' in host && !host.startsWith("[")) "[$host]" else host
            val defaultPort = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
            return "$scheme://${if (defaultPort) h else "$h:$port"}$pathAndQuery"
        }

        private fun readHttpLine(input: InputStream): String? {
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
                check(buf.size() < MAX_HEADER_BYTES) { "HTTP header line exceeded limit" }
                buf.write(b); prevCr = (b == '\r'.code)
            }
        }

        private fun readHttpHeaders(input: InputStream): List<Pair<String, String>>? {
            val headers = mutableListOf<Pair<String, String>>()
            var total = 0
            while (true) {
                val line = readHttpLine(input) ?: return null
                if (line.isEmpty()) return headers
                total += line.length + 2
                check(total <= MAX_HEADER_BYTES) { "HTTP headers exceeded limit" }
                val colon = line.indexOf(':')
                if (colon > 0) headers += line.substring(0, colon).trim() to line.substring(colon + 1).trim()
            }
        }

        private fun readHttpBody(
            input: InputStream,
            headers: List<Pair<String, String>>,
            closeDelimited: Boolean = false,
        ): ByteArray {
            val isChunked = headers.any { it.first.equals("Transfer-Encoding", true) && it.second.contains("chunked", true) }
            if (isChunked) {
                val out = ByteArrayOutputStream()
                while (true) {
                    val sizeLine = readHttpLine(input) ?: throw EOFException("Truncated chunked body")
                    val sizeLong = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                        ?: throw IllegalArgumentException("Invalid chunk size: $sizeLine")
                    check(sizeLong >= 0L) { "Negative chunk size: $sizeLong" }
                    if (sizeLong == 0L) {
                        while (!readHttpLine(input).isNullOrEmpty()) {}
                        break
                    }
                    check(sizeLong <= MAX_BODY_BYTES && out.size().toLong() + sizeLong <= MAX_BODY_BYTES) {
                        "HTTP chunked body exceeded limit"
                    }
                    val size = sizeLong.toInt()
                    val chunk = input.readNBytes(size)
                    if (chunk.size < size) throw EOFException("Truncated chunk payload")
                    out.write(chunk)
                    readHttpLine(input) ?: throw EOFException("Missing CRLF after chunk")
                }
                return out.toByteArray()
            }
            val clHeader = headers.firstOrNull { it.first.equals("Content-Length", true) }?.second?.trim()
            if (clHeader != null) {
                val lenLong = clHeader.toLongOrNull() ?: throw IllegalArgumentException("Invalid Content-Length: $clHeader")
                check(lenLong >= 0L) { "Negative Content-Length: $lenLong" }
                if (lenLong == 0L) return ByteArray(0)
                check(lenLong <= MAX_BODY_BYTES) { "HTTP body exceeded limit: $lenLong" }
                val len = lenLong.toInt()
                val body = input.readNBytes(len)
                if (body.size < len) throw EOFException("Truncated HTTP body (expected $len, got ${body.size})")
                return body
            }
            if (!closeDelimited) return ByteArray(0)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                check(out.size() + n <= MAX_BODY_BYTES) { "HTTP close-delimited body exceeded limit" }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }

        private fun reasonPhrase(status: Int): String = REASON_PHRASES[status] ?: if (status in 200..299) "OK" else "Error"
    }
}
