package me.uzaaft.bombadil.android

/** Android Emulator VM snapshot helper (`adb emu avd snapshot list/save/load`). */
class EmulatorSnapshots(
    private val adb: Adb,
    private val log: (String) -> Unit = { System.err.println("[bombadil-snapshots:${adb.serial}] $it") },
) {
    val supported: Boolean get() = adb.serial.startsWith("emulator-")

    fun hasSnapshot(name: String): Boolean {
        if (!supported || name.isBlank()) return false
        val out = runCmd("list", 10, "snapshot list") ?: return false
        return name in parseSnapshotNames(out)
    }

    fun load(name: String): Long? {
        if (!supported || name.isBlank()) return null
        val t0 = System.nanoTime()
        runCmd("load", 30, "snapshot load '$name'", name) ?: return null
        runCatching { adb.run("wait-for-device", timeoutSeconds = 30) }.onFailure {
            log("WARNING: wait-for-device after snapshot load '$name' failed: ${it.message}")
            return null
        }
        return (System.nanoTime() - t0) / 1_000_000L
    }

    fun save(name: String): Long? {
        if (!supported || name.isBlank()) return null
        val t0 = System.nanoTime()
        runCmd("save", 60, "snapshot save '$name'", name) ?: return null
        return (System.nanoTime() - t0) / 1_000_000L
    }

    private fun runCmd(subcmd: String, timeoutSec: Long, label: String, arg: String? = null): String? {
        val args = listOfNotNull("emu", "avd", "snapshot", subcmd, arg).toTypedArray()
        val out = runCatching { adb.run(*args, timeoutSeconds = timeoutSec) }.getOrElse {
            log("WARNING: $label failed: ${it.message}")
            return null
        }
        if (isKoOutput(out)) {
            log("WARNING: $label rejected: ${out.trim()}")
            return null
        }
        return out
    }

    companion object {
        const val SNAPSHOT_ENV = "BOMBADIL_ANDROID_SNAPSHOT"
        const val SAVE_SNAPSHOT_ENV = "BOMBADIL_ANDROID_SAVE_SNAPSHOT"

        fun snapshotFromEnv(env: String? = System.getenv(SNAPSHOT_ENV)): String? = env?.trim()?.takeIf { it.isNotEmpty() }
        fun isSaveSnapshotEnv(env: String? = System.getenv(SAVE_SNAPSHOT_ENV)): Boolean = isTruthyEnv(env)
        internal fun isKoOutput(output: String): Boolean = output.lineSequence().any { it.trimStart().startsWith("KO:") }

        fun parseSnapshotNames(output: String): Set<String> = buildSet {
            for (raw in output.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line == "OK" || line.startsWith("KO:") || line.startsWith("List of") || line.startsWith("There is no")) continue
                val parts = line.split(Regex("\\s+"))
                if (parts.size >= 2 && !(parts[0] == "ID" && parts[1] == "TAG")) add(parts[1])
            }
        }
    }
}
