package me.uzaaft.bombadil.android

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmulatorSnapshotsTest {
    @Test
    fun parsesSnapshotListOutputAndEnvHelpers() {
        val sample = """
            List of snapshots present on all disks:
            ID        TAG                 VM SIZE                DATE       VM CLOCK
            --        default_boot           1.2G 2026-12-10 18:00:00   00:01:23.456
            1         bombadil_warm          1.3G 2026-12-10 18:05:12   00:02:01.789
            OK
        """.trimIndent()
        assertEquals(setOf("default_boot", "bombadil_warm"), EmulatorSnapshots.parseSnapshotNames(sample))
        assertEquals(emptySet(), EmulatorSnapshots.parseSnapshotNames("There is no snapshot available.\nOK\n"))
        assertEquals(emptySet(), EmulatorSnapshots.parseSnapshotNames("KO: Snapshots are disabled\n"))

        assertNull(EmulatorSnapshots.snapshotFromEnv(null))
        assertNull(EmulatorSnapshots.snapshotFromEnv("   "))
        assertEquals("clean", EmulatorSnapshots.snapshotFromEnv(" clean "))
        assertFalse(EmulatorSnapshots.isSaveSnapshotEnv(null))
        assertFalse(EmulatorSnapshots.isSaveSnapshotEnv("0"))
        assertTrue(EmulatorSnapshots.isSaveSnapshotEnv("1"))
        assertTrue(EmulatorSnapshots.isSaveSnapshotEnv("true"))
    }

    @Test
    fun disablesCleanlyOnNonEmulatorSerial() {
        val dir = Files.createTempDirectory("bombadil-snap-phys").toFile()
        try {
            val commands = File(dir, "commands")
            val adbStub = File(dir, "adb").apply {
                writeText("#!/bin/sh\necho \"\$*\" >> '${commands.path}'\nexit 0\n")
                setExecutable(true)
            }
            val snapshots = EmulatorSnapshots(Adb("R58M123456A", adbStub.absolutePath))
            assertFalse(snapshots.supported)
            assertFalse(snapshots.hasSnapshot("clean"))
            assertNull(snapshots.load("clean"))
            assertNull(snapshots.save("clean"))
            assertFalse(commands.exists(), "physical device should not run any adb emu commands")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun savesListsLoadsAndDegradesGracefullyOnKo() {
        val dir = Files.createTempDirectory("bombadil-snap-emu").toFile()
        try {
            val commands = File(dir, "commands")
            val stateFile = File(dir, "state").apply { writeText("empty") }
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |printf '%s\n' "${'$'}*" >> '${commands.path}'
                    |STATE=${'$'}(cat '${stateFile.path}')
                    |case "${'$'}*" in
                    |  *"emu avd snapshot list"*)
                    |    if [ "${'$'}STATE" = "saved" ]; then
                    |      echo "List of snapshots present on all disks:"
                    |      echo "ID        TAG                 VM SIZE"
                    |      echo "--        warm                1.2G"
                    |      echo "OK"
                    |    elif [ "${'$'}STATE" = "ko" ]; then
                    |      echo "KO: Snapshots are disabled"
                    |    else
                    |      echo "There is no snapshot available."
                    |      echo "OK"
                    |    fi
                    |    ;;
                    |  *"emu avd snapshot save warm"*)
                    |    if [ "${'$'}STATE" = "ko" ]; then
                    |      echo "KO: Snapshots are disabled"
                    |    else
                    |      echo saved > '${stateFile.path}'
                    |      echo "OK"
                    |    fi
                    |    ;;
                    |  *"emu avd snapshot load warm"*)
                    |    if [ "${'$'}STATE" = "ko" ]; then
                    |      echo "KO: Snapshot 'warm' does not exist"
                    |    else
                    |      echo "OK"
                    |    fi
                    |    ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            val logs = mutableListOf<String>()
            val snapshots = EmulatorSnapshots(Adb("emulator-5554", adbStub.absolutePath), log = { logs.add(it) })
            assertTrue(snapshots.supported)
            assertFalse(snapshots.hasSnapshot("warm"))

            val saveMs = snapshots.save("warm")
            assertNotNull(saveMs)
            assertTrue(saveMs >= 0L)
            assertTrue(snapshots.hasSnapshot("warm"))

            val loadMs = snapshots.load("warm")
            assertNotNull(loadMs)
            assertTrue(loadMs >= 0L)
            assertTrue(commands.readLines().any { "wait-for-device" in it })

            // Simulate emulator booted with -no-snapshot (KO output).
            stateFile.writeText("ko")
            assertFalse(snapshots.hasSnapshot("warm"))
            assertNull(snapshots.save("warm"))
            assertNull(snapshots.load("warm"))
            assertTrue(logs.any { "WARNING:" in it && "KO:" in it })
        } finally {
            dir.deleteRecursively()
        }
    }
}
