package me.uzaaft.bombadil.android

/**
 * Tier 2 Android Emulator VM snapshot helper (`adb emu avd snapshot list/save/load`).
 *
 * Restoring a warm VM snapshot resets the entire app + OS state in ~200–500 ms
 * instead of 3–8 s (`am force-stop` + `pm clear` + cold launch).
 *
 * Only activates on emulator serials (`emulator-*`). On physical devices or
 * emulators booted with `-no-snapshot`, all operations degrade cleanly and
 * log a warning so the driver falls back to a normal cold start.
 */
class EmulatorSnapshots(
    private val adb: Adb,
    private val log: (String) -> Unit = { System.err.println("[bombadil-snapshots:${adb.serial}] $it") },
) {
    /** Snapshots are only supported on Android Emulator instances (`emulator-*`). */
    val supported: Boolean get() = adb.serial.startsWith("emulator-")

    /** Returns true if snapshot [name] currently exists on this emulator. */
    fun hasSnapshot(name: String): Boolean {
        if (!supported || name.isBlank()) return false
        val output = runCatching {
            adb.run("emu", "avd", "snapshot", "list", timeoutSeconds = 10)
        }.getOrElse { e ->
            log("WARNING: snapshot list failed: ${e.message}")
            return false
        }
        if (isKoOutput(output)) {
            log("WARNING: snapshot list unavailable: ${output.trim()}")
            return false
        }
        return name in parseSnapshotNames(output)
    }

    /**
     * Loads emulator snapshot [name] and waits for `adb wait-for-device`.
     * Returns elapsed milliseconds on success, or `null` if loading failed.
     */
    fun load(name: String): Long? {
        if (!supported || name.isBlank()) return null
        val started = System.nanoTime()
        val output = runCatching {
            adb.run("emu", "avd", "snapshot", "load", name, timeoutSeconds = 30)
        }.getOrElse { e ->
            log("WARNING: snapshot load '$name' failed: ${e.message}; falling back to cold start")
            return null
        }
        if (isKoOutput(output)) {
            log("WARNING: snapshot load '$name' rejected: ${output.trim()}; falling back to cold start")
            return null
        }
        val ready = runCatching {
            adb.run("wait-for-device", timeoutSeconds = 30)
        }
        if (ready.isFailure) {
            log("WARNING: wait-for-device after snapshot load '$name' failed: ${ready.exceptionOrNull()?.message}")
            return null
        }
        return (System.nanoTime() - started) / 1_000_000L
    }

    /**
     * Saves the emulator's current state as snapshot [name].
     * Returns elapsed milliseconds on success, or `null` if saving failed.
     */
    fun save(name: String): Long? {
        if (!supported || name.isBlank()) return null
        val started = System.nanoTime()
        val output = runCatching {
            adb.run("emu", "avd", "snapshot", "save", name, timeoutSeconds = 60)
        }.getOrElse { e ->
            log("WARNING: snapshot save '$name' failed: ${e.message}")
            return null
        }
        if (isKoOutput(output)) {
            log("WARNING: snapshot save '$name' rejected: ${output.trim()}")
            return null
        }
        return (System.nanoTime() - started) / 1_000_000L
    }

    companion object {
        const val SNAPSHOT_ENV = "BOMBADIL_ANDROID_SNAPSHOT"
        const val SAVE_SNAPSHOT_ENV = "BOMBADIL_ANDROID_SAVE_SNAPSHOT"

        fun snapshotFromEnv(env: String? = System.getenv(SNAPSHOT_ENV)): String? =
            env?.trim()?.takeIf { it.isNotEmpty() }

        fun isSaveSnapshotEnv(env: String? = System.getenv(SAVE_SNAPSHOT_ENV)): Boolean =
            env != null && env.trim().lowercase() in setOf("1", "true", "yes")

        internal fun isKoOutput(output: String): Boolean =
            output.lineSequence().any { it.trimStart().startsWith("KO:") }

        /**
         * Parses `adb emu avd snapshot list` output into snapshot tag names.
         *
         * Example format:
         * ```
         * List of snapshots present on all disks:
         * ID        TAG                 VM SIZE                DATE       VM CLOCK
         * --        default_boot           1.2G 2026-12-10 18:00:00   00:01:23.456
         * OK
         * ```
         */
        fun parseSnapshotNames(output: String): Set<String> {
            val names = LinkedHashSet<String>()
            for (raw in output.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line == "OK") continue
                if (line.startsWith("KO:") || line.startsWith("List of") || line.startsWith("There is no")) continue
                val parts = line.split(Regex("\\s+"))
                if (parts.size < 2) continue
                if (parts[0] == "ID" && parts[1] == "TAG") continue
                names.add(parts[1])
            }
            return names
        }
    }
}
