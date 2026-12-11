package me.uzaaft.bombadil.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidDeepStateTest {
    @Test
    fun selectRejectsEmptySelectorAndPrioritizesFocusedNonOccludedWindowWithImeClipping() {
        val multiWindowState = Json.parseToJsonElement(
            """
            {
              "package": "app",
              "windows": [
                {
                  "type": "application",
                  "package": "app",
                  "title": "Background",
                  "active": false,
                  "focused": false,
                  "occluded": true,
                  "bounds": [0, 0, 1080, 2400],
                  "nodes": [
                    {"id": "bg_btn", "text": "Submit", "clickable": true, "bounds": [10, 10, 200, 100], "children": []},
                    {"id": "bg_scroll", "scrollable": true, "bounds": [0, 0, 1080, 2400], "children": []}
                  ]
                },
                {
                  "type": "application",
                  "package": "app",
                  "title": "ModalDialog",
                  "active": true,
                  "focused": true,
                  "bounds": [80, 400, 1000, 2200],
                  "nodes": [
                    {"id": "fg_btn", "text": "Submit", "clickable": true, "bounds": [100, 1000, 900, 2000], "children": []},
                    {"id": "fg_scroll", "scrollable": true, "bounds": [80, 500, 1000, 2100], "children": []},
                    {"id": "under_ime", "text": "Hidden", "clickable": true, "bounds": [100, 1600, 900, 2000], "children": []}
                  ]
                },
                {
                  "type": "inputMethod",
                  "package": "com.ime",
                  "title": "IME",
                  "active": false,
                  "focused": false,
                  "bounds": [0, 1500, 1080, 2400],
                  "nodes": []
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject

        val helperRequests = CopyOnWriteArrayList<JsonObject>()
        HelperFixture(multiWindowState, onRequest = { helperRequests += it }).use { fx ->
            val driver = fx.driver()
            try {
                driver.start()

                // Empty selector MUST return null (never match root vacuously).
                assertNull(driver.select(JsonObject(emptyMap())))
                assertNull(driver.select(Json.parseToJsonElement("""{"index":0}""").jsonObject))
                val emptyTap = driver.apply(Json.parseToJsonElement("""{"Tap":{}}"""))
                assertEquals("action target not found", emptyTap.notApplied)
                assertTrue(helperRequests.none { it["cmd"] == JsonPrimitive("click") || it["cmd"] == JsonPrimitive("tap") })

                // select() and largestScrollable() MUST pick the focused non-occluded window.
                assertEquals("fg_btn", driver.select(Json.parseToJsonElement("""{"text":"Submit"}""").jsonObject)?.id)
                assertEquals("fg_scroll", driver.largestScrollable()?.id)

                // Visible viewport subtracts IME (bottom = 1500 instead of 2400).
                assertEquals(listOf(0, 0, 1080, 1500), driver.visibleViewport())
                val swipeVp = driver.visibleSwipeViewport()
                assertTrue(swipeVp[0] >= 48 && swipeVp[2] <= 1080 - 48, "horizontal edge-back margin missing: $swipeVp")
                assertEquals(1500, swipeVp[3])

                // nodeCenter() clips [100, 1000, 900, 2000] to IME top 1500 -> center y = 1250; fully occluded node returns null.
                assertEquals(500 to 1250, driver.nodeCenter("fg_btn"))
                assertNull(driver.nodeCenter("under_ime"))

                // Horizontal scroll swipe honors 65% default span, edge margins, holdMs=0, and IME top clipping.
                helperRequests.clear()
                driver.apply(Json.parseToJsonElement("""{"Scroll":{"direction":"right","durationMs":220}}"""))
                val swipe = helperRequests.first { it["cmd"] == JsonPrimitive("swipe") }
                assertEquals(JsonPrimitive(220), swipe["durationMs"])
                assertEquals(JsonPrimitive(0), swipe["holdMs"])
                val x1 = swipe["x1"]!!.jsonPrimitive.int
                val x2 = swipe["x2"]!!.jsonPrimitive.int
                val y1 = swipe["y1"]!!.jsonPrimitive.int
                assertTrue(x1 <= 1080 - 48, "swipe must start inside right edge margin: $x1")
                assertTrue(x1 - x2 >= 500, "horizontal scroll should use ~65% span: x1=$x1 x2=$x2")
                assertTrue(y1 < 1500, "swipe y must stay above IME: $y1")
            } finally {
                driver.stop()
            }
        }
    }

    @Test
    fun supportsDeepStateActionsReplaceClearKeyImeActionSetProgressLaunchAndDeepLink() {
        val state = Json.parseToJsonElement(
            """
            {
              "package": "app",
              "windows": [
                {
                  "type": "application",
                  "package": "app",
                  "title": "Main",
                  "active": true,
                  "focused": true,
                  "bounds": [0, 0, 1080, 2400],
                  "nodes": [
                    {"id": "edit1", "text": "", "editable": true, "focused": true, "bounds": [40, 100, 1000, 200], "children": []},
                    {"id": "slider1", "class": "SeekBar", "range": {"min": 0.0, "max": 100.0, "current": 25.0}, "bounds": [40, 300, 1000, 380], "children": []}
                  ]
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject

        val helperRequests = CopyOnWriteArrayList<JsonObject>()
        HelperFixture(state, onRequest = { helperRequests += it }).use { fx ->
            val driver = fx.driver()
            try {
                driver.start()

                // TypeText defaults replace=true; explicit replace=false is forwarded; missing text throws.
                helperRequests.clear()
                driver.apply(Json.parseToJsonElement("""{"TypeText":{"text":"hello","into":{"node":"edit1"}}}"""))
                val t1 = helperRequests.first { it["cmd"] == JsonPrimitive("setText") }
                assertEquals(JsonPrimitive("edit1"), t1["node"])
                assertEquals(JsonPrimitive("hello"), t1["text"])
                assertEquals(JsonPrimitive(true), t1["replace"])

                helperRequests.clear()
                driver.apply(Json.parseToJsonElement("""{"TypeText":{"text":" world","replace":false}}"""))
                val t2 = helperRequests.first { it["cmd"] == JsonPrimitive("setText") }
                assertEquals(JsonPrimitive(" world"), t2["text"])
                assertEquals(JsonPrimitive(false), t2["replace"])
                assertNull(t2["node"])

                assertFailsWith<IllegalArgumentException> {
                    driver.apply(Json.parseToJsonElement("""{"TypeText":{"into":{"node":"edit1"}}}"""))
                }

                // ClearText sends setText("", replace=true).
                helperRequests.clear()
                driver.apply(JsonPrimitive("ClearText"))
                val clearBare = helperRequests.first { it["cmd"] == JsonPrimitive("setText") }
                assertEquals(JsonPrimitive(""), clearBare["text"])
                assertEquals(JsonPrimitive(true), clearBare["replace"])
                assertNull(clearBare["node"])

                helperRequests.clear()
                driver.apply(Json.parseToJsonElement("""{"ClearText":{"into":{"node":"edit1"}}}"""))
                val clearNode = helperRequests.first { it["cmd"] == JsonPrimitive("setText") }
                assertEquals(JsonPrimitive("edit1"), clearNode["node"])
                assertEquals(JsonPrimitive(""), clearNode["text"])
                assertEquals(JsonPrimitive(true), clearNode["replace"])

                // Key with code + metaState; missing code throws.
                helperRequests.clear()
                driver.apply(Json.parseToJsonElement("""{"Key":{"code":29,"metaState":4096}}"""))
                val keyReq = helperRequests.first { it["cmd"] == JsonPrimitive("key") }
                assertEquals(JsonPrimitive(29), keyReq["code"])
                assertEquals(JsonPrimitive(4096), keyReq["metaState"])
                assertFailsWith<IllegalArgumentException> {
                    driver.apply(Json.parseToJsonElement("""{"Key":{}}"""))
                }

                // ImeAction (bare & targeted & missing selector).
                helperRequests.clear()
                driver.apply(JsonPrimitive("ImeAction"))
                val imeBare = helperRequests.first { it["cmd"] == JsonPrimitive("enter") }
                assertNull(imeBare["node"])

                helperRequests.clear()
                driver.apply(Json.parseToJsonElement("""{"ImeAction":{"into":{"node":"edit1"}}}"""))
                val imeNode = helperRequests.first { it["cmd"] == JsonPrimitive("enter") }
                assertEquals(JsonPrimitive("edit1"), imeNode["node"])

                helperRequests.clear()
                val imeMissing = driver.apply(Json.parseToJsonElement("""{"ImeAction":{"into":{"text":"Nope"}}}"""))
                assertEquals("action target not found", imeMissing.notApplied)
                assertTrue(helperRequests.none { it["cmd"] == JsonPrimitive("enter") })

                // SetProgress & coordinate LongPress.
                helperRequests.clear()
                driver.apply(Json.parseToJsonElement("""{"SetProgress":{"node":"slider1","value":75.5}}"""))
                val progReq = helperRequests.first { it["cmd"] == JsonPrimitive("setProgress") }
                assertEquals(JsonPrimitive("slider1"), progReq["node"])
                assertEquals(JsonPrimitive(75.5), progReq["value"])
                assertFailsWith<IllegalArgumentException> {
                    driver.apply(Json.parseToJsonElement("""{"SetProgress":{"node":"slider1"}}"""))
                }

                helperRequests.clear()
                driver.apply(Json.parseToJsonElement("""{"LongPress":{"x":120,"y":340}}"""))
                val lpReq = helperRequests.first { it["cmd"] == JsonPrimitive("tap") }
                assertEquals(JsonPrimitive(120), lpReq["x"])
                assertEquals(JsonPrimitive(340), lpReq["y"])
                assertEquals(JsonPrimitive(true), lpReq["longPress"])

                // LaunchApp & OpenDeepLink.
                fx.commands.writeText("")
                driver.apply(JsonPrimitive("LaunchApp"))
                assertTrue(fx.commands.readText().contains("am start -W -n app/Main"))

                fx.commands.writeText("")
                driver.apply(Json.parseToJsonElement("""{"OpenDeepLink":{"uri":"myapp://topics/compose"}}"""))
                assertTrue(fx.commands.readText().contains("am start -W -a android.intent.action.VIEW -d 'myapp://topics/compose' -p 'app'"))

                fx.commands.writeText("")
                driver.apply(Json.parseToJsonElement("""{"OpenDeepLink":{"uri":"https://example.com","external":true}}"""))
                val extCmd = fx.commands.readText()
                assertTrue(extCmd.contains("am start -W -a android.intent.action.VIEW -d 'https://example.com'"))
                assertFalse(extCmd.contains("-p 'app'"))

                assertFailsWith<IllegalArgumentException> {
                    driver.apply(Json.parseToJsonElement("""{"OpenDeepLink":{"uri":"   "}}"""))
                }
            } finally {
                driver.stop()
            }
        }
    }

    @Test
    fun jvmtiFallbacksNeverBlindTapUnfocusedOrSendStaleInProcessIdsToHelper() {
        val dir = Files.createTempDirectory("bombadil-jvmti-fallback-test").toFile()
        val helperRequests = CopyOnWriteArrayList<JsonObject>()
        val inProcessState = Json.parseToJsonElement(
            """
            {
              "package": "app",
              "activity": "MainInProc",
              "windows": [
                {
                  "type": "application",
                  "package": "app",
                  "title": "Main",
                  "active": true,
                  "focused": true,
                  "bounds": [0, 0, 1080, 2400],
                  "nodes": [
                    {"id": "ip_btn", "text": "Hold", "clickable": true, "longClickable": true, "bounds": [100, 200, 300, 400], "children": []},
                    {"id": "ip_edit", "text": "", "editable": true, "focused": true, "bounds": [40, 500, 1000, 600], "children": []}
                  ]
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val helperState = Json.parseToJsonElement(
            """
            {
              "package": "app",
              "activity": "MainHelper",
              "windows": [
                {
                  "type": "application",
                  "package": "app",
                  "title": "Main",
                  "active": true,
                  "focused": true,
                  "bounds": [0, 0, 1080, 2400],
                  "nodes": [
                    {"id": "h_btn", "text": "Hold", "clickable": true, "bounds": [100, 200, 300, 400], "children": []}
                  ]
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val helper = MockSocketServer(helper = true, onRequest = { helperRequests += it })
        val jvmtiRequests = CopyOnWriteArrayList<JsonObject>()
        val jvmtiServer = ServerSocket(0)
        val jvmtiReply = AtomicReference<(JsonObject) -> String?> { req ->
            when (req["cmd"]?.jsonPrimitive?.content) {
                "tree" -> """{"ok":true,"inProcess":true,"buildMs":1,"resumed":true,"hasExternalSurface":false,"state":$inProcessState}"""
                "drain_exceptions" -> """{"ok":true,"exceptions":[]}"""
                else -> """{"ok":true,"done":true,"inProcess":true,"settled":true,"signal":"frame","waitMs":2,"frames":1,"renderFenceMs":0,"buildMs":1,"resumed":true,"hasExternalSurface":false,"state":$inProcessState,"exceptions":[]}"""
            }
        }
        val jvmtiThread = thread(isDaemon = true) {
            runCatching {
                while (!jvmtiServer.isClosed) {
                    jvmtiServer.accept().use { sock ->
                        val input = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                        val output = sock.getOutputStream().bufferedWriter(Charsets.UTF_8)
                        while (true) {
                            val line = input.readLine() ?: break
                            val req = Json.parseToJsonElement(line).jsonObject
                            val cmd = req["cmd"]?.jsonPrimitive?.content
                            val resp = if (cmd == "ping") {
                                """{"ok":true,"pid":8080,"api":35,"resumed":true,"exceptions":0}"""
                            } else {
                                jvmtiRequests += req
                                jvmtiReply.get()(req) ?: break
                            }
                            output.write(resp + "\n")
                            output.flush()
                        }
                    }
                }
            }
        }
        try {
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |case "${'$'}*" in
                    |  *"forward --list"*)
                    |    echo "test tcp:${helper.port} localabstract:bombadil-helper"
                    |    echo "test tcp:${jvmtiServer.localPort} localabstract:bombadil-jvmti-8080"
                    |    ;;
                    |  *"forward tcp:0"*) exit 1 ;;
                    |  *"getprop sys.boot_completed"*) echo 1 ;;
                    |  *"getprop ro.build.version.sdk"*) echo 35 ;;
                    |  *"getprop ro.product.cpu.abi"*) echo x86_64 ;;
                    |  *"pm clear app"*) echo Success ;;
                    |  *"resolve-activity"*) echo app/Main ;;
                    |  *"run-as app echo debuggable"*) echo debuggable ;;
                    |  *"pidof app"*) echo 8080 ;;
                    |  *"sha256sum"*) exit 1 ;;
                    |  *"push "*) exit 0 ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            helper.reply = { cmd ->
                when (cmd) {
                    "settle" -> """{"ok":true,"stable":true,"state":$helperState}"""
                    "tree" -> """{"ok":true,"buildMs":1,"state":$helperState}"""
                    "next" -> """{"ok":true,"signal":"frame","state":$helperState}"""
                    else -> """{"ok":true,"done":true,"via":"input"}"""
                }
            }
            val driver = AdbAppDriver(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "app",
                screenshots = false,
                useActivityController = false,
                useOsOracle = false,
                useJvmti = true,
                jvmtiSoProvider = { "so".toByteArray() },
                jvmtiDexProvider = { "dex".toByteArray() },
            )
            try {
                driver.start() // primes InProcessTree -> lastTreeWasInProcess = true

                // 1. LongPress fallbackTap MUST call Helper tap with longPress=true (never short tap!).
                helperRequests.clear()
                jvmtiRequests.clear()
                jvmtiReply.set { req ->
                    when (req["cmd"]?.jsonPrimitive?.content) {
                        "act" -> """{"ok":true,"done":false,"fallbackTap":true,"reason":"needs_long_tap","exceptions":[]}"""
                        "idle" -> """{"ok":true,"settled":true,"signal":"frame","waitMs":2,"frames":1,"renderFenceMs":0,"buildMs":1,"resumed":true,"inProcess":true,"state":$inProcessState,"exceptions":[]}"""
                        else -> """{"ok":true,"exceptions":[]}"""
                    }
                }
                driver.apply(Json.parseToJsonElement("""{"LongPress":{"node":"ip_btn"}}"""))
                assertEquals(1, helperRequests.size)
                assertEquals(JsonPrimitive("tap"), helperRequests[0]["cmd"])
                assertEquals(JsonPrimitive(200), helperRequests[0]["x"])
                assertEquals(JsonPrimitive(300), helperRequests[0]["y"])
                assertEquals(JsonPrimitive(true), helperRequests[0]["longPress"])

                // 2. TypeText(into) fallback from InProcessTree taps nodeCenter then calls setText WITHOUT stale node ID.
                helperRequests.clear()
                jvmtiReply.set { req ->
                    when (req["cmd"]?.jsonPrimitive?.content) {
                        "act" -> """{"ok":true,"done":false,"fallback":true,"reason":"set_text_failed","exceptions":[]}"""
                        "idle" -> """{"ok":true,"settled":true,"signal":"frame","waitMs":2,"frames":1,"renderFenceMs":0,"buildMs":1,"resumed":true,"inProcess":true,"state":$inProcessState,"exceptions":[]}"""
                        else -> """{"ok":true,"exceptions":[]}"""
                    }
                }
                driver.apply(Json.parseToJsonElement("""{"TypeText":{"text":"abc","into":{"node":"ip_edit"},"replace":true}}"""))
                assertEquals(2, helperRequests.size, "expected focus tap + focused setText: $helperRequests")
                assertEquals(JsonPrimitive("tap"), helperRequests[0]["cmd"])
                assertEquals(JsonPrimitive(520), helperRequests[0]["x"])
                assertEquals(JsonPrimitive(550), helperRequests[0]["y"])
                assertEquals(JsonPrimitive("setText"), helperRequests[1]["cmd"])
                assertNull(helperRequests[1]["node"], "must not pass stale InProcessTree node ID to Helper setText")
                assertEquals(JsonPrimitive("abc"), helperRequests[1]["text"])
                assertEquals(JsonPrimitive(true), helperRequests[1]["replace"])

                // 3. Bare ImeAction on lastTreeWasInProcess resolves focused editable node ("ip_edit") cleanly in 1 RTT.
                helperRequests.clear()
                jvmtiRequests.clear()
                jvmtiReply.set { req ->
                    assertEquals("act", req["cmd"]?.jsonPrimitive?.content)
                    assertEquals("enter", req["action"]?.jsonPrimitive?.content)
                    assertEquals("ip_edit", req["node"]?.jsonPrimitive?.content)
                    """{"ok":true,"done":true,"inProcess":true,"settled":true,"signal":"frame","waitMs":1,"frames":1,"renderFenceMs":0,"buildMs":1,"resumed":true,"state":$inProcessState,"exceptions":[]}"""
                }
                val imeOk = driver.apply(JsonPrimitive("ImeAction"))
                assertNull(imeOk.notApplied)
                assertTrue(helperRequests.isEmpty())

                // 4. ImeAction with nonexistent selector on lastTreeWasInProcess MUST return notApplied (never blind enter!).
                helperRequests.clear()
                jvmtiReply.set { """{"ok":true,"exceptions":[]}""" }
                val imeMiss = driver.apply(Json.parseToJsonElement("""{"ImeAction":{"into":{"text":"DoesNotExist"}}}"""))
                assertEquals("action target not found", imeMiss.notApplied)
                assertTrue(helperRequests.none { it["cmd"] == JsonPrimitive("enter") })

                // Re-prime lastTreeWasInProcess = true via idle+tree.
                jvmtiReply.set { req ->
                    when (req["cmd"]?.jsonPrimitive?.content) {
                        "idle" -> """{"ok":true,"settled":true,"signal":"frame","waitMs":1,"frames":1,"renderFenceMs":0,"buildMs":1,"resumed":true,"inProcess":true,"state":$inProcessState,"exceptions":[]}"""
                        else -> """{"ok":true,"exceptions":[]}"""
                    }
                }
                driver.apply(JsonPrimitive("Back"))

                // 5. `unfocused` MUST NOT blind-tap; refreshes Helper tree, returns notApplied, AND drains uncaught exceptions!
                helperRequests.clear()
                jvmtiRequests.clear()
                jvmtiReply.set { req ->
                    when (req["cmd"]?.jsonPrimitive?.content) {
                        "act" -> """{"ok":true,"done":false,"fallback":true,"reason":"unfocused"}""" // omits exceptions -> host must call drain_exceptions!
                        "drain_exceptions" -> """{"ok":true,"exceptions":[{"type":"java.lang.IllegalStateException","message":"crashed","frame":"A.kt:1","uncaught":true}]}"""
                        else -> """{"ok":true}"""
                    }
                }
                val unfocusedRes = driver.apply(Json.parseToJsonElement("""{"Tap":{"node":"ip_btn"}}"""))
                assertEquals("unfocused", unfocusedRes.notApplied)
                assertEquals(listOf(JsonPrimitive("tree")), helperRequests.map { it["cmd"] }, "unfocused must NEVER blind-tap")
                assertEquals(1, unfocusedRes.state.jsonObject.getValue("exceptions").jsonArray.size)
                assertTrue(jvmtiRequests.any { it["cmd"] == JsonPrimitive("drain_exceptions") })

                // Re-prime lastTreeWasInProcess = true.
                jvmtiReply.set {
                    """{"ok":true,"settled":true,"signal":"frame","waitMs":1,"frames":1,"renderFenceMs":0,"buildMs":1,"resumed":true,"inProcess":true,"state":$inProcessState,"exceptions":[]}"""
                }
                driver.apply(JsonPrimitive("Back"))

                // 6. JVMTI inProcess=false && resumed=false routes through unarmed Helper `settle` (not raw tree or unarmed next).
                helperRequests.clear()
                jvmtiReply.set {
                    """{"ok":true,"done":true,"inProcess":false,"settled":true,"signal":"idle","waitMs":35,"frames":0,"renderFenceMs":0,"buildMs":0,"resumed":false,"exceptions":[]}"""
                }
                val bgRes = driver.apply(Json.parseToJsonElement("""{"Tap":{"node":"ip_btn"}}"""))
                assertTrue(bgRes.settled)
                assertEquals(listOf(JsonPrimitive("settle")), helperRequests.map { it["cmd"] })

                // Re-prime lastTreeWasInProcess = true, then drop JVMTI socket during Tap -> must coordinate-tap, NEVER send ip_btn to Helper click!
                jvmtiReply.set {
                    """{"ok":true,"settled":true,"signal":"frame","waitMs":1,"frames":1,"renderFenceMs":0,"buildMs":1,"resumed":true,"inProcess":true,"state":$inProcessState,"exceptions":[]}"""
                }
                driver.apply(JsonPrimitive("Back"))

                helperRequests.clear()
                jvmtiReply.set { null } // disconnect!
                driver.apply(Json.parseToJsonElement("""{"Tap":{"node":"ip_btn"}}"""))
                assertTrue(helperRequests.none { it["cmd"] == JsonPrimitive("click") }, "must never send stale in-process node ID to Helper click")
                val fallbackTap = helperRequests.first { it["cmd"] == JsonPrimitive("tap") }
                assertEquals(JsonPrimitive(200), fallbackTap["x"])
                assertEquals(JsonPrimitive(300), fallbackTap["y"])
            } finally {
                driver.stop()
            }
        } finally {
            runCatching { jvmtiServer.close() }
            jvmtiThread.join(1_000)
            helper.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun parsesRequestedPermissionsAndHonorsNoClearGrantAllLaunchUriAndExtras() {
        val dumpsys = """
            Packages:
              Package [com.example.app] (abc):
                requested permissions:
                  android.permission.INTERNET
                  android.permission.POST_NOTIFICATIONS
                  android.permission.CAMERA
                  bad;injection
                install permissions:
                  android.permission.INTERNET: granted=true
                User 0: ceDataInode=123
                  runtime permissions:
                    android.permission.POST_NOTIFICATIONS: granted=false, flags=[ USER_SENSITIVE_WHEN_GRANTED ]
        """.trimIndent()
        val parsed = AdbAppDriver.parseRequestedPermissions(dumpsys)
        assertEquals(listOf("android.permission.POST_NOTIFICATIONS", "android.permission.CAMERA"), parsed)

        val state = Json.parseToJsonElement("""{"package":"app","windows":[]}""").jsonObject
        HelperFixture(state, dumpsysPackage = dumpsys).use { fx ->
            val driver = AdbAppDriver(
                adb = Adb("test", fx.adbPath),
                packageName = "app",
                clearData = false,
                grantAllPermissions = true,
                permissions = listOf("android.permission.CAMERA"),
                launchUri = "myapp://deep?x=1",
                launchExtras = listOf("env" to "test"),
                screenshots = false,
                useActivityController = false,
                useOsOracle = false,
                useJvmti = false,
            )
            try {
                driver.start()
                val cmds = fx.commands.readText()
                assertFalse("pm clear app" in cmds, "--no-clear must skip pm clear")
                assertTrue("pm grant app android.permission.CAMERA" in cmds)
                assertTrue("pm grant app android.permission.POST_NOTIFICATIONS" in cmds)
                assertFalse("android.permission.INTERNET" in cmds, "already-granted install permission should not be re-granted")
                assertFalse("bad;injection" in cmds, "invalid permission name must be filtered out")
                assertTrue("am start -W -a android.intent.action.VIEW -d 'myapp://deep?x=1' -p 'app' --es 'env' 'test'" in cmds, "unexpected launch cmd: $cmds")
            } finally {
                driver.stop()
            }
        }
    }

    @Test
    fun snapshotSaveClosesProxyAndControllerAndRestoreCleansStaleStateAndRetriesNullPackage() {
        val dir = Files.createTempDirectory("bombadil-snap-clean-test").toFile()
        val helper = MockSocketServer(helper = true)
        val commands = File(dir, "commands")
        val snapState = File(dir, "snap").apply { writeText("absent") }
        val appState = Json.parseToJsonElement("""{"package":"app","windows":[]}""").jsonObject
        val nullPkgState = Json.parseToJsonElement("""{"package":null,"windows":[]}""").jsonObject
        val treeAttempt = AtomicInteger(0)
        try {
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |printf '%s\n' "${'$'}*" >> '${commands.path}'
                    |SNAP=${'$'}(cat '${snapState.path}')
                    |case "${'$'}*" in
                    |  *"forward --list"*) echo "emulator-5562 tcp:${helper.port} localabstract:bombadil-helper" ;;
                    |  *"getprop sys.boot_completed"*) echo 1 ;;
                    |  *"getprop ro.build.version.sdk"*) echo 35 ;;
                    |  *"pm clear app"*) echo Success ;;
                    |  *"resolve-activity"*) echo app/Main ;;
                    |  *"sha256sum"*) exit 1 ;;
                    |  *"push "*) exit 0 ;;
                    |  *"app_process"*)
                    |    echo '{"type":"ready","api":35,"pid":4444}'
                    |    while IFS= read -r line; do
                    |      case "${'$'}line" in
                    |        *'"cmd":"stop"'*) exit 0 ;;
                    |      esac
                    |    done
                    |    exit 0
                    |    ;;
                    |  *"emu avd snapshot list"*)
                    |    if [ "${'$'}SNAP" = "saved" ]; then
                    |      echo "ID TAG VM SIZE"
                    |      echo "-- clean_snap 1.0G"
                    |      echo "OK"
                    |    else
                    |      echo "There is no snapshot available."
                    |      echo "OK"
                    |    fi
                    |    ;;
                    |  *"emu avd snapshot save clean_snap"*)
                    |    echo saved > '${snapState.path}'
                    |    echo "OK"
                    |    ;;
                    |  *"emu avd snapshot load clean_snap"*) echo "OK" ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            helper.reply = { cmd ->
                when (cmd) {
                    "settle" -> """{"ok":true,"stable":true,"state":$appState}"""
                    "tree" -> if (treeAttempt.incrementAndGet() <= 2) {
                        """{"ok":true,"buildMs":1,"state":$nullPkgState}"""
                    } else {
                        """{"ok":true,"buildMs":1,"state":$appState}"""
                    }
                    else -> """{"ok":true,"done":true,"via":"action"}"""
                }
            }
            val driver = AdbAppDriver(
                adb = Adb("emulator-5562", adbStub.absolutePath),
                packageName = "app",
                screenshots = false,
                useActivityController = true,
                controllerDexProvider = { "dex".toByteArray() },
                useOsOracle = false,
                useJvmti = false,
                snapshotName = "clean_snap",
                useHttpProxy = true,
            )
            try {
                // First start: proxy is torn down BEFORE snapshot save and restarted AFTER.
                driver.start()
                val saveCmds = commands.readLines()
                val delProxyBeforeSave = saveCmds.indexOfFirst { "settings delete global http_proxy" in it }
                val saveIdx = saveCmds.indexOfFirst { "emu avd snapshot save clean_snap" in it }
                val restartProxyAfterSave = saveCmds.indexOfLast { "settings put global http_proxy" in it }
                assertTrue(delProxyBeforeSave in 0 until saveIdx, "httpProxy must close before snapshot save: $saveCmds")
                assertTrue(restartProxyAfterSave > saveIdx, "httpProxy must restart after snapshot save: $saveCmds")

                // Second start: snapshot restore kills stale ControllerMain, flushes BOMBADIL_MITM/http_proxy,
                // and retries null-package tree until app package appears.
                commands.writeText("")
                val restored = driver.start()
                assertTrue(restored.settled)
                assertEquals(JsonPrimitive("app"), restored.state.jsonObject["package"])
                assertTrue(treeAttempt.get() >= 3, "expected null-package retry loop on restore")
                val restoreCmds = commands.readLines()
                val loadIdx = restoreCmds.indexOfFirst { "emu avd snapshot load clean_snap" in it }
                val pkillIdx = restoreCmds.indexOfFirst { "pkill -f '[m]e.uzaaft.bombadil.controller.ControllerMain'" in it }
                val flushIdx = restoreCmds.indexOfFirst { "BOMBADIL_MITM" in it }
                val startControllerIdx = restoreCmds.indexOfLast { "app_process" in it }
                assertTrue(pkillIdx > loadIdx && pkillIdx < startControllerIdx, "must kill stale ControllerMain before restarting: $restoreCmds")
                assertTrue(flushIdx > loadIdx, "must flush stale BOMBADIL_MITM iptables on restore: $restoreCmds")
            } finally {
                driver.stop()
            }
        } finally {
            helper.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun pidChangeAcrossStepsTriggersPostMortemForSilentLmkdKill() {
        val dir = Files.createTempDirectory("bombadil-pid-change-test").toFile()
        val helper = MockSocketServer(helper = true)
        val pidFile = File(dir, "pid").apply { writeText("1111") }
        val exitPhase = File(dir, "exit-phase").apply { writeText("before") }
        val appState = Json.parseToJsonElement("""{"package":"app","windows":[]}""").jsonObject
        try {
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |case "${'$'}*" in
                    |  *"forward --list"*) echo "test tcp:${helper.port} localabstract:bombadil-helper" ;;
                    |  *"getprop sys.boot_completed"*) echo 1 ;;
                    |  *"getprop ro.build.version.sdk"*) echo 35 ;;
                    |  *"pm clear app"*) echo Success ;;
                    |  *"resolve-activity"*) echo app/Main ;;
                    |  *"pidof app"*) cat '${pidFile.path}' ;;
                    |  *"logcat -c"*) exit 0 ;;
                    |  *"logcat -v brief"*) sleep 10 ;;
                    |  *"dumpsys activity exit-info"*)
                    |    if [ "${'$'}(cat '${exitPhase.path}')" = "lmkd" ]; then
                    |      echo "ApplicationExitInfo #0:"
                    |      echo "  timestamp=2026-12-11 20:00:00.000"
                    |      echo "  pid=1111"
                    |      echo "  process=app"
                    |      echo "  reason=3 (LOW MEMORY)"
                    |      echo "  status=9"
                    |      echo "  description=lmkd kill"
                    |    fi
                    |    ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            helper.reply = { cmd ->
                when (cmd) {
                    "settle" -> """{"ok":true,"stable":true,"state":$appState}"""
                    "next" -> """{"ok":true,"signal":"frame","state":$appState}"""
                    else -> """{"ok":true,"done":true,"via":"action"}"""
                }
            }
            val driver = AdbAppDriver(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "app",
                screenshots = false,
                useActivityController = false,
                useOsOracle = true,
                useJvmti = false,
            )
            try {
                val init = driver.start()
                assertTrue(init.state.jsonObject.getValue("crashes").jsonArray.isEmpty())

                // Simulate silent LMKD kill + immediate app process restart (same foreground package, new PID 2222).
                exitPhase.writeText("lmkd")
                pidFile.writeText("2222")
                val step = driver.apply(JsonPrimitive("Back"))
                val crashes = step.state.jsonObject.getValue("crashes").jsonArray
                assertEquals(1, crashes.size, "PID change across steps must trigger post-mortem and report LMKD kill")
                assertEquals(JsonPrimitive("REASON_LOW_MEMORY"), crashes[0].jsonObject["reason"])
            } finally {
                driver.stop()
            }
        } finally {
            helper.close()
            dir.deleteRecursively()
        }
    }

    private class HelperFixture(
        private val state: JsonObject,
        private val dumpsysPackage: String = "",
        onRequest: (JsonObject) -> Unit = {},
    ) : AutoCloseable {
        private val dir = Files.createTempDirectory("bombadil-deep-state").toFile()
        val commands = File(dir, "commands")
        val helper = MockSocketServer(helper = true, onRequest = onRequest).apply {
            reply = { cmd ->
                when (cmd) {
                    "settle" -> """{"ok":true,"stable":true,"state":$state}"""
                    "next" -> """{"ok":true,"signal":"frame","state":$state}"""
                    "tree" -> """{"ok":true,"buildMs":1,"state":$state}"""
                    else -> """{"ok":true,"done":true,"via":"action"}"""
                }
            }
        }
        private val dumpsysFile = File(dir, "dumpsys.txt").apply { writeText(dumpsysPackage) }
        private val adb = File(dir, "adb").apply {
            writeText(
                """
                |#!/bin/sh
                |printf '%s\n' "${'$'}*" >> '${commands.path}'
                |case "${'$'}*" in
                |  *"forward --list"*) echo "test tcp:${helper.port} localabstract:bombadil-helper" ;;
                |  *"getprop sys.boot_completed"*) echo 1 ;;
                |  *"getprop ro.build.version.sdk"*) echo 35 ;;
                |  *"pm clear app"*) echo Success ;;
                |  *"resolve-activity"*) echo app/Main ;;
                |  *"dumpsys package"*) cat '${dumpsysFile.path}' ;;
                |esac
                |exit 0
                """.trimMargin() + "\n",
            )
            setExecutable(true)
        }
        val adbPath get() = adb.absolutePath

        fun driver() = AdbAppDriver(
            adb = Adb("test", adbPath),
            packageName = "app",
            screenshots = false,
            useActivityController = false,
            useOsOracle = false,
            useJvmti = false,
        )

        override fun close() {
            helper.close()
            dir.deleteRecursively()
        }
    }

    private class MockSocketServer(
        private val helper: Boolean,
        private val onRequest: (JsonObject) -> Unit = {},
    ) : AutoCloseable {
        private val server = ServerSocket(0)
        val port get() = server.localPort
        @Volatile var reply: (String) -> String? = { """{"ok":true}""" }
        private val worker = thread(isDaemon = true) {
            runCatching {
                while (!server.isClosed) server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader()
                    val output = socket.getOutputStream().bufferedWriter()
                    while (true) {
                        val line = input.readLine() ?: break
                        val req = Json.parseToJsonElement(line).jsonObject
                        onRequest(req)
                        val cmd = req.getValue("cmd").jsonPrimitive.content
                        val response = if (cmd == "ping") {
                            if (helper) """{"ok":true,"apkSha256":"${AndroidHelper.apkSha256}"}""" else """{"ok":true}"""
                        } else reply(cmd) ?: break
                        output.write(response + "\n")
                        output.flush()
                    }
                }
            }
        }

        override fun close() {
            server.close()
            worker.join(1_000)
        }
    }
}
