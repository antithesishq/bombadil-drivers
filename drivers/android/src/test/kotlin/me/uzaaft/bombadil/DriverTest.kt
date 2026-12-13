package me.uzaaft.bombadil

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FakeDriver : BombadilDriver {
    val applied = mutableListOf<JsonElement>()
    var stopped = false

    override val name = "fake"

    override fun start() = StateResult(buildJsonObject { put("applied", 0) }, timestampUs = 1_000_000)

    override fun apply(action: JsonElement): StateResult {
        if (action == JsonPrimitive("Crash")) error("crashed")
        applied += action
        return StateResult(buildJsonObject { put("applied", applied.size) }, timestampUs = 1_000_000L + applied.size)
    }

    override fun stop() {
        stopped = true
    }
}

class DriverTest {
    private fun session(driver: BombadilDriver, input: List<String>, output: MutableList<String>) {
        val lines = input.iterator()
        val bytes = ByteArrayOutputStream()
        try {
            runDriver(driver, { if (lines.hasNext()) lines.next() else null }, bytes)
        } finally {
            output += bytes.toString(Charsets.UTF_8).lineSequence().filter { it.isNotEmpty() }.toList()
        }
    }

    @Test
    fun attachesScreenshotsToTheirStates() {
        val fake = FakeDriver()
        val png = ByteArrayOutputStream().also {
            ImageIO.write(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), "png", it)
        }.toByteArray()
        assertContentEquals(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10), png.copyOf(8))
        assertTrue(png.any { it < 0 } && png.any { it == 0.toByte() })
        val driver = object : BombadilDriver by fake {
            override fun screenshotPng() = if (fake.applied.isEmpty()) png else null
        }
        val flushed = mutableListOf<ByteArray>()
        val output = object : ByteArrayOutputStream() {
            override fun flush() { flushed += toByteArray() }
        }
        val input = listOf("""{"type":"apply_action","action":"Back"}""").iterator()
        runDriver(driver, { if (input.hasNext()) input.next() else null }, output)
        val initialized = """{"type":"initialized","protocol":0,"name":"fake"}""" + "\n"
        val first = """{"type":"state","state":{"applied":0},"settled":true,"timestamp_us":1000000,"blobs":[{"name":"screenshot","media_type":"image/png","bytes":${png.size}}]}""" + "\n"
        val next = """{"type":"state","state":{"applied":1},"settled":true,"timestamp_us":1000001}""" + "\n"
        val throughPayload = (initialized + first).toByteArray(Charsets.UTF_8) + png
        assertContentEquals(throughPayload + next.toByteArray(Charsets.UTF_8), output.toByteArray())
        assertEquals(3, flushed.size)
        assertContentEquals(initialized.toByteArray(Charsets.UTF_8), flushed[0])
        assertContentEquals(throughPayload, flushed[1])
        assertContentEquals(output.toByteArray(), flushed[2])
    }

    @Test
    fun attachesJpegScreenshotsWithJpegMediaType() {
        val fake = FakeDriver()
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(), 0x00, 0x10, 0xff.toByte(), 0xd9.toByte())
        val driver = object : BombadilDriver by fake {
            override fun screenshot() = ScreenshotBlob("image/jpeg", jpeg)
        }
        val output = ByteArrayOutputStream()
        runDriver(driver, { null }, output)
        val initialized = """{"type":"initialized","protocol":0,"name":"fake"}""" + "\n"
        val first = """{"type":"state","state":{"applied":0},"settled":true,"timestamp_us":1000000,"blobs":[{"name":"screenshot","media_type":"image/jpeg","bytes":${jpeg.size}}]}""" + "\n"
        assertContentEquals((initialized + first).toByteArray(Charsets.UTF_8) + jpeg, output.toByteArray())
    }

    @Test
    fun reportsAStateForTheStartAndEveryAppliedAction() {
        val driver = FakeDriver()
        val output = mutableListOf<String>()
        session(
            driver,
            listOf(
                """{"type":"apply_action","action":{"Tap":{"id":"ok"}}}""",
                """{"type":"apply_action","action":"Back"}""",
                """{"type":"terminate"}""",
                """{"type":"apply_action","action":"AfterTerminate"}""",
            ),
            output,
        )
        assertEquals(
            listOf(
                """{"type":"initialized","protocol":0,"name":"fake"}""",
                """{"type":"state","state":{"applied":0},"settled":true,"timestamp_us":1000000}""",
                """{"type":"state","state":{"applied":1},"settled":true,"timestamp_us":1000001}""",
                """{"type":"state","state":{"applied":2},"settled":true,"timestamp_us":1000002}""",
            ).map(Json::parseToJsonElement),
            output.map(Json::parseToJsonElement),
        )
        assertEquals(
            listOf(Json.parseToJsonElement("""{"Tap":{"id":"ok"}}"""), JsonPrimitive("Back")),
            driver.applied,
        )
        assertTrue(driver.stopped)
    }

    @Test
    fun rejectsLegacyApplyWithoutPerformingTheAction() {
        val driver = FakeDriver()
        val output = mutableListOf<String>()
        val error = assertFailsWith<IllegalStateException> {
            session(driver, listOf("""{"type":"apply","action":"Back"}"""), output)
        }
        assertEquals("unknown message type `apply`", error.message)
        assertTrue(driver.applied.isEmpty())
        assertEquals(listOf("initialized", "state", "error"), output.map { Json.parseToJsonElement(it).jsonObject["type"]!!.jsonPrimitive.content })
        assertTrue(driver.stopped)
    }

    @Test
    fun announcesTheStallTimeoutInInitialized() {
        val driver = object : BombadilDriver by FakeDriver() {
            override val stallTimeoutMs = 120_000L
        }
        val output = mutableListOf<String>()
        session(driver, listOf("""{"type":"terminate"}"""), output)
        assertEquals(
            Json.parseToJsonElement("""{"type":"initialized","protocol":0,"name":"fake","stall_timeout_ms":120000}"""),
            Json.parseToJsonElement(output.first()),
        )
    }

    @Test
    fun terminateCancelsTheActionInProgress() {
        val cancelled = java.util.concurrent.CountDownLatch(1)
        val fake = FakeDriver()
        val driver = object : BombadilDriver by fake {
            override fun apply(action: JsonElement): StateResult {
                // Stands in for a slow action that cancelling aborts.
                check(cancelled.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "not cancelled" }
                error("aborted")
            }

            override fun cancel() = cancelled.countDown()
        }
        val output = mutableListOf<String>()
        session(driver, listOf("""{"type":"apply_action","action":"Slow"}""", """{"type":"terminate"}"""), output)
        // The aborted action is no error: Bombadil asked to stop.
        assertEquals(listOf("initialized", "state"), output.map { Json.parseToJsonElement(it).jsonObject["type"]!!.jsonPrimitive.content })
        assertTrue(fake.stopped)
    }

    @Test
    fun reportsDriverErrorsToBombadilAndStopsTheApp() {
        val driver = FakeDriver()
        val output = mutableListOf<String>()
        assertFailsWith<IllegalStateException> {
            session(driver, listOf("""{"type":"apply_action","action":"Crash"}"""), output)
        }
        val last = Json.parseToJsonElement(output.last()).jsonObject
        assertEquals("error", last["type"]!!.jsonPrimitive.content)
        assertTrue("crashed" in last["message"]!!.jsonPrimitive.content)
        assertTrue(driver.stopped)
    }

    @Test
    fun sendsExplicitMetadataWithoutChangingAppStateAndClampsTimestamps() {
        val appState = JsonPrimitive("unchanged")
        val driver = object : BombadilDriver by FakeDriver() {
            override fun start() = StateResult(appState, timestampUs = 123)
            override fun apply(action: JsonElement) = StateResult(appState, false, "no matching node", 100)
        }
        val output = mutableListOf<String>()
        session(driver, listOf("""{"type":"apply_action","action":"Back"}"""), output)
        val states = output.drop(1).map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(listOf(123L, 123L), states.map { it.getValue("timestamp_us").jsonPrimitive.long })
        assertEquals(listOf(true, false), states.map { it.getValue("settled").jsonPrimitive.boolean })
        assertTrue("not_applied" !in states.first())
        assertEquals(JsonPrimitive("no matching node"), states.last()["not_applied"])
        assertTrue(states.all { it["state"] == appState && "blobs" !in it && "screenshot_png" !in it && "screenshot_png_bytes" !in it })
    }

    @Test
    fun rejectsNotAppliedOnInitialStateAndStops() {
        val fake = FakeDriver()
        val driver = object : BombadilDriver by fake {
            override fun start() = StateResult(JsonPrimitive(0), notApplied = "invalid")
        }
        val output = mutableListOf<String>()
        assertFailsWith<IllegalArgumentException> { session(driver, emptyList(), output) }
        assertEquals(listOf("initialized", "error"), output.map { Json.parseToJsonElement(it).jsonObject["type"]!!.jsonPrimitive.content })
        assertTrue(fake.stopped)
    }

    @Test
    fun defaultTimestampIsHostEpochAtCaptureNotScreenshotTime() {
        val before = System.currentTimeMillis() * 1_000
        val captured = StateResult(JsonPrimitive(0))
        var screenshotTimestamp = 0L
        val driver = object : BombadilDriver by FakeDriver() {
            override fun start() = captured
            override fun screenshotPng(): ByteArray? {
                Thread.sleep(10)
                screenshotTimestamp = System.currentTimeMillis() * 1_000
                return null
            }
        }
        val output = mutableListOf<String>()
        session(driver, emptyList(), output)
        val timestamp = Json.parseToJsonElement(output.last()).jsonObject.getValue("timestamp_us").jsonPrimitive.long
        assertEquals(captured.timestampUs, timestamp)
        assertTrue(timestamp >= before)
        assertTrue(timestamp < screenshotTimestamp)
    }

    @Test
    fun emitsCoverageOnStateMessageAndOmitsWhenEmptyOrNull() {
        var step = 0
        val driver = object : BombadilDriver by FakeDriver() {
            override fun start() = StateResult(
                JsonPrimitive(0),
                timestampUs = 100,
                coverage = CoverageDelta(edges = listOf(123L, 456L), blocks = listOf(789L)),
            )

            override fun apply(action: JsonElement): StateResult {
                step++
                return when (step) {
                    1 -> StateResult(JsonPrimitive(1), timestampUs = 101, coverage = CoverageDelta())
                    else -> StateResult(JsonPrimitive(2), timestampUs = 102, coverage = null)
                }
            }
        }
        val output = mutableListOf<String>()
        session(
            driver,
            listOf(
                """{"type":"apply_action","action":"A"}""",
                """{"type":"apply_action","action":"B"}""",
            ),
            output,
        )
        val states = output.drop(1).map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(
            Json.parseToJsonElement("""{"edges":[123,456],"blocks":[789]}"""),
            states[0]["coverage"],
        )
        assertTrue("coverage" !in states[1], "empty CoverageDelta should be omitted")
        assertTrue("coverage" !in states[2], "null coverage should be omitted")

        assertFailsWith<IllegalArgumentException> { CoverageDelta(edges = listOf(-1L)) }
        assertFailsWith<IllegalArgumentException> { CoverageDelta(blocks = listOf(CoverageDelta.MAX_U32 + 1L)) }
    }

    @Test
    fun omitsEmptyOrCorruptedScreenshotBlobs() {
        var step = 0
        val driver = object : BombadilDriver by FakeDriver() {
            override fun screenshot(): ScreenshotBlob? = when (step++) {
                0 -> ScreenshotBlob("image/png", ByteArray(0))
                1 -> ScreenshotBlob("image/png", "not-a-png".toByteArray())
                else -> ScreenshotBlob("image/jpeg", byteArrayOf(0x00, 0x01, 0x02))
            }
        }
        val output = mutableListOf<String>()
        session(
            driver,
            listOf("""{"type":"apply_action","action":"A"}""", """{"type":"apply_action","action":"B"}"""),
            output,
        )
        val states = output.drop(1).map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(3, states.size)
        assertTrue(states.all { "blobs" !in it })
    }
}
