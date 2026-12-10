package me.uzaaft.bombadil.android

/**
 * Manages all Android device-side proxy plumbing over ADB for [HttpProxyOracle]:
 * - Root shell detection / one-shot `adb root` elevation
 * - `adb reverse` port forwarding from device loopback to host proxy
 * - Non-root fallback via `settings put/delete global http_proxy`
 * - Root MITM CA injection into Android 14/15 Conscrypt APEX (`tmpfs` bind-mount,
 *   SELinux `chcon`, and `nsenter` propagation into `zygote`/`zygote64`/target app)
 * - UID-scoped `iptables -t nat` transparent redirect for TCP ports 80 and 443
 * - Idempotent teardown restoring device state cleanly
 */
internal class AndroidProxyDevice(
    private val adb: Adb,
    private val packageName: String,
    private val log: (String) -> Unit,
) {
    private var reversePort: Int? = null
    private var globalProxySet = false
    private var conscryptMounted = false
    private var mountedCacertsDir: String? = null
    private var pushedCertPath: String? = null
    private val installedIptablesRules = mutableListOf<String>()

    /**
     * Checks whether the ADB shell is running as root, attempting `adb root` once if not.
     * Must be called before [setupReverse] because `adb root` restarts `adbd` and drops
     * any previously registered reverse tunnels.
     */
    fun ensureRoot(): Boolean {
        val uid = runCatching { adb.shell("id -u", timeoutSeconds = 5).trim() }.getOrNull()
        if (uid == "0") return true
        log("Shell is not root (uid=$uid); attempting `adb root` once")
        runCatching { adb.run("root", timeoutSeconds = 15) }
        runCatching { adb.run("wait-for-device", timeoutSeconds = 15) }
        val uidAfter = runCatching { adb.shell("id -u", timeoutSeconds = 5).trim() }.getOrNull()
        return uidAfter == "0"
    }

    /** Exposes the host proxy loopback [port] on device loopback via `adb reverse`. */
    fun setupReverse(port: Int) {
        adb.run("reverse", "tcp:$port", "tcp:$port", timeoutSeconds = 10)
        reversePort = port
    }

    /** Configures Android's global HTTP proxy setting to point at the reversed loopback [port]. */
    fun installGlobalProxy(port: Int) {
        adb.shell("settings put global http_proxy 127.0.0.1:$port", timeoutSeconds = 10)
        globalProxySet = true
    }

    /**
     * Installs [ca] into Android's system trust store (Conscrypt APEX on API 34+, legacy
     * `/system/etc/security/cacerts` otherwise) and redirects the target package UID's
     * outbound TCP ports 80 and 443 to [port] via `iptables -t nat`.
     *
     * Falls back to [installGlobalProxy] with the mounted CA if the package UID cannot be
     * resolved. Returns `false` if CA installation fails.
     */
    fun installRootMitm(ca: MitmCertificateAuthority, port: Int): Boolean {
        val hashFileName = "${ca.subjectHash}.0"
        val deviceCertPath = "/data/local/tmp/$hashFileName"

        return runCatching {
            adb.run("push", ca.androidCertFile.absolutePath, deviceCertPath, timeoutSeconds = 15)
            pushedCertPath = deviceCertPath

            val targetCacerts = runCatching {
                adb.shell(
                    "if [ -d '$APEX_CACERTS_DIR' ]; then echo '$APEX_CACERTS_DIR'; else echo '$LEGACY_CACERTS_DIR'; fi",
                    timeoutSeconds = 5,
                ).trim()
            }.getOrDefault(APEX_CACERTS_DIR).ifEmpty { APEX_CACERTS_DIR }

            val escapedPkg = shellSingleQuote(packageName)
            val mountScript = buildString {
                append("set -e; ")
                append("TMP_CACERTS='$TMP_CACERTS_DIR'; ")
                append("APEX_CACERTS='$targetCacerts'; ")
                append("CERT_FILE='$deviceCertPath'; ")
                append("umount \"\$APEX_CACERTS\" 2>/dev/null || true; ")
                append("umount \"\$TMP_CACERTS\" 2>/dev/null || true; ")
                append("mkdir -p \"\$TMP_CACERTS\"; ")
                append("mount -t tmpfs tmpfs \"\$TMP_CACERTS\"; ")
                append("cp \"\$APEX_CACERTS\"/* \"\$TMP_CACERTS\"/ 2>/dev/null || true; ")
                append("cp \"\$CERT_FILE\" \"\$TMP_CACERTS/$hashFileName\"; ")
                append("chown -R 0:0 \"\$TMP_CACERTS\" 2>/dev/null || true; ")
                append("chmod 644 \"\$TMP_CACERTS\"/*; ")
                append("chcon -R u:object_r:system_file:s0 \"\$TMP_CACERTS\" 2>/dev/null || true; ")
                append("mount --bind \"\$TMP_CACERTS\" \"\$APEX_CACERTS\"; ")
                append("PIDS=\"\$(pidof zygote 2>/dev/null || true) \$(pidof zygote64 2>/dev/null || true) \$(pidof $escapedPkg 2>/dev/null || true)\"; ")
                append("for ZPID in \$PIDS; do ")
                append("[ -n \"\$ZPID\" ] || continue; ")
                append("nsenter --mount=/proc/\$ZPID/ns/mnt -- /system/bin/mount --bind \"\$TMP_CACERTS\" \"\$APEX_CACERTS\" 2>/dev/null || ")
                append("nsenter --mount=/proc/\$ZPID/ns/mnt -- mount --bind \"\$TMP_CACERTS\" \"\$APEX_CACERTS\" 2>/dev/null || true; ")
                append("done")
            }
            adb.shell(mountScript, timeoutSeconds = 15)
            conscryptMounted = true
            mountedCacertsDir = targetCacerts

            val dumpsys = adb.shell("dumpsys package $escapedPkg", timeoutSeconds = 10)
            val appUid = parsePackageUid(dumpsys)
            if (appUid != null) {
                for (dport in listOf(80, 443)) {
                    val rule = "OUTPUT -m owner --uid-owner $appUid -p tcp --dport $dport ! -d 127.0.0.1 -j REDIRECT --to-ports $port"
                    adb.shell("iptables -t nat -A $rule", timeoutSeconds = 10)
                    installedIptablesRules += rule
                }
            } else {
                log("Could not resolve UID for $packageName; using global http_proxy with mounted MITM CA")
                installGlobalProxy(port)
            }
            true
        }.getOrElse { err ->
            log("Root MITM setup error: ${err.message}")
            false
        }
    }

    /** Removes any installed iptables redirect rules, Conscrypt CA mount, and pushed cert file. */
    fun teardownRootMitm() {
        if (installedIptablesRules.isNotEmpty()) {
            val rulesToRemove = installedIptablesRules.toList().asReversed()
            installedIptablesRules.clear()
            for (rule in rulesToRemove) {
                runCatching { adb.shell("iptables -t nat -D $rule", timeoutSeconds = 10) }
                    .onFailure { log("Failed to delete iptables rule: ${it.message}") }
            }
        }

        if (conscryptMounted) {
            conscryptMounted = false
            val targetCacerts = mountedCacertsDir ?: APEX_CACERTS_DIR
            mountedCacertsDir = null
            val escapedPkg = shellSingleQuote(packageName)
            val certCleanup = pushedCertPath?.let { " '$it'" } ?: ""
            pushedCertPath = null
            val unmountScript = buildString {
                append("TMP_CACERTS='$TMP_CACERTS_DIR'; ")
                append("APEX_CACERTS='$targetCacerts'; ")
                append("PIDS=\"\$(pidof zygote 2>/dev/null || true) \$(pidof zygote64 2>/dev/null || true) \$(pidof $escapedPkg 2>/dev/null || true)\"; ")
                append("for ZPID in \$PIDS; do ")
                append("[ -n \"\$ZPID\" ] || continue; ")
                append("nsenter --mount=/proc/\$ZPID/ns/mnt -- /system/bin/umount \"\$APEX_CACERTS\" 2>/dev/null || ")
                append("nsenter --mount=/proc/\$ZPID/ns/mnt -- umount \"\$APEX_CACERTS\" 2>/dev/null || true; ")
                append("done; ")
                append("umount \"\$APEX_CACERTS\" 2>/dev/null || true; ")
                append("umount \"\$TMP_CACERTS\" 2>/dev/null || true; ")
                append("rm -rf \"\$TMP_CACERTS\"$certCleanup")
            }
            runCatching { adb.shell(unmountScript, timeoutSeconds = 15) }
                .onFailure { log("Failed to unmount Conscrypt CA: ${it.message}") }
        } else if (pushedCertPath != null) {
            val path = pushedCertPath!!
            pushedCertPath = null
            runCatching { adb.shell("rm -f '$path'", timeoutSeconds = 5) }
        }
    }

    /** Idempotently tears down all device-side state (root MITM, global proxy, and `adb reverse`). */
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
        private const val APEX_CACERTS_DIR = "/apex/com.android.conscrypt/cacerts"
        private const val LEGACY_CACERTS_DIR = "/system/etc/security/cacerts"
        private const val TMP_CACERTS_DIR = "/data/local/tmp/bombadil-cacerts"
        private val UID_REGEX = Regex("""\b(?:userId|appId)=(\d+)\b""")

        /** Extracts the numeric Android UID (`userId=` or `appId=`) from `dumpsys package` output. */
        fun parsePackageUid(dumpsysOutput: String): Int? =
            UID_REGEX.find(dumpsysOutput)?.groupValues?.get(1)?.toIntOrNull()

        private fun shellSingleQuote(value: String): String =
            "'" + value.replace("'", "'\"'\"'") + "'"
    }
}
