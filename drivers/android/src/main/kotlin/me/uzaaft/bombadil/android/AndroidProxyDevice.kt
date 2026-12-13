package me.uzaaft.bombadil.android

/** Device-side ADB plumbing for [HttpProxyOracle] (reverse tunnel, global proxy, root Conscrypt CA + iptables). */
internal class AndroidProxyDevice(
    private val adb: Adb,
    private val packageName: String,
    private val log: (String) -> Unit,
    private val proxyPorts: List<Int> = DEFAULT_PROXY_PORTS,
    private val blockQuic: Boolean = true,
) {
    private var reversePort: Int? = null
    private var globalProxySet = false
    private var conscryptMounted = false
    private var mountedCacertsDir: String? = null
    private var pushedCertPath: String? = null
    private var iptablesInstalled = false

    fun ensureRoot(): Boolean {
        val uid = runCatching { adb.shell("id -u", timeoutSeconds = 5).trim() }.getOrNull()
        if (uid == "0") return true
        log("Shell is not root (uid=$uid); attempting `adb root` once")
        runCatching { adb.run("root", timeoutSeconds = 15) }
        runCatching { adb.run("wait-for-device", timeoutSeconds = 15) }
        return runCatching { adb.shell("id -u", timeoutSeconds = 5).trim() }.getOrNull() == "0"
    }

    fun setupReverse(port: Int) {
        adb.run("reverse", "tcp:$port", "tcp:$port", timeoutSeconds = 10)
        reversePort = port
    }

    fun installGlobalProxy(port: Int) {
        adb.shell("settings put global http_proxy 127.0.0.1:$port", timeoutSeconds = 10)
        globalProxySet = true
    }

    fun installRootMitm(ca: MitmCertificateAuthority, port: Int): Boolean {
        val hashFile = "${ca.subjectHash}.0"
        val deviceCert = "/data/local/tmp/$hashFile"
        return runCatching {
            adb.run("push", ca.androidCertFile.absolutePath, deviceCert, timeoutSeconds = 15)
            pushedCertPath = deviceCert
            val targetCacerts = runCatching {
                adb.shell("if [ -d '$APEX_CACERTS_DIR' ]; then echo '$APEX_CACERTS_DIR'; else echo '$LEGACY_CACERTS_DIR'; fi", 5).trim()
            }.getOrDefault(APEX_CACERTS_DIR).ifEmpty { APEX_CACERTS_DIR }
            val escapedPkg = shellSingleQuote(packageName)
            conscryptMounted = true; mountedCacertsDir = targetCacerts
            adb.shell(
                "set -e; TMP_CACERTS='$TMP_CACERTS_DIR'; APEX_CACERTS='$targetCacerts'; CERT_FILE='$deviceCert'; " +
                    "umount \"\$APEX_CACERTS\" 2>/dev/null || true; umount \"\$TMP_CACERTS\" 2>/dev/null || true; " +
                    "mkdir -p \"\$TMP_CACERTS\"; mount -t tmpfs tmpfs \"\$TMP_CACERTS\"; " +
                    "cp \"\$APEX_CACERTS\"/* \"\$TMP_CACERTS\"/ 2>/dev/null || true; cp \"\$CERT_FILE\" \"\$TMP_CACERTS/$hashFile\"; " +
                    "chown -R 0:0 \"\$TMP_CACERTS\" 2>/dev/null || true; chmod 644 \"\$TMP_CACERTS\"/*; " +
                    "chcon -R u:object_r:system_file:s0 \"\$TMP_CACERTS\" 2>/dev/null || true; " +
                    "mount --bind \"\$TMP_CACERTS\" \"\$APEX_CACERTS\"; " +
                    "PIDS=\"\$(pidof zygote 2>/dev/null || true) \$(pidof zygote64 2>/dev/null || true) \$(pidof $escapedPkg 2>/dev/null || true)\"; " +
                    "for ZPID in \$PIDS; do [ -n \"\$ZPID\" ] || continue; " +
                    "nsenter --mount=/proc/\$ZPID/ns/mnt -- /system/bin/mount --bind \"\$TMP_CACERTS\" \"\$APEX_CACERTS\" 2>/dev/null || " +
                    "nsenter --mount=/proc/\$ZPID/ns/mnt -- mount --bind \"\$TMP_CACERTS\" \"\$APEX_CACERTS\" 2>/dev/null || true; done",
                timeoutSeconds = 15,
            )

            val appUid = parsePackageUid(adb.shell("dumpsys package $escapedPkg", timeoutSeconds = 10))
            if (appUid != null) {
                val ports = proxyPorts.ifEmpty { DEFAULT_PROXY_PORTS }
                cleanupIptables()
                iptablesInstalled = true
                val natRules = buildString {
                    append("set -e; ")
                    append("iptables -t nat -N $IPTABLES_CHAIN; ")
                    for (dport in ports) {
                        append("iptables -t nat -A $IPTABLES_CHAIN -m owner --uid-owner $appUid -p tcp --dport $dport ! -d 127.0.0.1 -j REDIRECT --to-ports $port; ")
                    }
                    append("iptables -t nat -I OUTPUT 1 -j $IPTABLES_CHAIN")
                }
                adb.shell(natRules, timeoutSeconds = 10)
                if (blockQuic && 443 in ports) {
                    runCatching {
                        val quicCmd = "set -e; " +
                            "iptables -t filter -N $IPTABLES_CHAIN; " +
                            "(iptables -t filter -A $IPTABLES_CHAIN -m owner --uid-owner $appUid -p udp --dport 443 ! -d 127.0.0.1 -j REJECT 2>/dev/null || " +
                            "iptables -t filter -A $IPTABLES_CHAIN -m owner --uid-owner $appUid -p udp --dport 443 ! -d 127.0.0.1 -j DROP); " +
                            "iptables -t filter -I OUTPUT 1 -j $IPTABLES_CHAIN"
                        adb.shell(quicCmd, timeoutSeconds = 10)
                    }.onFailure { log("QUIC UDP 443 reject rule skipped: ${it.message}") }
                }
                // Best-effort IPv6 containment so apps cannot bypass IPv4 NAT REDIRECT via AAAA records.
                runCatching {
                    val v6Cmd = buildString {
                        append("set -e; ")
                        append("ip6tables -t filter -N $IPTABLES_CHAIN; ")
                        for (dport in ports) {
                            append("(ip6tables -t filter -A $IPTABLES_CHAIN -m owner --uid-owner $appUid -p tcp --dport $dport ! -d ::1 -j REJECT 2>/dev/null || ")
                            append("ip6tables -t filter -A $IPTABLES_CHAIN -m owner --uid-owner $appUid -p tcp --dport $dport ! -d ::1 -j DROP); ")
                        }
                        if (blockQuic && 443 in ports) {
                            append("(ip6tables -t filter -A $IPTABLES_CHAIN -m owner --uid-owner $appUid -p udp --dport 443 ! -d ::1 -j REJECT 2>/dev/null || ")
                            append("ip6tables -t filter -A $IPTABLES_CHAIN -m owner --uid-owner $appUid -p udp --dport 443 ! -d ::1 -j DROP); ")
                        }
                        append("ip6tables -t filter -I OUTPUT 1 -j $IPTABLES_CHAIN")
                    }
                    adb.shell(v6Cmd, timeoutSeconds = 10)
                }.onFailure { log("IPv6 containment rule skipped: ${it.message}") }
            } else {
                log("Could not resolve UID for $packageName; using global http_proxy with mounted MITM CA")
                installGlobalProxy(port)
            }
            true
        }.getOrElse { log("Root MITM setup error: ${it.message}"); false }
    }

    fun cleanupIptables() {
        runCatching {
            adb.shell(
                "while iptables -t nat -D OUTPUT -j $IPTABLES_CHAIN 2>/dev/null; do :; done; " +
                    "iptables -t nat -F $IPTABLES_CHAIN 2>/dev/null || true; " +
                    "iptables -t nat -X $IPTABLES_CHAIN 2>/dev/null || true; " +
                    "while iptables -t filter -D OUTPUT -j $IPTABLES_CHAIN 2>/dev/null; do :; done; " +
                    "iptables -t filter -F $IPTABLES_CHAIN 2>/dev/null || true; " +
                    "iptables -t filter -X $IPTABLES_CHAIN 2>/dev/null || true; " +
                    "while ip6tables -t filter -D OUTPUT -j $IPTABLES_CHAIN 2>/dev/null; do :; done; " +
                    "ip6tables -t filter -F $IPTABLES_CHAIN 2>/dev/null || true; " +
                    "ip6tables -t filter -X $IPTABLES_CHAIN 2>/dev/null || true",
                timeoutSeconds = 10,
            )
        }.onFailure { log("Failed to flush $IPTABLES_CHAIN iptables chain: ${it.message}") }
    }

    fun cleanupStaleDeviceState() {
        cleanupIptables()
        runCatching {
            adb.shell(
                "settings delete global http_proxy 2>/dev/null || true; " +
                    "umount '$APEX_CACERTS_DIR' 2>/dev/null || true; " +
                    "umount '$LEGACY_CACERTS_DIR' 2>/dev/null || true; " +
                    "umount '$TMP_CACERTS_DIR' 2>/dev/null || true; " +
                    "rm -rf '$TMP_CACERTS_DIR'",
                timeoutSeconds = 10,
            )
        }
    }

    fun teardownRootMitm() {
        if (iptablesInstalled) {
            iptablesInstalled = false
            cleanupIptables()
        }
        if (conscryptMounted) {
            conscryptMounted = false
            val targetCacerts = mountedCacertsDir ?: APEX_CACERTS_DIR; mountedCacertsDir = null
            val escapedPkg = shellSingleQuote(packageName)
            val certCleanup = pushedCertPath?.let { " '$it'" } ?: ""; pushedCertPath = null
            runCatching {
                adb.shell(
                    "TMP_CACERTS='$TMP_CACERTS_DIR'; APEX_CACERTS='$targetCacerts'; " +
                        "PIDS=\"\$(pidof zygote 2>/dev/null || true) \$(pidof zygote64 2>/dev/null || true) \$(pidof $escapedPkg 2>/dev/null || true)\"; " +
                        "for ZPID in \$PIDS; do [ -n \"\$ZPID\" ] || continue; " +
                        "nsenter --mount=/proc/\$ZPID/ns/mnt -- /system/bin/umount \"\$APEX_CACERTS\" 2>/dev/null || " +
                        "nsenter --mount=/proc/\$ZPID/ns/mnt -- umount \"\$APEX_CACERTS\" 2>/dev/null || true; done; " +
                        "umount \"\$APEX_CACERTS\" 2>/dev/null || true; umount \"\$TMP_CACERTS\" 2>/dev/null || true; rm -rf \"\$TMP_CACERTS\"$certCleanup",
                    timeoutSeconds = 15,
                )
            }.onFailure { log("Failed to unmount Conscrypt CA: ${it.message}") }
        } else pushedCertPath?.let { path ->
            pushedCertPath = null
            runCatching { adb.shell("rm -f '$path'", timeoutSeconds = 5) }
        }
    }

    fun teardown() {
        teardownRootMitm()
        if (globalProxySet) {
            globalProxySet = false
            runCatching { adb.shell("settings delete global http_proxy", timeoutSeconds = 10) }
                .onFailure { log("Failed to clear global http_proxy: ${it.message}") }
        }
        reversePort?.let { port ->
            reversePort = null
            runCatching { adb.run("reverse", "--remove", "tcp:$port", timeoutSeconds = 10) }
                .onFailure { log("Failed to remove adb reverse tcp:$port: ${it.message}") }
        }
    }

    companion object {
        const val IPTABLES_CHAIN = "BOMBADIL_MITM"
        val DEFAULT_PROXY_PORTS = listOf(80, 443)
        private const val APEX_CACERTS_DIR = "/apex/com.android.conscrypt/cacerts"
        private const val LEGACY_CACERTS_DIR = "/system/etc/security/cacerts"
        private const val TMP_CACERTS_DIR = "/data/local/tmp/bombadil-cacerts"
        private val UID_REGEX = Regex("""\b(?:userId|appId)=(\d+)\b""")

        fun parsePackageUid(dumpsysOutput: String): Int? = UID_REGEX.find(dumpsysOutput)?.groupValues?.get(1)?.toIntOrNull()
    }
}
