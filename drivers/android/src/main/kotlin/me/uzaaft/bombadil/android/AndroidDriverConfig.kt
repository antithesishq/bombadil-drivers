package me.uzaaft.bombadil.android

import me.uzaaft.bombadil.runDriver
import java.io.File

/**
 * Parsed CLI and environment configuration for launching an [AdbAppDriver] session.
 *
 * ```
 * bombadil-android --package <package> [--apk <file>] [--agent <apk>] [--grant <permission>]...
 *                  [--allow-external-activities] [--virtual-frame-clock] [--no-screenshots]
 *                  [--screenshot-format jpeg|png] [--no-controller] [--no-gpu-layer]
 *                  [--no-jvmti] [--jvmti-coverage] [--snapshot <name>] [--save-snapshot]
 *                  [--http-proxy] [--mitm-root] [--allowed-hosts <csv>] [--blocked-hosts <csv>]
 *                  [--http-timeout-ms <ms>]
 * ```
 *
 * Device selection picks the first serial in `BOMBADIL_ANDROID_SERIALS` (comma-separated)
 * not claimed by another driver on this host, defaulting to `ANDROID_SERIAL`, then
 * `emulator-5554`. `BOMBADIL_ANDROID_TIMINGS` names a JSONL file to append step timings to.
 */
