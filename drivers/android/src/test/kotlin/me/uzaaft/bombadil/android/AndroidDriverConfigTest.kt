package me.uzaaft.bombadil.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidDriverConfigTest {
    @Test
    fun parsesDefaultsAndNewDeepStateCliFlags() {
        val minimal = AndroidDriverConfig.parse(arrayOf("--package", "com.example.app"), env = { null })
        assertEquals("com.example.app", minimal.packageName)
        assertNull(minimal.apk)
        assertTrue(minimal.clearData)
        assertFalse(minimal.grantAllPermissions)
        assertNull(minimal.launchUri)
        assertTrue(minimal.launchExtras.isEmpty())
        assertEquals(ActivityController.DEFAULT_ALLOWLIST, minimal.activityControllerAllowlist)
        assertNull(minimal.allowedIntentActions)
        assertTrue(minimal.useActivityController)
        assertTrue(minimal.useJvmti)
        assertEquals(JvmtiMonitor.DEFAULT_MIN_IDLE_WAIT_MS, minimal.minIdleWaitMs)
        assertEquals(AndroidProxyDevice.DEFAULT_PROXY_PORTS, minimal.proxyPorts)

        // --apk defaults grantAllPermissions to true; --no-grant-all overrides it.
        val withApk = AndroidDriverConfig.parse(arrayOf("--package", "com.example.app", "--apk", "/tmp/a.apk"), env = { null })
        assertTrue(withApk.grantAllPermissions)
        val noGrantWithApk = AndroidDriverConfig.parse(
            arrayOf("--package", "com.example.app", "--apk", "/tmp/a.apk", "--no-grant-all"),
            env = { null },
        )
        assertFalse(noGrantWithApk.grantAllPermissions)

        // All new deep-state CLI flags combined.
        val full = AndroidDriverConfig.parse(
            arrayOf(
                "--package", "com.example.app",
                "--no-clear",
                "--grant", "android.permission.CAMERA",
                "--grant-all",
                "--launch-uri", "myapp://open?foo=1",
                "--launch-extra", "env=staging",
                "--launch-extra", "token=a=b=c",
                "--allow-package", "com.foo.bar,com.baz",
                "--allow-intent-action", "android.intent.action.OPEN_DOCUMENT,android.intent.action.GET_CONTENT",
                "--min-idle-ms", "0",
                "--mitm-root",
                "--proxy-ports", "80,443,8080",
                "--allowed-hosts", "api.example.com",
                "--blocked-hosts", "ads.example.com",
                "--http-timeout-ms", "5000",
                "--snapshot", "clean",
                "--save-snapshot",
                "--screenshot-format", "png",
            ),
            env = { null },
        )
        assertFalse(full.clearData)
        assertTrue(full.grantAllPermissions)
        assertEquals(listOf("android.permission.CAMERA"), full.permissions)
        assertEquals("myapp://open?foo=1", full.launchUri)
        assertEquals(listOf("env" to "staging", "token" to "a=b=c"), full.launchExtras)
        assertEquals(listOf("com.foo.bar", "com.baz"), full.activityControllerAllowlist)
        assertEquals(
            listOf("android.intent.action.OPEN_DOCUMENT", "android.intent.action.GET_CONTENT"),
            full.allowedIntentActions,
        )
        assertEquals(0L, full.minIdleWaitMs)
        assertTrue(full.useHttpProxy)
        assertTrue(full.mitmRoot)
        assertEquals(listOf(80, 443, 8080), full.proxyPorts)
        assertEquals(setOf("api.example.com"), full.allowedHosts)
        assertEquals(setOf("ads.example.com"), full.blockedHosts)
        assertEquals(5000L, full.httpUpstreamTimeoutMs)
        assertEquals("clean", full.snapshotName)
        assertTrue(full.saveSnapshot)
        assertEquals(ScreenshotFormat.PNG, full.screenshotFormat)

        // Explicit empty --allow-package "" clears default package allowlist.
        val emptyAllow = AndroidDriverConfig.parse(
            arrayOf("--package", "com.example.app", "--allow-package", "", "--allow-intent-action", ""),
            env = { null },
        )
        assertEquals(emptyList(), emptyAllow.activityControllerAllowlist)
        assertEquals(emptyList(), emptyAllow.allowedIntentActions)

        // Blank BOMBADIL_ANDROID_SERIALS falls back cleanly to ANDROID_SERIAL or DEFAULT_SERIAL.
        val blankSerials = AndroidDriverConfig.parse(
            arrayOf("--package", "com.example.app"),
            env = { name -> if (name == AndroidDriverConfig.SERIALS_ENV) "   " else null },
        )
        assertEquals(listOf(AndroidDriverConfig.DEFAULT_SERIAL), blankSerials.serials)
    }

    @Test
    fun rejectsMalformedLaunchExtraAndMinIdleMs() {
        assertFailsWith<IllegalArgumentException> {
            AndroidDriverConfig.parse(arrayOf("--package", "com.example.app", "--launch-extra", "noequals"), env = { null })
        }
        assertFailsWith<IllegalArgumentException> {
            AndroidDriverConfig.parse(arrayOf("--package", "com.example.app", "--launch-extra", "=nokey"), env = { null })
        }
        assertFailsWith<IllegalArgumentException> {
            AndroidDriverConfig.parse(arrayOf("--package", "com.example.app", "--min-idle-ms", "-1"), env = { null })
        }
        assertFailsWith<IllegalArgumentException> {
            AndroidDriverConfig.parse(arrayOf("--package", "com.example.app", "--min-idle-ms", "abc"), env = { null })
        }
    }
}
