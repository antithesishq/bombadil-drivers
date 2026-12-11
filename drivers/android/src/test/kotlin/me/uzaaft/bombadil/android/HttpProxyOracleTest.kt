package me.uzaaft.bombadil.android

import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HttpProxyOracleTest {

    @Test
    fun parsesHostsTimeoutAndPackageUid() {
        assertEquals(emptySet(), HttpProxyOracle.parseHosts(null))
        assertEquals(emptySet(), HttpProxyOracle.parseHosts("   "))
        assertEquals(
            setOf("api.example.com", "*.cdn.example.com", "localhost"),
            HttpProxyOracle.parseHosts(" API.Example.COM , *.CDN.example.com., localhost , "),
        )

        assertEquals(30_000L, HttpProxyOracle.DEFAULT_UPSTREAM_TIMEOUT_MS)
        assertEquals(30_000L, HttpProxyOracle.parseUpstreamTimeoutMs(null))
        assertEquals(30_000L, HttpProxyOracle.parseUpstreamTimeoutMs("   "))
        assertEquals(30_000L, HttpProxyOracle.parseUpstreamTimeoutMs("0"))
        assertEquals(30_000L, HttpProxyOracle.parseUpstreamTimeoutMs("-500"))
        assertEquals(30_000L, HttpProxyOracle.parseUpstreamTimeoutMs("invalid"))
        assertEquals(12_500L, HttpProxyOracle.parseUpstreamTimeoutMs(" 12500 "))

        assertFailsWith<IllegalArgumentException> {
            HttpProxyOracle(adb = Adb("test-serial"), packageName = "com.example.app", upstreamTimeoutMs = 0L)
        }

        val dumpsys = """
            Packages:
              Package [com.example.demo] (a1b2c3):
                appId=10248
                pkg=Package{com.example.demo}
        """.trimIndent()
        assertEquals(10248, AndroidProxyDevice.parsePackageUid(dumpsys))
        assertEquals(10301, AndroidProxyDevice.parsePackageUid("  userId=10301 gids=[]"))
        assertNull(AndroidProxyDevice.parsePackageUid("Package not found"))
    }

    @Test
    fun plainHttpPassThroughAndErrorCapture() {
        val upstream = startMockHttpServer { exchange ->
            val path = exchange.requestURI.path
            when (path) {
                "/ok" -> sendText(exchange, 200, "application/json", """{"hello":"world"}""")
                "/missing" -> sendText(exchange, 404, "text/plain", "not found")
                "/boom" -> sendText(exchange, 500, "text/plain", "server error")
                else -> sendText(exchange, 200, "text/plain", "default")
            }
        }
        val proxy = HttpProxyOracle(adb = Adb("test-serial"), packageName = "com.example.app", enabled = true)
        try {
            val port = proxy.startProxyOnly(initializeCa = false)
            val upPort = upstream.address.port

            val (s200, b200) = httpViaProxy(port, "http://127.0.0.1:$upPort/ok")
            assertEquals(200, s200)
            assertEquals("""{"hello":"world"}""", b200)
            assertEquals(emptyList(), proxy.drainHttpErrors())

            val (s404, b404) = httpViaProxy(port, "http://127.0.0.1:$upPort/missing")
            assertEquals(404, s404)
            assertEquals("not found", b404)

            val (s500, b500) = httpViaProxy(port, "http://127.0.0.1:$upPort/boom")
            assertEquals(500, s500)
            assertEquals("server error", b500)

            val errors = proxy.drainHttpErrors()
            assertEquals(2, errors.size)
            assertEquals("GET", errors[0].method)
            assertEquals("http://127.0.0.1:$upPort/missing", errors[0].url)
            assertEquals(404, errors[0].status)
            assertEquals("GET", errors[1].method)
            assertEquals("http://127.0.0.1:$upPort/boom", errors[1].url)
            assertEquals(500, errors[1].status)
            // Draining clears the buffer.
            assertEquals(emptyList(), proxy.drainHttpErrors())
        } finally {
            proxy.close()
            upstream.stop(0)
        }
    }

    @Test
    fun enforcesAllowedAndBlockedHostsForPlainHttpAndConnect() {
        val upstreamHits = AtomicInteger(0)
        val upstream = startMockHttpServer { exchange ->
            upstreamHits.incrementAndGet()
            sendText(exchange, 200, "text/plain", "allowed")
        }
        val proxy = HttpProxyOracle(
            adb = Adb("test-serial"),
            packageName = "com.example.app",
            enabled = true,
            allowedHosts = setOf("127.0.0.1", "*.allowed.test"),
            blockedHosts = setOf("evil.allowed.test", "blocked.test"),
        )
        try {
            val port = proxy.startProxyOnly(initializeCa = false)
            val upPort = upstream.address.port

            // Allowed host passes through.
            val (okStatus, okBody) = httpViaProxy(port, "http://127.0.0.1:$upPort/ping")
            assertEquals(200, okStatus)
            assertEquals("allowed", okBody)
            assertEquals(1, upstreamHits.get())

            // Plain HTTP to host not in allowedHosts -> 403.
            val (blockedNotAllowed, _) = httpViaProxy(port, "http://other.test/secret")
            assertEquals(403, blockedNotAllowed)

            // Plain HTTP to host in blockedHosts (overrides wildcard allowedHosts) -> 403.
            val (blockedExplicit, _) = httpViaProxy(port, "http://evil.allowed.test/steal")
            assertEquals(403, blockedExplicit)

            // CONNECT to blocked host -> 403.
            val connectResp1 = rawHttpExchange(port, "CONNECT blocked.test:443 HTTP/1.1\r\nHost: blocked.test:443\r\n\r\n")
            assertTrue(connectResp1.startsWith("HTTP/1.1 403"), "Expected 403 on CONNECT, got: $connectResp1")

            // CONNECT to non-allowed host -> 403.
            val connectResp2 = rawHttpExchange(port, "CONNECT unapproved.example:443 HTTP/1.1\r\nHost: unapproved.example:443\r\n\r\n")
            assertTrue(connectResp2.startsWith("HTTP/1.1 403"), "Expected 403 on CONNECT, got: $connectResp2")

            // Blocked requests are recorded in drainBlockedRequests(), NOT in httpErrors.
            assertEquals(emptyList(), proxy.drainHttpErrors())
            val blocked = proxy.drainBlockedRequests()
            assertEquals(4, blocked.size)
            assertEquals("other.test", blocked[0].host)
            assertEquals("not_in_allowed_hosts", blocked[0].reason)
            assertEquals("evil.allowed.test", blocked[1].host)
            assertEquals("blocked_host", blocked[1].reason)
            assertEquals("CONNECT", blocked[2].method)
            assertEquals("blocked.test", blocked[2].host)
            assertEquals("blocked_host", blocked[2].reason)
            assertEquals("CONNECT", blocked[3].method)
            assertEquals("unapproved.example", blocked[3].host)
            assertEquals("not_in_allowed_hosts", blocked[3].reason)
            assertEquals(emptyList(), proxy.drainBlockedRequests())
        } finally {
            proxy.close()
            upstream.stop(0)
        }
    }

    @Test
    fun respectsConfigurableUpstreamTimeoutAndSupportsHttp11KeepAlive() {
        val upstream = startMockHttpServer { exchange ->
            when (exchange.requestURI.path) {
                "/slow" -> {
                    Thread.sleep(350)
                    sendText(exchange, 200, "text/plain", "slow-ok")
                }
                "/first" -> sendText(exchange, 200, "text/plain", "one")
                "/second" -> sendText(exchange, 200, "text/plain", "two")
                else -> sendText(exchange, 200, "text/plain", "ok")
            }
        }
        val shortTimeoutProxy = HttpProxyOracle(
            adb = Adb("test-serial"),
            packageName = "com.example.app",
            enabled = true,
            upstreamTimeoutMs = 100L,
        )
        val defaultTimeoutProxy = HttpProxyOracle(
            adb = Adb("test-serial"),
            packageName = "com.example.app",
            enabled = true,
        )
        try {
            val shortPort = shortTimeoutProxy.startProxyOnly(initializeCa = false)
            val defaultPort = defaultTimeoutProxy.startProxyOnly(initializeCa = false)
            val upPort = upstream.address.port

            // Configured short timeout triggers 504 on slow upstream.
            val (timedOutStatus, _) = httpViaProxy(shortPort, "http://127.0.0.1:$upPort/slow")
            assertEquals(504, timedOutStatus)

            // Default 30s timeout succeeds on the same slow endpoint.
            val (slowOkStatus, slowOkBody) = httpViaProxy(defaultPort, "http://127.0.0.1:$upPort/slow")
            assertEquals(200, slowOkStatus)
            assertEquals("slow-ok", slowOkBody)

            // Single persistent HTTP/1.1 connection serves multiple sequential requests cleanly.
            Socket("127.0.0.1", defaultPort).use { sock ->
                sock.soTimeout = 5_000
                val out = sock.getOutputStream()
                val inp = sock.getInputStream()

                out.write("GET http://127.0.0.1:$upPort/first HTTP/1.1\r\nHost: 127.0.0.1:$upPort\r\n\r\n".toByteArray())
                out.flush()
                val h1 = readUntilBlankLine(inp)
                assertTrue(h1.startsWith("HTTP/1.1 200"), "Expected 200 on first keep-alive request: $h1")
                assertTrue(h1.contains("Connection: keep-alive", ignoreCase = true), "Expected keep-alive header: $h1")
                val b1 = ByteArray(3).also { inp.readNBytes(it, 0, 3) }.toString(Charsets.UTF_8)
                assertEquals("one", b1)

                out.write("GET http://127.0.0.1:$upPort/second HTTP/1.1\r\nHost: 127.0.0.1:$upPort\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val h2 = readUntilBlankLine(inp)
                assertTrue(h2.startsWith("HTTP/1.1 200"), "Expected 200 on second pipelined/keep-alive request: $h2")
                assertTrue(h2.contains("Connection: close", ignoreCase = true), "Expected close header: $h2")
                val b2 = inp.readBytes().toString(Charsets.UTF_8)
                assertEquals("two", b2)
            }
        } finally {
            shortTimeoutProxy.close()
            defaultTimeoutProxy.close()
            upstream.stop(0)
        }
    }

    @Test
    fun nonRootConnectTunnelsRawTcpBytes() {
        val upstream = startMockHttpServer { exchange ->
            sendText(exchange, 200, "text/plain", "tunneled-ok")
        }
        val proxy = HttpProxyOracle(adb = Adb("test-serial"), packageName = "com.example.app", enabled = true)
        try {
            val port = proxy.startProxyOnly(initializeCa = false)
            val upPort = upstream.address.port

            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 5_000
                val out = sock.getOutputStream()
                val inp = sock.getInputStream()
                out.write("CONNECT 127.0.0.1:$upPort HTTP/1.1\r\nHost: 127.0.0.1:$upPort\r\n\r\n".toByteArray())
                out.flush()
                val connectHeaders = readUntilBlankLine(inp)
                assertTrue(connectHeaders.startsWith("HTTP/1.1 200"), "Expected 200 CONNECT, got: $connectHeaders")

                // Send plain HTTP over the raw TCP tunnel to prove bytes flow untouched.
                out.write("GET /hello HTTP/1.1\r\nHost: 127.0.0.1:$upPort\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val tunneledResp = inp.readBytes().toString(Charsets.UTF_8)
                assertTrue(tunneledResp.contains("200"), "Expected 200 from tunneled upstream: $tunneledResp")
                assertTrue(tunneledResp.contains("tunneled-ok"), "Expected body from tunneled upstream: $tunneledResp")
            }
        } finally {
            proxy.close()
            upstream.stop(0)
        }
    }

    @Test
    fun ephemeralCaConnectMitmCapturesHttps503AndMatchesSubjectHash() {
        // Spin up a local mock HTTPS upstream backed by its own ephemeral CA.
        val upstreamCa = MitmCertificateAuthority.create {}
        val upstreamSsl = upstreamCa.sslContextForHost("127.0.0.1")
        val httpsUpstream = startMockHttpsServer(upstreamSsl) { exchange ->
            when (exchange.requestURI.path) {
                "/ok" -> sendText(exchange, 200, "application/json", """{"tls":"ok"}""")
                "/fail503" -> sendText(exchange, 503, "application/json", """{"error":"unavailable"}""")
                else -> sendText(exchange, 404, "text/plain", "nope")
            }
        }

        val proxy = HttpProxyOracle(adb = Adb("test-serial"), packageName = "com.example.app", enabled = true)
        try {
            // Trust the mock upstream's self-signed CA for upstream forwarding in this unit test.
            proxy.upstreamSslContext = trustContextFor(upstreamCa.certificate)

            val port = proxy.startProxyOnly(initializeCa = true)
            assertTrue(proxy.rootMitmActive)

            val caCert = assertNotNull(proxy.caCertificate)
            val hash = assertNotNull(proxy.caSubjectHash)
            assertTrue(hash.matches(Regex("^[0-9a-f]{8}$")), "Expected 8-char hex hash, got: $hash")

            // Verify X509_NAME_hash_old formula directly.
            val md5 = MessageDigest.getInstance("MD5").digest(caCert.subjectX500Principal.encoded)
            val expectedHash = "%08x".format(
                (md5[0].toLong() and 0xffL) or
                    ((md5[1].toLong() and 0xffL) shl 8) or
                    ((md5[2].toLong() and 0xffL) shl 16) or
                    ((md5[3].toLong() and 0xffL) shl 24)
            )
            assertEquals(expectedHash, hash)

            // Client SSLContext trusting ONLY the proxy's ephemeral CA.
            val clientSsl = trustContextFor(caCert)
            val upPort = httpsUpstream.address.port

            val (s200, b200) = httpsViaConnectProxy(port, "https://127.0.0.1:$upPort/ok", clientSsl)
            assertEquals(200, s200)
            assertEquals("""{"tls":"ok"}""", b200)
            assertEquals(emptyList(), proxy.drainHttpErrors())

            val (s503, b503) = httpsViaConnectProxy(port, "https://127.0.0.1:$upPort/fail503", clientSsl)
            assertEquals(503, s503)
            assertEquals("""{"error":"unavailable"}""", b503)

            val errors = proxy.drainHttpErrors()
            assertEquals(1, errors.size)
            assertEquals("GET", errors[0].method)
            assertEquals("https://127.0.0.1:$upPort/fail503", errors[0].url)
            assertEquals(503, errors[0].status)
        } finally {
            proxy.close()
            httpsUpstream.stop(0)
            upstreamCa.close()
        }
    }

    @Test
    fun parsesTlsClientHelloSniAndHandlesTransparentTlsMitmHandshake() {
        // 1. Unit test the pure-Kotlin SNI parser directly.
        val helloWithSni = buildSyntheticClientHello("api.transparent.test")
        assertEquals("api.transparent.test", MitmCertificateAuthority.parseClientHelloSni(helloWithSni))
        assertNull(MitmCertificateAuthority.parseClientHelloSni(buildSyntheticClientHello(null)))
        assertNull(MitmCertificateAuthority.parseClientHelloSni(byteArrayOf(0x16, 0x03, 0x01, 0x00, 0x02, 0x01)))
        assertNull(MitmCertificateAuthority.parseClientHelloSni("GET / HTTP/1.1\r\n".toByteArray()))

        // 2. Full transparent 0x16 TLS MITM handshake against the live proxy port.
        val upstreamCa = MitmCertificateAuthority.create {}
        val upstreamSsl = upstreamCa.sslContextForHost("127.0.0.1")
        val httpsUpstream = startMockHttpsServer(upstreamSsl) { exchange ->
            when (exchange.requestURI.path) {
                "/v1/error" -> sendText(exchange, 503, "application/json", """{"upstream":"down"}""")
                else -> sendText(exchange, 200, "application/json", """{"transparent":true}""")
            }
        }

        val proxyLogs = mutableListOf<String>()
        val proxy = HttpProxyOracle(
            adb = Adb("test-serial"),
            packageName = "com.example.app",
            enabled = true,
            allowedHosts = setOf("api.transparent.test"),
            log = { proxyLogs += it },
        )
        try {
            proxy.upstreamSslContext = trustContextFor(upstreamCa.certificate)
            proxy.upstreamTargetResolver = { _, _, _ -> "127.0.0.1" to httpsUpstream.address.port }

            val port = proxy.startProxyOnly(initializeCa = true)
            val caCert = assertNotNull(proxy.caCertificate)
            val clientSsl = trustContextFor(caCert)

            // Connect directly with TLS ClientHello (no HTTP CONNECT!) as iptables REDIRECT does.
            val okResponse = transparentTlsGet(port, "api.transparent.test", "/v1/ok", clientSsl)
            assertTrue(okResponse.contains("200 OK"), "Expected 200 OK from transparent TLS upstream, got: $okResponse")
            assertTrue(okResponse.contains("""{"transparent":true}"""), "Expected upstream body, got: $okResponse")
            assertEquals(emptyList(), proxy.drainHttpErrors())

            val errResponse = transparentTlsGet(port, "api.transparent.test", "/v1/error", clientSsl)
            assertTrue(errResponse.contains("503 Service Unavailable"), "Expected 503 from transparent TLS upstream, got: $errResponse")
            assertTrue(errResponse.contains("""{"upstream":"down"}"""), "Expected upstream body, got: $errResponse")
            val errors = proxy.drainHttpErrors()
            assertEquals(1, errors.size)
            assertEquals("https://api.transparent.test/v1/error", errors[0].url)
            assertEquals(503, errors[0].status)

            // Transparent TLS to a disallowed SNI host is blocked and recorded without upstream hit.
            // Use a fresh SSLContext so JSSE does not reuse the TLS session cached for ("127.0.0.1", port).
            val freshClientSsl = trustContextFor(caCert)
            val blockedResult = runCatching {
                transparentTlsGet(port, "blocked.sni.test", "/", freshClientSsl)
            }
            assertTrue(blockedResult.isFailure, "Expected TLS handshake to blocked SNI host to fail")
            assertTrue(
                blockedResult.exceptionOrNull() is java.io.IOException,
                "Expected IOException from closed TLS connection, got: ${blockedResult.exceptionOrNull()}",
            )
            val blocked = proxy.drainBlockedRequests()
            assertEquals(1, blocked.size, "blockedResult=$blockedResult, proxyLogs=$proxyLogs")
            assertEquals("TLS", blocked[0].method)
            assertEquals("blocked.sni.test", blocked[0].host)
            assertEquals("not_in_allowed_hosts", blocked[0].reason)
        } finally {
            proxy.close()
            httpsUpstream.stop(0)
            upstreamCa.close()
        }
    }

    @Test
    fun handlesTransparentPlainHttpAndCapsHttpErrorsAt50() {
        val upstream = startMockHttpServer { exchange ->
            when (exchange.requestURI.path) {
                "/transparent" -> sendText(exchange, 200, "text/plain", "port80-ok")
                else -> sendText(exchange, 500, "text/plain", "err")
            }
        }
        val proxy = HttpProxyOracle(adb = Adb("test-serial"), packageName = "com.example.app", enabled = true)
        try {
            val port = proxy.startProxyOnly(initializeCa = false)
            val upPort = upstream.address.port

            // Origin-form HTTP/1.1 request with Host header (as redirected by iptables --dport 80).
            val transparentResp = rawHttpExchange(
                port,
                "GET /transparent HTTP/1.1\r\nHost: 127.0.0.1:$upPort\r\nConnection: close\r\n\r\n",
            )
            assertTrue(transparentResp.startsWith("HTTP/1.1 200"), "Expected 200 for transparent HTTP: $transparentResp")
            assertTrue(transparentResp.contains("port80-ok"), "Expected upstream body: $transparentResp")

            // Verify bounded error queue (max 50 per step).
            repeat(55) { idx ->
                val (status, _) = httpViaProxy(port, "http://127.0.0.1:$upPort/fail-$idx")
                assertEquals(500, status)
            }
            val errors = proxy.drainHttpErrors()
            assertEquals(50, errors.size, "httpErrors must be bounded to 50 per step")
        } finally {
            proxy.close()
            upstream.stop(0)
        }
    }

    @Test
    fun deviceSetupAndTeardownNonRootAndRootMitm() {
        val dir = Files.createTempDirectory("bombadil-proxy-adb-test").toFile()
        try {
            // --- Case 1: Disabled proxy touches nothing ---
            val disabledLog = File(dir, "disabled.log")
            val disabledAdb = createFakeAdb(dir, "adb-disabled", disabledLog, uid = "2000")
            val disabledProxy = HttpProxyOracle(adb = disabledAdb, packageName = "com.example.app", enabled = false)
            assertFalse(disabledProxy.start())
            assertFalse(disabledProxy.isActive)
            assertNull(disabledProxy.localPort)
            disabledProxy.close()
            assertFalse(disabledLog.exists(), "Disabled proxy must not invoke adb")

            // --- Case 2: Non-root mode sets global http_proxy and cleans up ---
            val nonRootLog = File(dir, "nonroot.log")
            val nonRootAdb = createFakeAdb(dir, "adb-nonroot", nonRootLog, uid = "2000")
            val nonRootProxy = HttpProxyOracle(
                adb = nonRootAdb,
                packageName = "com.example.app",
                enabled = true,
                mitmRoot = false,
            )
            assertTrue(nonRootProxy.start())
            assertTrue(nonRootProxy.isActive)
            assertFalse(nonRootProxy.rootMitmActive)
            val nonRootPort = assertNotNull(nonRootProxy.localPort)
            nonRootProxy.close()
            assertFalse(nonRootProxy.isActive)

            val nonRootCmds = nonRootLog.readLines()
            assertTrue(nonRootCmds.any { it.contains("reverse tcp:$nonRootPort tcp:$nonRootPort") }, "Missing adb reverse: $nonRootCmds")
            assertTrue(nonRootCmds.any { it.contains("settings put global http_proxy 127.0.0.1:$nonRootPort") }, "Missing settings put: $nonRootCmds")
            assertTrue(nonRootCmds.any { it.contains("settings delete global http_proxy") }, "Missing settings delete: $nonRootCmds")
            assertTrue(nonRootCmds.any { it.contains("reverse --remove tcp:$nonRootPort") }, "Missing reverse --remove: $nonRootCmds")

            // --- Case 3: Root MITM mode mounts Conscrypt CA, installs iptables rules, and cleans up ---
            val rootLog = File(dir, "root.log")
            val rootAdb = createFakeAdb(dir, "adb-root", rootLog, uid = "0")
            val rootProxy = HttpProxyOracle(
                adb = rootAdb,
                packageName = "com.example.app",
                enabled = true,
                mitmRoot = true,
            )
            assertTrue(rootProxy.start())
            assertTrue(rootProxy.isActive)
            assertTrue(rootProxy.rootMitmActive)
            val rootPort = assertNotNull(rootProxy.localPort)
            val hash = assertNotNull(rootProxy.caSubjectHash)
            rootProxy.close()
            assertFalse(rootProxy.isActive)
            assertFalse(rootProxy.rootMitmActive)

            val rootCmds = rootLog.readLines()
            assertTrue(rootCmds.any { it.contains("reverse tcp:$rootPort tcp:$rootPort") }, "Missing reverse: $rootCmds")
            assertTrue(rootCmds.any { it.contains("push ") && it.contains("/data/local/tmp/$hash.0") }, "Missing cert push: $rootCmds")
            assertTrue(rootCmds.any { it.contains("mount --bind") && it.contains("nsenter --mount=/proc/") }, "Missing Conscrypt APEX mount + nsenter: $rootCmds")
            assertTrue(rootCmds.any { it.contains("iptables -t nat -N BOMBADIL_MITM") }, "Missing BOMBADIL_MITM NAT chain create: $rootCmds")
            assertTrue(rootCmds.any { it.contains("iptables -t nat -A BOMBADIL_MITM -m owner --uid-owner 10248 -p tcp --dport 80 ! -d 127.0.0.1 -j REDIRECT --to-ports $rootPort") }, "Missing iptables 80 add: $rootCmds")
            assertTrue(rootCmds.any { it.contains("iptables -t nat -A BOMBADIL_MITM -m owner --uid-owner 10248 -p tcp --dport 443 ! -d 127.0.0.1 -j REDIRECT --to-ports $rootPort") }, "Missing iptables 443 add: $rootCmds")
            assertTrue(rootCmds.any { it.contains("iptables -t nat -I OUTPUT 1 -j BOMBADIL_MITM") }, "Missing NAT OUTPUT jump: $rootCmds")
            assertTrue(rootCmds.any { it.contains("iptables -t filter -N BOMBADIL_MITM") && it.contains("-p udp --dport 443 ! -d 127.0.0.1 -j REJECT") }, "Missing QUIC UDP 443 reject rule: $rootCmds")
            assertTrue(rootCmds.any { it.contains("iptables -t nat -D OUTPUT -j BOMBADIL_MITM") && it.contains("iptables -t nat -F BOMBADIL_MITM") && it.contains("iptables -t nat -X BOMBADIL_MITM") }, "Missing NAT BOMBADIL_MITM cleanup: $rootCmds")
            assertTrue(rootCmds.any { it.contains("iptables -t filter -D OUTPUT -j BOMBADIL_MITM") && it.contains("iptables -t filter -F BOMBADIL_MITM") && it.contains("iptables -t filter -X BOMBADIL_MITM") }, "Missing filter BOMBADIL_MITM cleanup: $rootCmds")
            assertTrue(rootCmds.any { it.contains("umount") && it.contains("/apex/com.android.conscrypt/cacerts") }, "Missing Conscrypt umount: $rootCmds")
            assertTrue(rootCmds.any { it.contains("reverse --remove tcp:$rootPort") }, "Missing reverse --remove: $rootCmds")

            // --- Case 3b: Custom proxy ports & cleanupStaleDeviceState ---
            val customLog = File(dir, "custom.log")
            val customAdb = createFakeAdb(dir, "adb-custom", customLog, uid = "0")
            val customProxy = HttpProxyOracle(
                adb = customAdb,
                packageName = "com.example.app",
                enabled = true,
                mitmRoot = true,
                proxyPorts = listOf(80, 443, 8443),
            )
            customProxy.cleanupStaleDeviceState()
            assertTrue(customProxy.start())
            val customPort = assertNotNull(customProxy.localPort)
            customProxy.close()
            val customCmds = customLog.readLines()
            assertTrue(customCmds.any { it.contains("--dport 8443 ! -d 127.0.0.1 -j REDIRECT --to-ports $customPort") }, "Missing custom port 8443 rule: $customCmds")
            assertTrue(customCmds.any { it.contains("settings delete global http_proxy") }, "cleanupStaleDeviceState should clear global http_proxy: $customCmds")
            assertEquals(listOf(80, 443, 8080), HttpProxyOracle.parsePorts("80, 443, 8080, 99999, invalid, 80"))
            assertEquals(AndroidProxyDevice.DEFAULT_PROXY_PORTS, HttpProxyOracle.parsePorts("bad"))

            // --- Case 4: Root unavailable falls back cleanly to non-root mode ---
            val fallbackLog = File(dir, "fallback.log")
            val fallbackAdb = createFakeAdb(dir, "adb-fallback", fallbackLog, uid = "2000")
            val logs = mutableListOf<String>()
            val fallbackProxy = HttpProxyOracle(
                adb = fallbackAdb,
                packageName = "com.example.app",
                enabled = true,
                mitmRoot = true,
                log = { logs += it },
            )
            assertTrue(fallbackProxy.start())
            assertTrue(fallbackProxy.isActive)
            assertFalse(fallbackProxy.rootMitmActive)
            val fbPort = assertNotNull(fallbackProxy.localPort)
            fallbackProxy.close()

            val fbCmds = fallbackLog.readLines()
            assertTrue(fbCmds.any { it.contains(" root") }, "Should attempt adb root once: $fbCmds")
            assertTrue(fbCmds.any { it.contains("settings put global http_proxy 127.0.0.1:$fbPort") }, "Should fall back to global http_proxy: $fbCmds")
            assertTrue(fbCmds.any { it.contains("settings delete global http_proxy") }, "Should clean up global http_proxy: $fbCmds")
            assertTrue(logs.any { it.contains("falling back to non-root", ignoreCase = true) }, "Should log root fallback: $logs")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun websocketUpgradePreservesHeadersAndTunnelsBidirectionally() {
        val upstreamServer = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val receivedUpgradeHeader = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val serverThread = Thread {
            runCatching {
                upstreamServer.accept().use { sock ->
                    sock.soTimeout = 5_000
                    val inp = sock.getInputStream()
                    val head = readUntilBlankLine(inp)
                    receivedUpgradeHeader.set(head)
                    val out = sock.getOutputStream()
                    out.write(
                        ("HTTP/1.1 101 Switching Protocols\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n")
                            .toByteArray(Charsets.ISO_8859_1),
                    )
                    out.flush()
                    val buf = ByteArray(5)
                    val n = inp.read(buf)
                    if (n > 0) {
                        out.write("echo:".toByteArray(Charsets.US_ASCII))
                        out.write(buf, 0, n)
                        out.flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val proxy = HttpProxyOracle(adb = Adb("test", "/bin/true"), packageName = "com.example.app", enabled = true)
        try {
            val proxyPort = proxy.startProxyOnly(initializeCa = false)
            proxy.upstreamTargetResolver = { _, _, _ -> "127.0.0.1" to upstreamServer.localPort }

            Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 5_000
                val out = client.getOutputStream()
                val inp = client.getInputStream()
                out.write(
                    ("GET http://ws.example.com/chat HTTP/1.1\r\n" +
                        "Host: ws.example.com\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                        "Sec-WebSocket-Version: 13\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                )
                out.flush()
                val respHead = readUntilBlankLine(inp)
                assertTrue(respHead.startsWith("HTTP/1.1 101"), "Expected 101 Switching Protocols, got: $respHead")
                assertTrue(respHead.contains("Upgrade: websocket", ignoreCase = true), "Missing Upgrade header: $respHead")
                assertTrue(respHead.contains("Connection: Upgrade", ignoreCase = true), "Missing Connection: Upgrade header: $respHead")

                out.write("hello".toByteArray(Charsets.US_ASCII))
                out.flush()
                val reply = inp.readNBytes(10).toString(Charsets.US_ASCII)
                assertEquals("echo:hello", reply)
            }
            val upstreamHead = receivedUpgradeHeader.get() ?: ""
            assertTrue(upstreamHead.contains("Upgrade: websocket", ignoreCase = true), "Upstream missing Upgrade header: $upstreamHead")
            assertTrue(upstreamHead.contains("Connection: Upgrade", ignoreCase = true), "Upstream missing Connection header: $upstreamHead")
        } finally {
            proxy.close()
            runCatching { upstreamServer.close() }
            serverThread.join(1_000)
        }
    }

    // ---- Test Helpers ----

    private fun startMockHttpServer(handler: (com.sun.net.httpserver.HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange -> handler(exchange) }
        server.executor = Executors.newCachedThreadPool()
        server.start()
        return server
    }

    private fun startMockHttpsServer(
        sslContext: SSLContext,
        handler: (com.sun.net.httpserver.HttpExchange) -> Unit,
    ): HttpsServer {
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(sslContext)
        server.createContext("/") { exchange -> handler(exchange) }
        server.executor = Executors.newCachedThreadPool()
        server.start()
        return server
    }

    private fun sendText(
        exchange: com.sun.net.httpserver.HttpExchange,
        status: Int,
        contentType: String,
        body: String,
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", contentType)
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun httpViaProxy(proxyPort: Int, url: String): Pair<Int, String> {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort))
        val conn = URI.create(url).toURL().openConnection(proxy) as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.instanceFollowRedirects = false
        val status = conn.responseCode
        val stream = if (status >= 400) conn.errorStream else conn.inputStream
        val body = stream?.bufferedReader()?.readText().orEmpty()
        conn.disconnect()
        return status to body
    }

    private fun httpsViaConnectProxy(proxyPort: Int, url: String, sslContext: SSLContext): Pair<Int, String> {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort))
        val conn = URI.create(url).toURL().openConnection(proxy) as HttpsURLConnection
        conn.sslSocketFactory = sslContext.socketFactory
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.instanceFollowRedirects = false
        val status = conn.responseCode
        val stream = if (status >= 400) conn.errorStream else conn.inputStream
        val body = stream?.bufferedReader()?.readText().orEmpty()
        conn.disconnect()
        return status to body
    }

    private fun transparentTlsGet(proxyPort: Int, sniHost: String, path: String, sslContext: SSLContext): String {
        val socket = sslContext.socketFactory.createSocket("127.0.0.1", proxyPort) as SSLSocket
        socket.use { ssl ->
            ssl.soTimeout = 5_000
            val params = ssl.sslParameters
            params.serverNames = listOf(SNIHostName(sniHost))
            params.endpointIdentificationAlgorithm = "HTTPS"
            ssl.sslParameters = params
            ssl.startHandshake()

            val peerCert = ssl.session.peerCertificates.first() as X509Certificate
            assertTrue(
                peerCert.subjectX500Principal.name.contains("CN=$sniHost"),
                "Expected leaf cert CN=$sniHost, got: ${peerCert.subjectX500Principal.name}",
            )

            val out = ssl.getOutputStream()
            out.write("GET $path HTTP/1.1\r\nHost: $sniHost\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            return ssl.getInputStream().readBytes().toString(Charsets.UTF_8)
        }
    }

    private fun rawHttpExchange(proxyPort: Int, rawRequest: String): String =
        Socket("127.0.0.1", proxyPort).use { sock ->
            sock.soTimeout = 5_000
            sock.getOutputStream().write(rawRequest.toByteArray(Charsets.US_ASCII))
            sock.getOutputStream().flush()
            sock.getInputStream().readBytes().toString(Charsets.UTF_8)
        }

    private fun readUntilBlankLine(input: java.io.InputStream): String {
        val out = ByteArrayOutputStream()
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0
        while (true) {
            val b = input.read()
            if (b == -1) break
            out.write(b)
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }
        return out.toString(Charsets.ISO_8859_1)
    }

    private fun trustContextFor(caCert: X509Certificate): SSLContext {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("ca", caCert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(ks)
        }
        return SSLContext.getInstance("TLS").apply {
            init(null, tmf.trustManagers, null)
        }
    }

    private fun buildSyntheticClientHello(sniHost: String?): ByteArray {
        val extensions = ByteArrayOutputStream()
        if (sniHost != null) {
            val hostBytes = sniHost.toByteArray(Charsets.US_ASCII)
            val listLen = 1 + 2 + hostBytes.size
            val extLen = 2 + listLen
            // Extension type 0x0000 (server_name)
            extensions.write(0x00); extensions.write(0x00)
            extensions.write((extLen shr 8) and 0xff); extensions.write(extLen and 0xff)
            // ServerNameList length
            extensions.write((listLen shr 8) and 0xff); extensions.write(listLen and 0xff)
            // NameType host_name (0) + HostName length + bytes
            extensions.write(0x00)
            extensions.write((hostBytes.size shr 8) and 0xff); extensions.write(hostBytes.size and 0xff)
            extensions.write(hostBytes)
        }
        val extBytes = extensions.toByteArray()

        val body = ByteArrayOutputStream()
        // ClientVersion TLS 1.2 (0x03 0x03)
        body.write(0x03); body.write(0x03)
        // Random (32 bytes)
        body.write(ByteArray(32))
        // SessionID len = 0
        body.write(0x00)
        // CipherSuites len = 2 (TLS_AES_128_GCM_SHA256 = 0x13 0x01)
        body.write(0x00); body.write(0x02); body.write(0x13); body.write(0x01)
        // CompressionMethods len = 1 (null = 0x00)
        body.write(0x01); body.write(0x00)
        // Extensions
        body.write((extBytes.size shr 8) and 0xff); body.write(extBytes.size and 0xff)
        body.write(extBytes)
        val bodyBytes = body.toByteArray()

        val handshake = ByteArrayOutputStream()
        handshake.write(0x01) // ClientHello
        handshake.write((bodyBytes.size shr 16) and 0xff)
        handshake.write((bodyBytes.size shr 8) and 0xff)
        handshake.write(bodyBytes.size and 0xff)
        handshake.write(bodyBytes)
        val hsBytes = handshake.toByteArray()

        val record = ByteArrayOutputStream()
        record.write(0x16) // Handshake
        record.write(0x03); record.write(0x01) // TLS 1.0 record version
        record.write((hsBytes.size shr 8) and 0xff); record.write(hsBytes.size and 0xff)
        record.write(hsBytes)
        return record.toByteArray()
    }

    private fun createFakeAdb(dir: File, name: String, logFile: File, uid: String): Adb {
        val script = File(dir, name).apply {
            writeText(
                """
                |#!/bin/sh
                |echo "${'$'}*" >> '${logFile.absolutePath}'
                |case "${'$'}*" in
                |  *"id -u"*)
                |    echo "$uid"
                |    ;;
                |  *"if [ -d '/apex/com.android.conscrypt/cacerts'"*)
                |    echo "/apex/com.android.conscrypt/cacerts"
                |    ;;
                |  *"dumpsys package"*)
                |    echo "  appId=10248"
                |    ;;
                |esac
                |exit 0
                """.trimMargin()
            )
            setExecutable(true)
        }
        return Adb("emulator-5554", adb = script.absolutePath)
    }
}