data class AndroidDriverConfig(
    val packageName: String,
    val apk: String? = null,
    val agentApk: File? = null,
    val permissions: List<String> = emptyList(),
    val allowExternalActivities: Boolean = false,
    val virtualFrameClock: Boolean = false,
    val screenshots: Boolean = true,
    val screenshotFormat: ScreenshotFormat = ScreenshotFormat.JPEG,
    val useActivityController: Boolean = true,
    val useGpuLayer: Boolean = true,
    val useJvmti: Boolean = true,
    val jvmtiCoverage: Boolean = false,
    val snapshotName: String? = null,
    val saveSnapshot: Boolean = false,
    val useHttpProxy: Boolean = false,
    val mitmRoot: Boolean = false,
    val allowedHosts: Set<String> = emptySet(),
    val blockedHosts: Set<String> = emptySet(),
    val httpUpstreamTimeoutMs: Long = HttpProxyOracle.DEFAULT_UPSTREAM_TIMEOUT_MS,
    val serials: List<String> = listOf(DEFAULT_SERIAL),
    val timingLog: File? = null,
) {
    /** Builds an [AdbAppDriver] from this configuration, claiming a device from [serials] by default. */
    fun toDriver(adb: Adb = Adb.claim(serials)): AdbAppDriver = AdbAppDriver(
        adb = adb,
        packageName = packageName,
        apk = apk,
        permissions = permissions,
        timingLog = timingLog,
        agentApk = agentApk,
        allowExternalActivities = allowExternalActivities,
        virtualFrameClock = virtualFrameClock,
        screenshots = screenshots,
        screenshotFormat = screenshotFormat,
        useActivityController = useActivityController,
        useGpuLayer = useGpuLayer,
        useJvmti = useJvmti,
        snapshotName = snapshotName,
        saveSnapshot = saveSnapshot,
        useHttpProxy = useHttpProxy,
        mitmRoot = mitmRoot,
        allowedHosts = allowedHosts,
        blockedHosts = blockedHosts,
        httpUpstreamTimeoutMs = httpUpstreamTimeoutMs,
        jvmtiCoverage = jvmtiCoverage,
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

        fun isTruthyEnv(env: String?): Boolean =
            env != null && env.trim().lowercase() in setOf("1", "true", "yes")

        /** Parses CLI [args] with defaults drawn from [env]. */
        fun parse(
            args: Array<String>,
            env: (String) -> String? = System::getenv,
        ): AndroidDriverConfig {
            var packageName: String? = null
            var apk: String? = null
            var agentApk: File? = null
            val permissions = mutableListOf<String>()
            var allowExternal = false
            var virtualClock = false
            var screenshots = true
            var screenshotFormat = ScreenshotFormat.JPEG
            var noController = ActivityController.isDisabledByEnv(env(ActivityController.NO_CONTROLLER_ENV))
            var noGpuLayer = GpuFrameMonitor.isDisabledByEnv(env(GpuFrameMonitor.NO_GPU_LAYER_ENV))
            var noJvmti = JvmtiMonitor.isDisabledByEnv(env(JvmtiMonitor.NO_JVMTI_ENV))
            var snapshotName = EmulatorSnapshots.snapshotFromEnv(env(EmulatorSnapshots.SNAPSHOT_ENV))
            var saveSnapshot = EmulatorSnapshots.isSaveSnapshotEnv(env(EmulatorSnapshots.SAVE_SNAPSHOT_ENV))
            var useHttpProxy = isTruthyEnv(env(HTTP_PROXY_ENV))
            var mitmRoot = isTruthyEnv(env(MITM_ROOT_ENV))
            var allowedHosts = HttpProxyOracle.parseHosts(env(ALLOWED_HOSTS_ENV))
            var blockedHosts = HttpProxyOracle.parseHosts(env(BLOCKED_HOSTS_ENV))
            var httpUpstreamTimeoutMs = HttpProxyOracle.parseUpstreamTimeoutMs(env(HttpProxyOracle.UPSTREAM_TIMEOUT_ENV))
            var jvmtiCoverage = JvmtiMonitor.isCoverageEnabledByEnv(env(JvmtiMonitor.JVMTI_COVERAGE_ENV))

            val rest = args.iterator()
            while (rest.hasNext()) {
                when (val arg = rest.next()) {
                    "--package" -> packageName = rest.next()
                    "--apk" -> apk = rest.next()
                    "--grant" -> permissions += rest.next()
                    "--agent" -> agentApk = File(rest.next())
                    "--allow-external-activities" -> allowExternal = true
                    "--virtual-frame-clock" -> virtualClock = true
                    "--no-screenshots" -> screenshots = false
                    "--screenshot-format" -> screenshotFormat = ScreenshotFormat.parse(rest.next())
                    "--no-controller" -> noController = true
                    "--no-gpu-layer" -> noGpuLayer = true
                    "--no-jvmti" -> noJvmti = true
                    "--jvmti-coverage" -> jvmtiCoverage = true
                    "--snapshot" -> snapshotName = rest.next()
                    "--save-snapshot" -> saveSnapshot = true
                    "--http-proxy" -> useHttpProxy = true
                    "--mitm-root" -> {
                        mitmRoot = true
                        useHttpProxy = true
                    }
                    "--allowed-hosts" -> allowedHosts = HttpProxyOracle.parseHosts(rest.next())
                    "--blocked-hosts" -> blockedHosts = HttpProxyOracle.parseHosts(rest.next())
                    "--http-timeout-ms" -> httpUpstreamTimeoutMs = HttpProxyOracle.parseUpstreamTimeoutMs(rest.next())
                    else -> error("unknown argument `$arg`")
                }
            }

            val serials = (env(SERIALS_ENV) ?: env(ANDROID_SERIAL_ENV) ?: DEFAULT_SERIAL)
                .split(',').map { it.trim() }.filter { it.isNotEmpty() }

            return AndroidDriverConfig(
                packageName = packageName ?: error("--package is required"),
                apk = apk,
                agentApk = agentApk,
                permissions = permissions.toList(),
                allowExternalActivities = allowExternal,
                virtualFrameClock = virtualClock,
                screenshots = screenshots,
                screenshotFormat = screenshotFormat,
                useActivityController = !allowExternal && !noController,
                useGpuLayer = !noGpuLayer,
                useJvmti = !noJvmti,
                jvmtiCoverage = jvmtiCoverage,
                snapshotName = snapshotName,
                saveSnapshot = saveSnapshot,
                useHttpProxy = useHttpProxy,
                mitmRoot = mitmRoot,
                allowedHosts = allowedHosts,
                blockedHosts = blockedHosts,
                httpUpstreamTimeoutMs = httpUpstreamTimeoutMs,
                serials = serials,
                timingLog = env(TIMINGS_ENV)?.let(::File),
            )
        }
    }
}

/** Runs an [AdbAppDriver] for one Bombadil session using CLI [args] and environment defaults. */
fun runAndroidDriverMain(args: Array<String>) {
    runDriver(AndroidDriverConfig.parse(args).toDriver())
}
