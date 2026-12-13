package me.uzaaft.bombadil.android

import me.uzaaft.bombadil.runDriver
import java.io.File

/**
 * Parsed CLI and environment configuration for launching an [AdbAppDriver] session.
 *
 * ```
 * bombadil-android --package <package> [--apk <file>] [--grant <permission>]...
 *                  [--no-clear] [--grant-all | --no-grant-all]
 *                  [--launch-uri <uri>] [--launch-extra <key=value>]...
 *                  [--allow-external-activities] [--allow-package <csv>] [--allow-intent-action <csv>]
 *                  [--no-screenshots] [--screenshot-format jpeg|png]
 *                  [--no-controller] [--no-jvmti] [--min-idle-ms <ms>]
 *                  [--snapshot <name>] [--save-snapshot]
 *                  [--http-proxy] [--mitm-root] [--proxy-ports <csv>]
 *                  [--allowed-hosts <csv>] [--blocked-hosts <csv>] [--http-timeout-ms <ms>]
 * ```
 */
data class AndroidDriverConfig(
    val packageName: String,
    val apk: String? = null,
    val permissions: List<String> = emptyList(),
    val clearData: Boolean = true,
    val grantAllPermissions: Boolean = apk != null,
    val launchUri: String? = null,
    val launchExtras: List<Pair<String, String>> = emptyList(),
    val allowExternalActivities: Boolean = false,
    val screenshots: Boolean = true,
    val screenshotFormat: ScreenshotFormat = ScreenshotFormat.JPEG,
    val useActivityController: Boolean = true,
    val activityControllerAllowlist: List<String> = ActivityController.DEFAULT_ALLOWLIST,
    val allowedIntentActions: List<String>? = null,
    val useJvmti: Boolean = true,
    val minIdleWaitMs: Long = JvmtiMonitor.DEFAULT_MIN_IDLE_WAIT_MS,
    val snapshotName: String? = null,
    val saveSnapshot: Boolean = false,
    val useHttpProxy: Boolean = false,
    val mitmRoot: Boolean = false,
    val allowedHosts: Set<String> = emptySet(),
    val blockedHosts: Set<String> = emptySet(),
    val httpUpstreamTimeoutMs: Long = HttpProxyOracle.DEFAULT_UPSTREAM_TIMEOUT_MS,
    val proxyPorts: List<Int> = AndroidProxyDevice.DEFAULT_PROXY_PORTS,
    val serials: List<String> = listOf(DEFAULT_SERIAL),
    val timingLog: File? = null,
) {
    fun toDriver(adb: Adb = Adb.claim(serials)): AdbAppDriver = AdbAppDriver(
        adb = adb,
        packageName = packageName,
        apk = apk,
        permissions = permissions,
        clearData = clearData,
        grantAllPermissions = grantAllPermissions,
        launchUri = launchUri,
        launchExtras = launchExtras,
        timingLog = timingLog,
        allowExternalActivities = allowExternalActivities,
        screenshots = screenshots,
        screenshotFormat = screenshotFormat,
        useActivityController = useActivityController,
        activityControllerAllowlist = activityControllerAllowlist,
        activityControllerAllowedActions = allowedIntentActions,
        useJvmti = useJvmti,
        minIdleWaitMs = minIdleWaitMs,
        snapshotName = snapshotName,
        saveSnapshot = saveSnapshot,
        useHttpProxy = useHttpProxy,
        mitmRoot = mitmRoot,
        allowedHosts = allowedHosts,
        blockedHosts = blockedHosts,
        httpUpstreamTimeoutMs = httpUpstreamTimeoutMs,
        proxyPorts = proxyPorts,
    )

    companion object {
        const val HTTP_PROXY_ENV = "BOMBADIL_ANDROID_HTTP_PROXY"
        const val MITM_ROOT_ENV = "BOMBADIL_ANDROID_MITM_ROOT"
        const val ALLOWED_HOSTS_ENV = "BOMBADIL_ANDROID_ALLOWED_HOSTS"
        const val BLOCKED_HOSTS_ENV = "BOMBADIL_ANDROID_BLOCKED_HOSTS"
        const val SERIALS_ENV = "BOMBADIL_ANDROID_SERIALS"
        const val ANDROID_SERIAL_ENV = "ANDROID_SERIAL"
        const val TIMINGS_ENV = "BOMBADIL_ANDROID_TIMINGS"
        const val DEFAULT_SERIAL = "emulator-5554"

        fun isTruthyEnv(env: String?): Boolean = me.uzaaft.bombadil.android.isTruthyEnv(env)

        fun parse(args: Array<String>, env: (String) -> String? = System::getenv): AndroidDriverConfig {
            var packageName: String? = null
            var apk: String? = null
            val permissions = mutableListOf<String>()
            var clearData = true
            var grantAllOverride: Boolean? = null
            var launchUri: String? = null
            val launchExtras = mutableListOf<Pair<String, String>>()
            var allowExternal = false
            var screenshots = true
            var screenshotFormat = ScreenshotFormat.JPEG
            var noController = ActivityController.isDisabledByEnv(env(ActivityController.NO_CONTROLLER_ENV))
            var customAllowPackages: MutableList<String>? = null
            var customAllowActions: MutableList<String>? = null
            var noJvmti = JvmtiMonitor.isDisabledByEnv(env(JvmtiMonitor.NO_JVMTI_ENV))
            var minIdleWaitMs = JvmtiMonitor.DEFAULT_MIN_IDLE_WAIT_MS
            var snapshotName = EmulatorSnapshots.snapshotFromEnv(env(EmulatorSnapshots.SNAPSHOT_ENV))
            var saveSnapshot = EmulatorSnapshots.isSaveSnapshotEnv(env(EmulatorSnapshots.SAVE_SNAPSHOT_ENV))
            var useHttpProxy = isTruthyEnv(env(HTTP_PROXY_ENV))
            var mitmRoot = isTruthyEnv(env(MITM_ROOT_ENV))
            var allowedHosts = HttpProxyOracle.parseHosts(env(ALLOWED_HOSTS_ENV))
            var blockedHosts = HttpProxyOracle.parseHosts(env(BLOCKED_HOSTS_ENV))
            var httpUpstreamTimeoutMs = HttpProxyOracle.parseUpstreamTimeoutMs(env(HttpProxyOracle.UPSTREAM_TIMEOUT_ENV))
            var proxyPorts = HttpProxyOracle.parsePorts(env(HttpProxyOracle.PROXY_PORTS_ENV))

            val rest = args.iterator()
            while (rest.hasNext()) {
                when (val arg = rest.next()) {
                    "--package" -> packageName = rest.next()
                    "--apk" -> apk = rest.next()
                    "--grant" -> permissions += rest.next()
                    "--no-clear" -> clearData = false
                    "--grant-all" -> grantAllOverride = true
                    "--no-grant-all" -> grantAllOverride = false
                    "--launch-uri" -> launchUri = rest.next()
                    "--launch-extra" -> {
                        val raw = rest.next()
                        val eq = raw.indexOf('=')
                        require(eq > 0) { "--launch-extra requires key=value, got `$raw`" }
                        launchExtras += raw.substring(0, eq) to raw.substring(eq + 1)
                    }
                    "--allow-external-activities" -> allowExternal = true
                    "--allow-package" -> {
                        val list = customAllowPackages ?: mutableListOf<String>().also { customAllowPackages = it }
                        list += ActivityController.parseCsv(rest.next())
                    }
                    "--allow-intent-action" -> {
                        val list = customAllowActions ?: mutableListOf<String>().also { customAllowActions = it }
                        list += ActivityController.parseCsv(rest.next())
                    }
                    "--no-screenshots" -> screenshots = false
                    "--screenshot-format" -> screenshotFormat = ScreenshotFormat.parse(rest.next())
                    "--no-controller" -> noController = true
                    "--no-jvmti" -> noJvmti = true
                    "--min-idle-ms" -> {
                        val raw = rest.next().trim()
                        val parsed = raw.toLongOrNull()
                        require(parsed != null && parsed >= 0L) { "--min-idle-ms requires a non-negative integer, got `$raw`" }
                        minIdleWaitMs = parsed
                    }
                    "--snapshot" -> snapshotName = rest.next()
                    "--save-snapshot" -> saveSnapshot = true
                    "--http-proxy" -> useHttpProxy = true
                    "--mitm-root" -> { mitmRoot = true; useHttpProxy = true }
                    "--proxy-ports" -> proxyPorts = HttpProxyOracle.parsePorts(rest.next())
                    "--allowed-hosts" -> allowedHosts = HttpProxyOracle.parseHosts(rest.next())
                    "--blocked-hosts" -> blockedHosts = HttpProxyOracle.parseHosts(rest.next())
                    "--http-timeout-ms" -> httpUpstreamTimeoutMs = HttpProxyOracle.parseUpstreamTimeoutMs(rest.next())
                    else -> error("unknown argument `$arg`")
                }
            }

            val serials = (env(SERIALS_ENV)?.takeIf { it.isNotBlank() }
                ?: env(ANDROID_SERIAL_ENV)?.takeIf { it.isNotBlank() }
                ?: DEFAULT_SERIAL)
                .split(',').map(String::trim).filter(String::isNotEmpty)

            return AndroidDriverConfig(
                packageName = packageName ?: error("--package is required"),
                apk = apk,
                permissions = permissions.toList(),
                clearData = clearData,
                grantAllPermissions = grantAllOverride ?: (apk != null),
                launchUri = launchUri,
                launchExtras = launchExtras.toList(),
                allowExternalActivities = allowExternal,
                screenshots = screenshots,
                screenshotFormat = screenshotFormat,
                useActivityController = !allowExternal && !noController,
                activityControllerAllowlist = customAllowPackages?.distinct() ?: ActivityController.DEFAULT_ALLOWLIST,
                allowedIntentActions = customAllowActions?.distinct(),
                useJvmti = !noJvmti,
                minIdleWaitMs = minIdleWaitMs,
                snapshotName = snapshotName,
                saveSnapshot = saveSnapshot,
                useHttpProxy = useHttpProxy,
                mitmRoot = mitmRoot,
                allowedHosts = allowedHosts,
                blockedHosts = blockedHosts,
                httpUpstreamTimeoutMs = httpUpstreamTimeoutMs,
                proxyPorts = proxyPorts,
                serials = serials,
                timingLog = env(TIMINGS_ENV)?.let(::File),
            )
        }
    }
}

fun runAndroidDriverMain(args: Array<String>) = runDriver(AndroidDriverConfig.parse(args).toDriver())
